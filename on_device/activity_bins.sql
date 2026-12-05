-- CPU time in 250 ms bins, split by who used it. Slices are cut at bin boundaries.
--   target_cpu_ns   the package and its ":" processes (NULL for a run without a package)
--   display_cpu_ns  surfaceflinger and the hardware composer: compositing what is on screen
--   media_cpu_ns    mediaserver, extractor and codec services: decoding audio and video
--   audio_cpu_ns    audioserver and the audio HAL: playing sound
--   device_cpu_ns   every non-idle thread on the phone, the groups above included
-- A process name may be a bare name or a full path, so both forms are matched.
-- The system groups are attributed to the run, not to the target: any app's playback
-- or rendering uses them.
WITH RECURSIVE
bounds AS (SELECT start_ts, end_ts FROM trace_bounds),
bins(start_ns) AS (
  SELECT 0 FROM bounds WHERE end_ts > start_ts
  UNION ALL
  SELECT start_ns + 250000000 FROM bins, bounds
  WHERE start_ns + 250000000 < end_ts - start_ts
),
groups AS (
  SELECT upid, CASE
    WHEN __PACKAGE__ IS NOT NULL AND (name = __PACKAGE__
         OR substr(name, 1, length(__PACKAGE__) + 1) = __PACKAGE__ || ':') THEN 'target'
    WHEN name IN ('surfaceflinger', '/system/bin/surfaceflinger')
         OR name GLOB '*hardware.composer*' THEN 'display'
    WHEN name IN ('mediaserver', '/system/bin/mediaserver', 'media.swcodec',
                  'media.extractor', 'media.codec')
         OR name GLOB '*hardware.media.c2*' THEN 'media'
    WHEN name IN ('audioserver', '/system/bin/audioserver')
         OR name GLOB '*hardware.audio*' OR name GLOB '*audio.hal*' THEN 'audio'
  END AS grp
  FROM process
),
slices AS (
  SELECT MAX(s.ts, b.start_ts) - b.start_ts AS start_ns,
         MIN(s.ts + s.dur, b.end_ts) - b.start_ts AS end_ns,
         g.grp
  FROM sched s
  JOIN thread t USING (utid)
  LEFT JOIN groups g ON g.upid = t.upid
  CROSS JOIN bounds b
  WHERE s.dur > 0 AND t.is_idle = 0
    AND s.ts < b.end_ts AND s.ts + s.dur > b.start_ts
),
pieces(bin_start_ns, start_ns, end_ns, grp) AS (
  SELECT (start_ns / 250000000) * 250000000, start_ns, end_ns, grp FROM slices
  UNION ALL
  SELECT bin_start_ns + 250000000, bin_start_ns + 250000000, end_ns, grp
  FROM pieces WHERE bin_start_ns + 250000000 < end_ns
),
totals AS (
  SELECT bin_start_ns, grp, SUM(MIN(end_ns, bin_start_ns + 250000000) - start_ns) AS cpu_ns
  FROM pieces GROUP BY bin_start_ns, grp
)
SELECT bins.start_ns,
       MIN(bins.start_ns + 250000000, end_ts - start_ts) AS end_ns,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL
            ELSE COALESCE(SUM(CASE WHEN grp = 'target' THEN cpu_ns END), 0) END AS target_cpu_ns,
       COALESCE(SUM(CASE WHEN grp = 'display' THEN cpu_ns END), 0) AS display_cpu_ns,
       COALESCE(SUM(CASE WHEN grp = 'media' THEN cpu_ns END), 0) AS media_cpu_ns,
       COALESCE(SUM(CASE WHEN grp = 'audio' THEN cpu_ns END), 0) AS audio_cpu_ns,
       COALESCE(SUM(cpu_ns), 0) AS device_cpu_ns
FROM bins CROSS JOIN bounds
LEFT JOIN totals ON bins.start_ns = totals.bin_start_ns
GROUP BY bins.start_ns
ORDER BY bins.start_ns;
