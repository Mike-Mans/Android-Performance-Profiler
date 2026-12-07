-- Disk IO in one-second bins (the diskstat / vmstat polling period).
--   disk_read_bytes     bytes read from whole disks (linux.sys_stats diskstat), whole device
--   disk_write_bytes    bytes written to whole disks, whole device
--   page_in_kib         vmstat pgpgin delta: KiB paged in from storage, whole device
--   page_out_kib        vmstat pgpgout delta: KiB paged out to storage, whole device
--   target_iowait_ns    time the package's threads (and its ":" processes) spent in
--                       uninterruptible sleep flagged as IO wait by sched_blocked_reason.
--                       NULL for a run without a package.
--   device_iowait_ns    the same for every thread on the phone
-- A diskstat sample holds the amount since the previous sample and is counted in the
-- bin of its own timestamp. Partitions and dm-/loop devices sit on top of the whole
-- disks and are skipped, so nothing is counted twice. No diskstat, vmstat or
-- sched_blocked_reason data gives 0 in that column; whether it was recorded is told
-- by the trace config, not by these counts.
WITH RECURSIVE
bounds AS (SELECT start_ts, end_ts FROM trace_bounds),
bins(start_ns) AS (
  SELECT 0 FROM bounds WHERE end_ts > start_ts
  UNION ALL
  SELECT start_ns + 1000000000 FROM bins, bounds
  WHERE start_ns + 1000000000 < end_ts - start_ts
),
disk AS (
  SELECT ((c.ts - b.start_ts) / 1000000000) * 1000000000 AS bin_start_ns,
         substr(t.name, instr(t.name, ']') + 2) AS metric,
         c.value * 1048576 AS bytes
  FROM counter_track t
  JOIN counter c ON c.track_id = t.id
  CROSS JOIN bounds b
  WHERE t.name GLOB 'diskstat.*'
    AND c.ts >= b.start_ts AND c.ts < b.end_ts
    AND (substr(t.name, 11, instr(t.name, ']') - 11) GLOB 'sd[a-z]'
         OR substr(t.name, 11, instr(t.name, ']') - 11) GLOB 'mmcblk[0-9]'
         OR substr(t.name, 11, instr(t.name, ']') - 11) GLOB 'nvme[0-9]n[0-9]')
),
disk_bins AS (
  SELECT bin_start_ns,
         SUM(CASE WHEN metric = 'read_amount' THEN bytes END) AS read_bytes,
         SUM(CASE WHEN metric = 'write_amount' THEN bytes END) AS write_bytes
  FROM disk GROUP BY bin_start_ns
),
vm AS (
  SELECT t.name, c.ts,
         c.value - LAG(c.value) OVER (PARTITION BY t.id ORDER BY c.ts) AS delta_kib
  FROM counter_track t
  JOIN counter c ON c.track_id = t.id
  WHERE t.name IN ('pgpgin', 'pgpgout')
),
vm_bins AS (
  SELECT ((vm.ts - b.start_ts) / 1000000000) * 1000000000 AS bin_start_ns,
         SUM(CASE WHEN name = 'pgpgin' THEN delta_kib END) AS in_kib,
         SUM(CASE WHEN name = 'pgpgout' THEN delta_kib END) AS out_kib
  FROM vm CROSS JOIN bounds b
  WHERE vm.delta_kib IS NOT NULL AND vm.ts >= b.start_ts AND vm.ts < b.end_ts
  GROUP BY 1
),
waits AS (
  SELECT MAX(ts.ts, b.start_ts) - b.start_ts AS start_ns,
         MIN(ts.ts + ts.dur, b.end_ts) - b.start_ts AS end_ns,
         CASE WHEN __PACKAGE__ IS NOT NULL AND (p.name = __PACKAGE__
                   OR substr(p.name, 1, length(__PACKAGE__) + 1) = __PACKAGE__ || ':')
              THEN 1 ELSE 0 END AS is_target
  FROM thread_state ts
  JOIN thread t USING (utid)
  LEFT JOIN process p USING (upid)
  CROSS JOIN bounds b
  WHERE ts.dur > 0 AND ts.io_wait = 1
    AND ts.ts < b.end_ts AND ts.ts + ts.dur > b.start_ts
),
pieces(bin_start_ns, start_ns, end_ns, is_target) AS (
  SELECT (start_ns / 1000000000) * 1000000000, start_ns, end_ns, is_target FROM waits
  UNION ALL
  SELECT bin_start_ns + 1000000000, bin_start_ns + 1000000000, end_ns, is_target
  FROM pieces WHERE bin_start_ns + 1000000000 < end_ns
),
wait_bins AS (
  SELECT bin_start_ns,
         SUM(CASE WHEN is_target = 1 THEN MIN(end_ns, bin_start_ns + 1000000000) - start_ns END) AS target_ns,
         SUM(MIN(end_ns, bin_start_ns + 1000000000) - start_ns) AS device_ns
  FROM pieces GROUP BY bin_start_ns
)
SELECT bins.start_ns,
       MIN(bins.start_ns + 1000000000, end_ts - start_ts) AS end_ns,
       CAST(ROUND(COALESCE(d.read_bytes, 0)) AS INTEGER) AS disk_read_bytes,
       CAST(ROUND(COALESCE(d.write_bytes, 0)) AS INTEGER) AS disk_write_bytes,
       CAST(COALESCE(v.in_kib, 0) AS INTEGER) AS page_in_kib,
       CAST(COALESCE(v.out_kib, 0) AS INTEGER) AS page_out_kib,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL ELSE COALESCE(w.target_ns, 0) END AS target_iowait_ns,
       COALESCE(w.device_ns, 0) AS device_iowait_ns
FROM bins CROSS JOIN bounds
LEFT JOIN disk_bins d ON d.bin_start_ns = bins.start_ns
LEFT JOIN vm_bins v ON v.bin_start_ns = bins.start_ns
LEFT JOIN wait_bins w ON w.bin_start_ns = bins.start_ns
ORDER BY bins.start_ns;
