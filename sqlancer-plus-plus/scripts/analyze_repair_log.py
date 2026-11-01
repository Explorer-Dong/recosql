#!/usr/bin/env python3
"""Extract repair-loop experiment metrics from a ShQveL run log.

Metrics (per INSIGHTS.md 思路 1):
  - learning rounds per fragment class
  - supported / invalid fragment counts and valid fragment ratio
  - repeated rejections (same fragment name rejected in more than one round)
  - repair feedback recorded / injected into prompts
  - final statement & query pair success rates
  - failure taxonomy counts and same-class recurrence rate when repair advice is enabled
  - contract-summary prompt injection counts
"""
import argparse
import re
from collections import Counter


def per_round_stats(text):
    """Split the log into learning-round segments and report validation outcome per round.

    A round starts at 'Updating fragments from learner' (or '... for type X'). The round is
    'hinted' when a 'Validation feedback:' prompt section appears between the round marker and
    its validation results.
    """
    rounds = []
    marker = re.compile(r"^Updating fragments from learner", re.M)
    positions = [m.start() for m in marker.finditer(text)]
    for i, pos in enumerate(positions):
        end = positions[i + 1] if i + 1 < len(positions) else len(text)
        seg = text[pos:end]
        hinted = "Validation feedback:" in seg
        supported = len(re.findall(r"^Fragment (.*?) is supported$", seg, re.M))
        invalid = len(re.findall(r"^Fragment (.*?) is invalid$", seg, re.M))
        total = supported + invalid
        rounds.append({
            "hinted": hinted,
            "supported": supported,
            "invalid": invalid,
            "total": total,
            "ratio": supported / total if total else None,
        })
    return rounds


def analyze(path):
    text = open(path, encoding="utf-8", errors="replace").read()

    rounds = len(re.findall(r"^Updating fragments from learner", text, re.M))
    supported = re.findall(r"^Fragment (.*?) is supported$", text, re.M)
    invalid = re.findall(r"^Fragment (.*?) is invalid$", text, re.M)
    recorded = len(re.findall(r"^Recorded repair feedback: ", text, re.M))
    # prompt injection: "Validation feedback:" inside a printed user prompt
    injected = len(re.findall(r"Validation feedback:", text))
    # fragments whose prompt contained repair hints (dedupe by prompt blocks)
    prompts_with_hints = len(re.findall(r"Validation feedback:\nPreviously rejected", text))

    rejected_names = Counter(invalid)
    repeated = {name: cnt for name, cnt in rejected_names.items() if cnt > 1}
    failure_classes = re.findall(r"^Classified validation failure: .*?\bclass=([A-Z_]+)", text, re.M)
    class_constraint_source = "Classified validation failure"
    if not failure_classes:
        failure_classes = re.findall(r"^Recorded repair feedback: .*?\bclass=([A-Z_]+)", text, re.M)
        class_constraint_source = "Recorded repair feedback"
    class_counts = Counter(failure_classes)
    repeated_class_events = sum(count - 1 for count in class_counts.values() if count > 1)
    class_recurrence = repeated_class_events / len(failure_classes) if failure_classes else None
    constraints = [c.strip() for c in re.findall(
        rf"^{re.escape(class_constraint_source)}: .*?\bconstraint=(.*?) advice=", text, re.M)
                   if c.strip()]
    contract_prompts = len(re.findall(r"Dialect contract summary:\n", text))
    missing_summaries = re.findall(r"known_missing_functions: ([^\n]+)", text)
    arity_summaries = re.findall(r"known_rejected_function_arities: ([^\n]+)", text)
    latest_missing = [item.strip() for item in (missing_summaries[-1].split(",") if missing_summaries else [])
                      if item.strip()]
    latest_arities = [item.strip() for item in (arity_summaries[-1].split(",") if arity_summaries else [])
                      if item.strip()]

    qp = re.findall(r"Success rate for query pairs: ([0-9.]+)", text)
    stmt = re.findall(r"Success rate for statements: ([0-9.]+)", text)

    total_validated = len(supported) + len(invalid)
    ratio = (len(supported) / total_validated) if total_validated else None

    print(f"file: {path}")
    print(f"learning_rounds: {rounds}")
    print(f"fragments_supported: {len(supported)}")
    print(f"fragments_invalid: {len(invalid)}")
    print(f"valid_fragment_ratio: {ratio:.4f}" if ratio is not None else "valid_fragment_ratio: n/a")
    print(f"validation_rejection_rate: {(len(invalid) / total_validated):.4f}" if total_validated else
          "validation_rejection_rate: n/a")
    print(f"repair_feedback_recorded: {recorded}")
    print(f"repair_hints_injected_prompts: {prompts_with_hints}")
    print(f"contract_summary_prompts: {contract_prompts}")
    if contract_prompts:
        print(f"latest_contract_missing_functions: {len(latest_missing)}")
        print(f"latest_contract_rejected_arities: {len(latest_arities)}")

    round_list = per_round_stats(text)
    hinted = [r for r in round_list if r["hinted"] and r["total"]]
    unhinted = [r for r in round_list if not r["hinted"] and r["total"]]
    if hinted:
        hs = sum(r["supported"] for r in hinted)
        ht = sum(r["total"] for r in hinted)
        print(f"hinted_rounds: {len(hinted)} valid_ratio_hinted: {hs / ht:.4f} ({hs}/{ht})")
    else:
        print("hinted_rounds: 0")
    if unhinted:
        us = sum(r["supported"] for r in unhinted)
        ut = sum(r["total"] for r in unhinted)
        print(f"unhinted_rounds: {len(unhinted)} valid_ratio_unhinted: {us / ut:.4f} ({us}/{ut})")

    print(f"repeated_rejections: {len(repeated)}")
    for name, cnt in sorted(repeated.items(), key=lambda kv: -kv[1])[:10]:
        print(f"  repeated: {name} x{cnt}")
    if failure_classes:
        print("failure_classes:")
        for name, cnt in sorted(class_counts.items(), key=lambda kv: (-kv[1], kv[0])):
            print(f"  class: {name} x{cnt}")
        print(f"same_class_recurrence_rate: {class_recurrence:.4f}")
        print(f"constraints_extracted: {len(constraints)}")
        for constraint, cnt in Counter(constraints).most_common(10):
            print(f"  constraint: {constraint} x{cnt}")
    else:
        print("failure_classes: n/a")
    print(f"query_pair_success: {qp[-1] if qp else 'n/a'}")
    print(f"statement_success: {stmt[-1] if stmt else 'n/a'}")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("logs", nargs="+")
    args = parser.parse_args()
    for log in args.logs:
        analyze(log)
        print()
