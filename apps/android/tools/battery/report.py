#!/usr/bin/env python3
"""Battery report from a tools/battery/run.sh output directory (08 §9.4, T1.10).

Reads logcat.txt (the app's `bench_sample` telemetry lines) and meta.json, writes report.md and
report.json. Standard library only: `python3 -I report.py <dir>`; `python3 -I report.py --self-test`.

Gate (07 §8): <= 15 % of the battery per 9 h shift, median of 3 runs per device. This script reports
one run; an emulator's battery is simulated, so its numbers are fake and the gate is not applied.
"""
import json
import re
import statistics
import sys
from pathlib import Path

GATE_PCT_PER_9H = 15.0
SAMPLE = re.compile(r"\bbench_sample((?: [a-z][a-z0-9_]*=\S*)+)\s*$")


def value(v):
    if v == "null":
        return None
    if v in ("true", "false"):
        return v == "true"
    try:
        return int(v)
    except ValueError:
        return v


def parse(lines):
    out = []
    for line in lines:
        m = SAMPLE.search(line)
        if m:
            out.append({k: value(v) for k, v in (kv.split("=", 1) for kv in m.group(1).split())})
    return out


def first_last(samples, key):
    vals = [s[key] for s in samples if isinstance(s.get(key), int) and not isinstance(s.get(key), bool)]
    return (vals[0], vals[-1]) if vals else (None, None)


def summarize(samples, meta):
    if not samples:
        return {"error": "no bench_sample lines: was this the bench build, and did the shift start?"}
    # One shift = from the last `start` sample on (a log can hold an earlier aborted run).
    starts = [i for i, s in enumerate(samples) if s.get("reason") == "start"]
    samples = samples[starts[-1]:] if starts else samples
    hours = (samples[-1]["elapsed_ms"] - samples[0]["elapsed_ms"]) / 3_600_000
    r = {
        "emulator": bool(meta.get("emulator")),
        "samples": len(samples),
        "hours": round(hours, 3),
        "plugged_samples": sum(1 for s in samples if s.get("plugged") not in (None, 0)),
        "screen_on_samples": sum(1 for s in samples if s.get("screen_on") is True),
        "doze_samples": sum(1 for s in samples if s.get("idle_mode") is True),
    }
    c0, c1 = first_last(samples, "charge_uah")
    l0, l1 = first_last(samples, "level_pct")
    if c0 is not None:
        r["charge_used_mah"] = round((c0 - c1) / 1000, 1)
    if l0 is not None:
        r["level_start_pct"], r["level_end_pct"] = l0, l1
    # Percent from the charge counter (finer than the 1 % level), using the capacity it implies.
    if c0 is not None and l0:
        full_uah = c0 * 100 / l0
        r["est_capacity_mah"] = round(full_uah / 1000)
        used_pct = (c0 - c1) * 100 / full_uah
    elif l0 is not None:
        used_pct = l0 - l1
    else:
        used_pct = None
    if used_pct is not None and hours > 0:
        r["used_pct"] = round(used_pct, 2)
        r["pct_per_9h"] = round(used_pct / hours * 9, 2)
    currents = [abs(s["current_ua"]) for s in samples if isinstance(s.get("current_ua"), int)]
    avg = [abs(s["current_avg_ua"]) for s in samples if isinstance(s.get("current_avg_ua"), int)]
    if currents:
        r["current_now_ma_mean"] = round(statistics.mean(currents) / 1000, 1)
    if avg:
        r["current_avg_ma_mean"] = round(statistics.mean(avg) / 1000, 1)
    k0, k1 = first_last(samples, "kws_decodes")
    if k0 is not None and hours > 0:
        r["kws_decodes"] = k1 - k0
        r["kws_decodes_per_h"] = round((k1 - k0) / hours)
    # Periodic samples only: the stop sample comes after the shift closed its microphone.
    reads = [s["audio_read_permille"] for s in samples if isinstance(s.get("audio_read_permille"), int) and s.get("reason") == "periodic"]
    if reads:
        r["audio_read_permille_min"] = min(reads)
        r["audio_read_permille_median"] = statistics.median(reads)
    intervals = [s["interval_ms"] for s in samples if isinstance(s.get("interval_ms"), int) and s.get("reason") == "periodic"]
    if intervals:
        r["sample_interval_s_max"] = round(max(intervals) / 1000)
    cpu = {}
    for key in sorted({k for s in samples for k in s if k.startswith("cpu_ms_")}):
        vals = [s[key] for s in samples if isinstance(s.get(key), int)]
        if vals and hours > 0:
            # Per-thread counters only grow, but a thread is missing before it starts and after it ends
            # (the capture threads are gone by the stop sample): its latest value is the max, and a thread
            # absent from the start sample started from 0 during the run.
            ms = max(max(vals) - (samples[0].get(key) or 0), 0)
            cpu[key[len("cpu_ms_"):]] = {"ms": ms, "ms_per_h": round(ms / hours), "pct_core": round(ms / (hours * 36_000), 3)}
    r["cpu"] = cpu
    if r["emulator"]:
        r["gate"] = "not applied: emulator battery is simulated (numbers are fake)"
    elif r["plugged_samples"]:
        r["gate"] = "not applied: the phone was powered during the run"
    elif "pct_per_9h" in r:
        r["gate"] = "pass" if r["pct_per_9h"] <= GATE_PCT_PER_9H else "fail"
    else:
        r["gate"] = "not applied: no battery reading"
    return r


def markdown(r, meta):
    lines = ["# FieldVoice battery run", ""]
    if r.get("emulator"):
        lines += ["> **EMULATOR RUN: the numbers below are FAKE.** The emulator simulates its battery (constant",
                  "> charge, no real current), so only the plumbing is checked: sampler cadence, CPU per thread, audio",
                  "> read continuity and the report itself. Real numbers need a phone on battery ([HW]).", ""]
    if "error" in r:
        return "\n".join(lines + [f"**No result:** {r['error']}", ""])
    lines += [f"- Device: {meta.get('model', '?')} (API {meta.get('android_sdk', '?')}), package `{meta.get('package', '?')}`",
              f"- Started {meta.get('started_utc', '?')}, {r['hours']} h, {r['samples']} samples (max interval {r.get('sample_interval_s_max', '?')} s)",
              f"- Screen off requested: {str(meta.get('screen_off')).lower()}; samples with screen on: {r['screen_on_samples']}, in Doze: {r['doze_samples']}, powered: {r['plugged_samples']}",
              "", "| Measure | Value |", "|---|---|"]
    rows = [("Battery used", f"{r.get('used_pct', '?')} % ({r.get('charge_used_mah', '?')} mAh of ~{r.get('est_capacity_mah', '?')} mAh)"),
            ("Projected per 9 h shift", f"{r.get('pct_per_9h', '?')} % (gate ≤ {GATE_PCT_PER_9H:g} %: {r['gate']})"),
            ("Level", f"{r.get('level_start_pct', '?')} % → {r.get('level_end_pct', '?')} %"),
            ("Current now, mean", f"{r.get('current_now_ma_mean', '?')} mA"),
            ("Current average, mean", f"{r.get('current_avg_ma_mean', 'not reported')} mA"),
            ("KWS decodes", f"{r.get('kws_decodes', '?')} ({r.get('kws_decodes_per_h', '?')}/h)"),
            ("Audio reads (‰ of wall time)", f"min {r.get('audio_read_permille_min', '?')}, median {r.get('audio_read_permille_median', '?')}")]
    lines += [f"| {k} | {v} |" for k, v in rows]
    lines += ["", "## CPU per thread", "", "| Thread | ms | ms/h | % of one core |", "|---|---|---|---|"]
    for name, c in sorted(r["cpu"].items(), key=lambda kv: -kv[1]["ms"]):
        lines.append(f"| {name} | {c['ms']} | {c['ms_per_h']} | {c['pct_core']} |")
    lines += ["", "Raw: logcat.txt (bench_sample lines), batterystats.txt, battery-start.txt / battery-end.txt.", ""]
    return "\n".join(lines)


def self_test():
    log = [
        "1765555200.000 10234 1 2 I FieldVoice: devtools_shift_start result=Started missing=null",
        "1765555200.100 10234 1 2 I FieldVoice: bench_sample seq=0 reason=start elapsed_ms=1000 interval_ms=null charge_uah=4000000 current_ua=-150000 current_avg_ua=null level_pct=80 plugged=0 temp_dc=300 screen_on=false idle_mode=false kws_decodes=0 kws_decodes_delta=null audio_epoch=0 audio_frames_delta=null audio_read_permille=null cpu_ms_process=100 cpu_ms_fv_capture_stat=10 cpu_ms_other=90",
        "1765558800.100 10234 1 2 I FieldVoice: bench_sample seq=1 reason=periodic elapsed_ms=3601000 interval_ms=3600000 charge_uah=3950000 current_ua=-140000 current_avg_ua=null level_pct=79 plugged=0 temp_dc=300 screen_on=false idle_mode=true kws_decodes=90000 kws_decodes_delta=90000 audio_epoch=0 audio_frames_delta=57600000 audio_read_permille=1000 cpu_ms_process=36100 cpu_ms_fv_capture_stat=18010 cpu_ms_other=18090",
    ]
    log.append("1765558900.100 10234 1 2 I FieldVoice: bench_sample seq=2 reason=stop elapsed_ms=3601000 interval_ms=0 charge_uah=3950000 current_ua=-140000 current_avg_ua=null level_pct=79 plugged=0 temp_dc=300 screen_on=false idle_mode=true kws_decodes=90000 kws_decodes_delta=0 audio_epoch=0 audio_frames_delta=0 audio_read_permille=0 cpu_ms_process=36200 cpu_ms_other=18100")
    log[2] = log[2] + " cpu_ms_fv_audio_captur=700"
    r = summarize(parse(log), {"emulator": False})
    assert r["cpu"]["fv_audio_captur"]["ms"] == 700, r
    assert r["samples"] == 3 and r["hours"] == 1.0, r
    assert r["charge_used_mah"] == 50.0 and r["est_capacity_mah"] == 5000, r
    assert r["pct_per_9h"] == 9.0 and r["gate"] == "pass", r
    assert r["kws_decodes_per_h"] == 90000 and r["audio_read_permille_min"] == 1000, r
    assert r["cpu"]["fv_capture_stat"] == {"ms": 18000, "ms_per_h": 18000, "pct_core": 0.5}, r
    assert summarize(parse(log), {"emulator": True})["gate"].startswith("not applied: emulator"), r
    assert "error" in summarize([], {})
    print("report.py self-test ok")


def main(argv):
    if argv[1:] == ["--self-test"]:
        self_test()
        return 0
    if len(argv) != 2:
        print(__doc__)
        return 2
    out = Path(argv[1])
    meta = json.loads((out / "meta.json").read_text()) if (out / "meta.json").exists() else {}
    r = summarize(parse((out / "logcat.txt").read_text(errors="replace").splitlines()), meta)
    (out / "report.json").write_text(json.dumps({"meta": meta, "result": r}, indent=2) + "\n")
    (out / "report.md").write_text(markdown(r, meta))
    print(markdown(r, meta))
    return 0 if "error" not in r else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
