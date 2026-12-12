# Checkpoint 2

## Video Description and relevant timestamps

Video: <https://drive.google.com/file/d/19irBIhnkufZNQGRB9joxwwOH65F7GslG/view>

- We first run a test trace at 0:04, doing nothing until 0:37 when the data displays with about 8 CPU seconds.
- We then set the target application to chrome @ 0:55 and begin an active trace @ 0:59 until 1:34 when the data displays with about 28 CPU seconds.
- We then keep the target application to chrome and begin an idle trace at 1:49 until it ends @ 2:12 with about 5 CPU seconds.

We demonstrated the checkpoint 2 pipeline of APK start → on-device Perfetto → on-device Trace Processor SQL → output relay → local Android charts/analysis

More specifically, the user hits the “start trace” button on the phone with a target application, and the laptop backend creates a session (`server.py` and `session_service.py`) which then starts Perfetto and the trace on the phone.

The recording trace ends and the SQL query is run (`cpu.sql` and sql runs in `on_device`) and displayed on device (as they are turned to csv that the APK pulls and displays).

The on-device paths can also be seen in the perfetto configuration variables in `session_service.py` as `TRACE_DIR_ON_DEVICE= "/data/misc/perfetto-traces"` (as well as lines 25-35)

## Outcomes

We are able to trace, record, and display CPU-seconds, per-process and per-thread CPU, and 1 s CPU bins for the target package and subprocesses (i.e. the “test cpu_mem.pbtxt; run on-device PerfettoSQL for CPU-seconds, per-process/per-thread counts, …” requirement).

We are able to trace, record, and display RSS over time from Perfetto process_stats (1 s sampling) as well as PSS over time from dumpsys meminfo (5 s sampling), with Idle vs active comparison in the APK (i.e. the “Request dumpsys meminfo snapshots through the ADB bridge for PSS if available” requirement).

## Next Steps

With this progress, we are continuing with week 4 energy estimations and complete that this weekend. Next week will be dedicated to week 5 analysis, trying to infer behavior from the data we can see.
