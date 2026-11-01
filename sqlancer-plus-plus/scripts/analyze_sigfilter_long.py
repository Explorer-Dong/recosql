#!/usr/bin/env python3
"""Per-round analysis for long-run signature-filter experiments.

For each learning round, track:
  - cumulative denied functions learned so far (sigfilter runs)
  - filter skips in the round (denied + arity)
  - FUNCTION fragments validated / supported / invalid
  - repair-hint evictions (when a denied function falls out of the 16-entry hint pool)

Usage: analyze_sigfilter_long.py <log> [<log> ...]
"""
import re
import sys
from pathlib import Path

MAX_HINT_POOL = 16


def analyze(path):
    text = Path(path).read_text(encoding="utf-8", errors="replace")
    rounds = []
    positions = [m.start() for m in re.finditer(r"^Updating fragments from learner", text, re.M)]
    denied_cum = set()
    for i, start in enumerate(positions):
        end = positions[i + 1] if i + 1 < len(positions) else len(text)
        seg = text[start:end]
        for m in re.finditer(r"^(?:Signature filter|Function contract learned): denied function (\S+)", seg, re.M):
            denied_cum.add(m.group(1).lower())
        skips = len(re.findall(r"^Signature filter skipped denied function", seg, re.M)) + len(
            re.findall(r"^Signature filter skipped function .*? that already failed", seg, re.M))
        fn_sup = len(re.findall(r"^Fragment FUNCTION-(.*?) is supported$", seg, re.M))
        fn_inv = len(re.findall(r"^Fragment FUNCTION-(.*?) is invalid$", seg, re.M))
        hinted = "Validation feedback:" in seg
        # denied names still visible inside this round's injected hints
        hint_seg = seg[seg.find("Validation feedback:"):] if hinted else ""
        denied_in_hints = sum(1 for name in denied_cum if re.search(
            r"fragment=" + re.escape(name), hint_seg, re.I))
        rounds.append({
            "round": i + 1,
            "denied_cum": len(denied_cum),
            "skips": skips,
            "fn_validated": fn_sup + fn_inv,
            "fn_supported": fn_sup,
            "denied_in_hints": denied_in_hints if hinted else None,
        })
    print(f"file: {path}")
    print(f"learning_rounds: {len(rounds)}")
    print(f"total_denied_learned: {len(denied_cum)}")
    total_skips = sum(r["skips"] for r in rounds)
    total_fn = sum(r["fn_validated"] for r in rounds)
    total_fn_sup = sum(r["fn_supported"] for r in rounds)
    print(f"total_filter_skips: {total_skips}")
    print(f"function_validated: {total_fn} supported: {total_fn_sup}"
          + (f" ratio: {total_fn_sup / total_fn:.4f}" if total_fn else ""))
    print(f"function_validations_saved_by_filter: {total_skips}")
    half = len(rounds) // 2
    first = [r for r in rounds[:half] if r["fn_validated"]]
    second = [r for r in rounds[half:] if r["fn_validated"]]
    if first and second:
        r1 = sum(r["fn_supported"] for r in first) / sum(r["fn_validated"] for r in first)
        r2 = sum(r["fn_supported"] for r in second) / sum(r["fn_validated"] for r in second)
        print(f"fn_valid_ratio_first_half: {r1:.4f} second_half: {r2:.4f}")
    skips_first = sum(r["skips"] for r in rounds[:half])
    skips_second = sum(r["skips"] for r in rounds[half:])
    print(f"skips_first_half: {skips_first} skips_second_half: {skips_second}")
    print("round,denied_cum,skips,fn_validated,fn_supported,denied_in_hints")
    for r in rounds:
        print(f"{r['round']},{r['denied_cum']},{r['skips']},{r['fn_validated']},"
              f"{r['fn_supported']},{'-' if r['denied_in_hints'] is None else r['denied_in_hints']}")
    print()


if __name__ == "__main__":
    for log in sys.argv[1:]:
        analyze(log)
