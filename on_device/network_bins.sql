-- Network traffic in 250 ms bins from android.network_packets (Android 14+), wire bytes.
--   target_rx_bytes / target_tx_bytes   received / sent by sockets owned by the package's
--                                       UID (taken from its processes). NULL without a package.
--   target_packets                      packets of those sockets, both directions
--   device_rx_bytes / device_tx_bytes   every UID, except loopback and the shell UID (2000):
--                                       wireless ADB, and so the profiler's own bridge
--                                       traffic, runs as shell and is left out.
-- An aggregated event (a burst summarised as totals) is counted in the bin where it
-- starts; it covers at most one polling period. Phones without the data source give 0
-- everywhere, so whether the counts are usable is decided from the run's device SDK.
INCLUDE PERFETTO MODULE android.network_packets;

WITH RECURSIVE
bounds AS (SELECT start_ts, end_ts FROM trace_bounds),
bins(start_ns) AS (
  SELECT 0 FROM bounds WHERE end_ts > start_ts
  UNION ALL
  SELECT start_ns + 250000000 FROM bins, bounds
  WHERE start_ns + 250000000 < end_ts - start_ts
),
target_uids AS (
  SELECT DISTINCT uid FROM process
  WHERE uid IS NOT NULL AND __PACKAGE__ IS NOT NULL
    AND (name = __PACKAGE__ OR substr(name, 1, length(__PACKAGE__) + 1) = __PACKAGE__ || ':')
),
packets AS (
  SELECT ((n.ts - b.start_ts) / 250000000) * 250000000 AS bin_start_ns,
         n.direction, n.packet_count, n.packet_length,
         (n.socket_uid IN (SELECT uid FROM target_uids)
          OR (__PACKAGE__ IS NOT NULL AND n.package_name = __PACKAGE__)) AS is_target
  FROM android_network_packets n
  CROSS JOIN bounds b
  WHERE n.ts >= b.start_ts AND n.ts < b.end_ts
    AND n.iface != 'lo' AND COALESCE(n.socket_uid, -1) != 2000
)
SELECT bins.start_ns,
       MIN(bins.start_ns + 250000000, end_ts - start_ts) AS end_ns,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL ELSE
         COALESCE(SUM(CASE WHEN is_target AND direction = 'Received' THEN packet_length END), 0)
       END AS target_rx_bytes,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL ELSE
         COALESCE(SUM(CASE WHEN is_target AND direction = 'Transmitted' THEN packet_length END), 0)
       END AS target_tx_bytes,
       CASE WHEN __PACKAGE__ IS NULL THEN NULL ELSE
         COALESCE(SUM(CASE WHEN is_target THEN packet_count END), 0)
       END AS target_packets,
       COALESCE(SUM(CASE WHEN direction = 'Received' THEN packet_length END), 0) AS device_rx_bytes,
       COALESCE(SUM(CASE WHEN direction = 'Transmitted' THEN packet_length END), 0) AS device_tx_bytes
FROM bins CROSS JOIN bounds
LEFT JOIN packets ON packets.bin_start_ns = bins.start_ns
GROUP BY bins.start_ns
ORDER BY bins.start_ns;
