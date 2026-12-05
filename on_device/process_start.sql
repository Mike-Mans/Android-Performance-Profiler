-- When each target process (package and :subprocesses) was created, relative to the
-- trace start. start_offset_ns is NULL for a process that already existed when the
-- trace began; a value means the process was created during the recording, e.g. a
-- cold start. No rows means the target did not run.
SELECT p.upid, p.pid, p.name AS process_name,
       p.start_ts - b.start_ts AS start_offset_ns
FROM process p
CROSS JOIN trace_bounds b
WHERE p.name = __PACKAGE__
   OR substr(p.name, 1, length(__PACKAGE__) + 1) = __PACKAGE__ || ':'
ORDER BY p.upid;
