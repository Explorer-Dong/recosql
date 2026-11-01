#!/usr/bin/env python3
"""Paired summary for deep-expression evaluation experiments.

Reads new-sys-logs/experiments/<id> directories and reports per run:
depth distribution (from llm/database*-cur.log), query-pair/statement
success, oracle hit proxies, runtime, and the adaptive-depth trajectory.
Groups runs by seed and arm for paired deltas.

Usage: summarize_deep_eval.py <experiment-dir> [<experiment-dir> ...]
"""
import glob
import json
import os
import re
import sys
from datetime import datetime

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from analyze_depth import analyze, stats  # noqa: E402

ARM_RE = re.compile(r"_s(\d+)_(ctl1|mid1|adapt1|deep1|base|stop1|compose40|initd3|combine)$")


def parse_run(exp_dir):
    meta = json.load(open(os.path.join(exp_dir, "metadata.json")))
    stdout = open(os.path.join(exp_dir, "stdout.log"), errors="replace").read()

    qp = stmt = None
    for m in re.finditer(r"Success rate for query pairs: ([\d.]+)", stdout):
        qp = float(m.group(1))
    for m in re.finditer(r"Success rate for statements: ([\d.]+)", stdout):
        stmt = float(m.group(1))

    oracle_hits = len(re.findall(r"AssertionError|revealed an inconsistency|Internal Error", stdout))

    all_fn, expr_fn, _, _ = [], [], [], []
    for log in sorted(glob.glob(os.path.join(exp_dir, "llm", "database*-cur.log"))):
        a, b, _, _ = analyze(open(log, errors="replace").read())
        all_fn += a
        expr_fn += b
    depth = stats(expr_fn)

    trajectory = re.findall(r"\[adaptive-depth\] round qp=([\d.]+) -> compose=(\d+), earlyStop=(\d+)", stdout)

    start = datetime.fromisoformat(meta["start"])
    end = datetime.fromisoformat(meta["end"])
    minutes = (end - start).total_seconds() / 60

    m = ARM_RE.search(meta["experiment_id"])
    seed, arm = (m.group(1), m.group(2)) if m else ("?", os.path.basename(exp_dir))

    return {
        "seed": seed,
        "arm": arm,
        "experiment_id": meta["experiment_id"],
        "fn_median": depth.get("median"),
        "fn_p90": depth.get("p90"),
        "fn_ge3": depth.get("ge3"),
        "fn_n": depth.get("n"),
        "qp": qp,
        "stmt": stmt,
        "oracle_hits": oracle_hits,
        "minutes": round(minutes, 1),
        "trajectory": trajectory,
    }


def main():
    runs = [parse_run(d) for d in sys.argv[1:]]
    runs.sort(key=lambda r: (r["seed"], r["arm"]))
    header = ["seed", "arm", "fn_med", "fn_p90", "ge3/n", "qp", "stmt", "oracle", "min"]
    print("\t".join(header))
    for r in runs:
        print("\t".join(str(x) for x in [r["seed"], r["arm"], r["fn_median"], r["fn_p90"],
                                          f"{r['fn_ge3']}/{r['fn_n']}", r["qp"], r["stmt"],
                                          r["oracle_hits"], r["minutes"]]))
        for t in r["trajectory"]:
            print(f"    [adaptive] qp={t[0]} -> compose={t[1]} stop={t[2]}")

    # paired deltas adapt vs mid, adapt vs ctl, mid vs ctl
    by = {}
    for r in runs:
        by.setdefault(r["seed"], {})[r["arm"]] = r
    for a, b in [("adapt1", "mid1"), ("adapt1", "ctl1"), ("mid1", "ctl1")]:
        deltas = []
        for seed, arms in sorted(by.items()):
            if a in arms and b in arms:
                ra, rb = arms[a], arms[b]

                def sub(x, y):
                    return None if x is None or y is None else x - y

                deltas.append((seed, sub(ra["fn_ge3"], rb["fn_ge3"]),
                               None if None in (ra["qp"], rb["qp"]) else round(ra["qp"] - rb["qp"], 3),
                               None if None in (ra["stmt"], rb["stmt"]) else round(ra["stmt"] - rb["stmt"], 3)))
        if deltas:
            print(f"\npaired deltas {a} - {b} (ge3, qp, stmt):")
            for d in deltas:
                ge3 = "n/a" if d[1] is None else f"{d[1]:+d}"
                qp = "n/a" if d[2] is None else f"{d[2]:+}"
                stmt = "n/a" if d[3] is None else f"{d[3]:+}"
                print(f"  seed {d[0]}: ge3 {ge3}, qp {qp}, stmt {stmt}")


if __name__ == "__main__":
    main()
