-- Frames in 250 ms bins from FrameTimeline (Android 12+), by the frame's start time.
--   target_frames        surface frames of the package and its ":" processes. An app
--                        with several layers (e.g. Chrome's UI and web content) produces
--                        one frame per layer, so this is not the number of screen updates.
--   target_layers        distinct layers those frames came from
--   target_jank_frames   of those, frames with any jank type (deadline missed, buffer stuffing, ...)
--   target_late_frames   of those, frames whose jank type includes "App Deadline Missed"
--   display_frames       frames surfaceflinger presented: actual screen updates, any app
-- Target columns are NULL for a run without a package.
-- A screen that does not change produces no frames at all, so counts of 0 are real
-- data. FrameTimeline needs Android 12+ (SDK 31): on older phones every count is 0
-- too, so whether the counts are usable is decided from the run's device SDK.
WITH RECURSIVE
bounds AS (SELECT start_ts, end_ts FROM trace_bounds),
bins(start_ns) AS (
  SELECT 0 FROM bounds WHERE end_ts > start_ts
  UNION ALL
  SELECT start_ns + 250000000 FROM bins, bounds
  WHERE start_ns + 250000000 < end_ts - start_ts
),
frames AS (
  SELECT ((a.ts - b.start_ts) / 250000000) * 250000000 AS bin_start_ns,
         a.layer_name, a.jank_type,
         CASE
           WHEN __PACKAGE__ IS NOT NULL AND (p.name = __PACKAGE__
                OR substr(p.name, 1, length(__PACKAGE__) + 1) = __PACKAGE__ || ':') THEN 'target'
           WHEN a.surface_frame_token IS NULL
                AND p.name IN ('surfaceflinger', '/system/bin/surfaceflinger') THEN 'display'
         END AS grp
  FROM actual_frame_timeline_slice a
  LEFT JOIN process p USING (upid)
  CROSS JOIN bounds b
  WHERE a.ts >= b.start_ts AND a.ts < b.end_ts
)
SELECT bins.start_ns,
       MIN(bins.start_ns + 250000000, end_ts - start_ts) AS end_ns,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL
            ELSE COUNT(CASE WHEN grp = 'target' THEN 1 END) END AS target_frames,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL
            ELSE COUNT(DISTINCT CASE WHEN grp = 'target' THEN layer_name END) END AS target_layers,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL
            ELSE COUNT(CASE WHEN grp = 'target' AND jank_type != 'None' THEN 1 END) END AS target_jank_frames,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL
            ELSE COUNT(CASE WHEN grp = 'target' AND jank_type GLOB '*App Deadline Missed*' THEN 1 END)
       END AS target_late_frames,
       COUNT(CASE WHEN grp = 'display' THEN 1 END) AS display_frames
FROM bins CROSS JOIN bounds
LEFT JOIN frames ON bins.start_ns = frames.bin_start_ns
GROUP BY bins.start_ns
ORDER BY bins.start_ns;
