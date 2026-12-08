"""Score the four whole-run workload detectors from workload_detectors.md against each run's labels.workload.

Usage: python3 scripts/check_detectors.py EXPORT.json

Thresholds are midpoints from the 2026-12-04 Chrome runs on a Pixel 9a
(profiler-runs-20261204-164007.json, created_at 2026-12-04T23:59 to 2026-12-05T00:37 UTC),
the same runs this was checked against (13 / 13). Standard library only.
"""
import json,csv,io,re,sys,statistics as st
d=json.load(open(sys.argv[1])); B=2.5e8; ok=0
T=lambda r,k: list(csv.DictReader(io.StringIO(r['raw']['results'].get(k) or '')))
order=['idle','page_load','scroll','playback']
for r in sorted(d['runs'],key=lambda r:(r['labels']['workload'],r['created_at'])):
    w=r['labels']['workload']; span=r['measurements']['trace_span_ns']; inw=lambda t:5e9<=float(t)<span-5e9
    a=[x for x in T(r,'activity_bins') if inw(x['start_ns'])]; secs=len(a)*0.25
    fr={x['start_ns']:x for x in T(r,'frames')}
    fps=sum(float(fr.get(x['start_ns'],{}).get('display_frames') or 0) for x in a)/secs
    m=lambda k: st.mean(float(x[k])/B for x in a)
    bat={x['name']:x for x in T(r,'battery')}
    mw=lambda n:float(bat[n]['delta'])/1e3/((float(bat[n]['last_offset_ns'])-float(bat[n]['first_offset_ns']))/1e9)
    bs=(r['raw']['battery']['snapshots'].get('batterystats') or {}).get('stdout') or ''
    g=re.search(r'UID u0a213: [\d.]+.*\n\s+(.*)',bs); video=float(dict(re.findall(r'(?<![:\w])(\w+)=([\d.]+)',g.group(1))).get('video',0)) if g else 0
    tot={}
    for x in T(r,'rss'):
        if inw(x['offset_ns']): tot[int(x['offset_ns'])]=tot.get(int(x['offset_ns']),0)+int(x['rss_bytes'])/2**20
    rs=[tot[k] for k in sorted(tot)]; stepsd=st.pstdev([b-a_ for a_,b in zip(rs,rs[1:])]); growth=rs[-1]-rs[0]
    pss=[sum(map(int,re.findall(r'TOTAL PSS:\s+(\d+)',s.get('stdout') or '')))/1024 for s in r['raw']['meminfo']['samples']]; pss=[p for p in pss if p]
    play=int(video>0 and (mw('power.rails.multimedia')>=29 or mw('power.rails.aoc.logic')>=16.5))
    scroll=int(fps>=27.7 and mw('power.rails.gpu')>=15 and growth>=25)
    load=int(fps>=3.0 and stepsd>=22.7)
    idle=int(not(play or scroll or load) and m('target_cpu_ns')<0.170 and m('device_cpu_ns')<1.15 and fps<3.0
             and float(bat['batt.power_mw']['mean_value'])<1560 and max(pss)-min(pss)<134)
    bits=f"{idle}{load}{scroll}{play}"; exp=''.join('1' if o in w.split('+') else '0' for o in order); ok+=bits==exp
    print(f"{w:10s} {r['created_at'][:16]} got {bits} want {exp} {'' if bits==exp else '<-- WRONG'}")
print(ok,'/',len(d['runs']))
