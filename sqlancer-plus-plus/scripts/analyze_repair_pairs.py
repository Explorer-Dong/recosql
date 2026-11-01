#!/usr/bin/env python3
"""Compare paired ShQveL repair-hint A/B logs by seed.

The log naming convention follows run_repair_ab.sh:
  <dbms>-seed<seed>-<tag>.log
"""
import argparse
import re
from collections import Counter
from pathlib import Path


def parse_metric(pattern, text, default=None, cast=float):
    matches = re.findall(pattern, text, re.M)
    if not matches:
        return default
    return cast(matches[-1])


def parse_log(path):
    text = path.read_text(encoding="utf-8", errors="replace")
    supported_rows = re.findall(r"^Fragment (.*?) is supported$", text, re.M)
    invalid_rows = re.findall(r"^Fragment (.*?) is invalid$", text, re.M)
    supported = len(supported_rows)
    invalid = len(invalid_rows)
    total = supported + invalid
    function_supported = sum(1 for name in supported_rows if name.startswith("FUNCTION-"))
    function_invalid = sum(1 for name in invalid_rows if name.startswith("FUNCTION-"))
    function_total = function_supported + function_invalid
    hinted_segments = []
    positions = [m.start() for m in re.finditer(r"^Updating fragments from learner", text, re.M)]
    for i, start in enumerate(positions):
        end = positions[i + 1] if i + 1 < len(positions) else len(text)
        segment = text[start:end]
        if "Validation feedback:" not in segment:
            continue
        hinted_supported = len(re.findall(r"^Fragment (.*?) is supported$", segment, re.M))
        hinted_invalid = len(re.findall(r"^Fragment (.*?) is invalid$", segment, re.M))
        hinted_segments.append((hinted_supported, hinted_invalid))
    hinted_supported = sum(pair[0] for pair in hinted_segments)
    hinted_invalid = sum(pair[1] for pair in hinted_segments)
    hinted_total = hinted_supported + hinted_invalid
    failure_classes = re.findall(r"^Classified validation failure: .*?\bclass=([A-Z_]+)", text, re.M)
    class_constraint_source = "Classified validation failure"
    if not failure_classes:
        failure_classes = re.findall(r"^Recorded repair feedback: .*?\bclass=([A-Z_]+)", text, re.M)
        class_constraint_source = "Recorded repair feedback"
    class_counts = Counter(failure_classes)
    repeated_class_events = sum(count - 1 for count in class_counts.values() if count > 1)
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
    # novelty / whitelist precision for function fragments
    valid_fn_pairs = set()
    for name in supported_rows:
        if name.startswith("FUNCTION-"):
            parts = name.split("-", 2)
            if len(parts) == 3:
                valid_fn_pairs.add((parts[2].strip().lower(), parts[1]))
    whitelist = set()
    for m in re.finditer(r"known_working_functions \(name/arity, prefer these\): ([^\n]+)", text):
        for tok in m.group(1).split(","):
            tok = tok.strip()
            if "/" in tok:
                nm, arity = tok.rsplit("/", 1)
                whitelist.add((nm.strip().lower(), arity))
    wl_hits = sum(1 for n, k in valid_fn_pairs if (n, k) in whitelist) if whitelist else None
    new_discoveries = (len(valid_fn_pairs) - wl_hits) if wl_hits is not None else None

    def nesting(s):
        d = mx = 0
        for ch in s:
            if ch == "(":
                d += 1
                mx = max(mx, d)
            elif ch == ")":
                d -= 1
        return mx

    stmts = [q for q in re.findall(r"^(?:-- )?(?:SELECT|UPDATE|INSERT|DELETE) .+$", text, re.M) if "(" in q]
    depths = sorted(nesting(q) for q in stmts) if stmts else []
    return {
        "path": path,
        "supported": supported,
        "invalid": invalid,
        "valid_ratio": supported / total if total else None,
        "function_valid_ratio": function_supported / function_total if function_total else None,
        "function_total": function_total,
        "sig_mismatch_count": class_counts.get("SIGNATURE_MISMATCH", 0),
        "sig_filter_denied_skips": len(re.findall(r"^Signature filter skipped denied function", text, re.M)),
        "sig_filter_arity_skips": len(re.findall(r"^Signature filter skipped function .*? that already failed", text, re.M)),
        "denied_functions_learned": len(re.findall(
            r"^(?:Signature filter|Function contract learned): denied function", text, re.M)),
        "contract_summary_prompts": contract_prompts,
        "latest_contract_missing_functions": len(latest_missing),
        "latest_contract_rejected_arities": len(latest_arities),
        "unique_valid_fn_names": len(set(n for n, _ in valid_fn_pairs)),
        "whitelist_hits": wl_hits,
        "new_discoveries": new_discoveries,
        "depth_median": depths[len(depths) // 2] if depths else None,
        "depth_p90": depths[int(len(depths) * 0.9)] if len(depths) > 1 else (depths[0] if depths else None),
        "depth_max": depths[-1] if depths else None,
        "oracle_mismatches": len(re.findall(r"Found a potential bug|result sets mismatch", text)),
        "learning_rounds": len(positions),
        "rag_calls": len(re.findall(r"^Execute \[.*chat\.py", text, re.M)),
        "recorded": len(re.findall(r"^Recorded repair feedback: ", text, re.M)),
        "hinted_prompts": len(re.findall(r"Validation feedback:\nPreviously rejected", text)),
        "hinted_valid_ratio": hinted_supported / hinted_total if hinted_total else None,
        "query_pair_success": parse_metric(r"Success rate for query pairs: ([0-9.]+)", text),
        "statement_success": parse_metric(r"Success rate for statements: ([0-9.]+)", text),
        "exceptions": len(re.findall(r"^(?:java\.)?\w+(?:\.\w+)*(?:Exception|Error):", text, re.M)),
        "already_exists": len(re.findall(r"Relation .* already exists|already exists", text)),
        "failure_class_recurrence": repeated_class_events / len(failure_classes) if failure_classes else None,
        "constraints_extracted": len(constraints),
        "top_failure_class": class_counts.most_common(1)[0][0] if class_counts else "n/a",
    }


def discover_pairs(log_dir, dbms, vanilla_tag, repair_tag):
    pattern = re.compile(rf"^{re.escape(dbms)}-seed(\d+)-(.+)\.log$")
    grouped = {}
    for path in Path(log_dir).glob(f"{dbms}-seed*-*.log"):
        match = pattern.match(path.name)
        if not match:
            continue
        seed, tag = match.groups()
        if tag in {vanilla_tag, repair_tag}:
            grouped.setdefault(seed, {})[tag] = path
    return {seed: tags for seed, tags in sorted(grouped.items()) if vanilla_tag in tags and repair_tag in tags}


def fmt(value):
    if value is None:
        return "n/a"
    return f"{value:.4f}"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--log-dir", default="../new-sys-logs/legacy/repair-ab")
    parser.add_argument("--dbms", default="crate")
    parser.add_argument("--vanilla-tag", default="vanilla3")
    parser.add_argument("--repair-tag", default="repair3")
    args = parser.parse_args()

    pairs = discover_pairs(args.log_dir, args.dbms, args.vanilla_tag, args.repair_tag)
    if not pairs:
        raise SystemExit("no complete log pairs found")

    deltas = []
    stmt_deltas = []
    qp_deltas = []
    hinted_ratios = []
    recurrence_rates = []
    print("seed,vanilla_valid,repair_valid,delta_valid,repair_hinted_valid,vanilla_stmt,repair_stmt,delta_stmt,"
          "vanilla_qp,repair_qp,delta_qp,repair_hinted_prompts,vanilla_exceptions,repair_exceptions,"
          "vanilla_already_exists,repair_already_exists,repair_failure_class_recurrence,"
          "repair_constraints_extracted,repair_top_failure_class,"
          "vanilla_fn_valid,repair_fn_valid,delta_fn_valid,vanilla_sig_mismatch,repair_sig_mismatch,"
          "repair_denied_skips,repair_arity_skips,repair_denied_learned,"
          "repair_contract_prompts,repair_contract_missing,repair_contract_arities")
    for seed, paths in pairs.items():
        vanilla = parse_log(paths[args.vanilla_tag])
        repair = parse_log(paths[args.repair_tag])
        delta_valid = None
        if vanilla["valid_ratio"] is not None and repair["valid_ratio"] is not None:
            delta_valid = repair["valid_ratio"] - vanilla["valid_ratio"]
            deltas.append(delta_valid)
        delta_stmt = None
        if vanilla["statement_success"] is not None and repair["statement_success"] is not None:
            delta_stmt = repair["statement_success"] - vanilla["statement_success"]
            stmt_deltas.append(delta_stmt)
        delta_qp = None
        if vanilla["query_pair_success"] is not None and repair["query_pair_success"] is not None:
            delta_qp = repair["query_pair_success"] - vanilla["query_pair_success"]
            qp_deltas.append(delta_qp)
        if repair["hinted_valid_ratio"] is not None:
            hinted_ratios.append(repair["hinted_valid_ratio"])
        if repair["failure_class_recurrence"] is not None:
            recurrence_rates.append(repair["failure_class_recurrence"])
        print(",".join([
            seed,
            fmt(vanilla["valid_ratio"]),
            fmt(repair["valid_ratio"]),
            fmt(delta_valid),
            fmt(repair["hinted_valid_ratio"]),
            fmt(vanilla["statement_success"]),
            fmt(repair["statement_success"]),
            fmt(delta_stmt),
            fmt(vanilla["query_pair_success"]),
            fmt(repair["query_pair_success"]),
            fmt(delta_qp),
            str(repair["hinted_prompts"]),
            str(vanilla["exceptions"]),
            str(repair["exceptions"]),
            str(vanilla["already_exists"]),
            str(repair["already_exists"]),
            fmt(repair["failure_class_recurrence"]),
            str(repair["constraints_extracted"]),
            repair["top_failure_class"],
            fmt(vanilla["function_valid_ratio"]),
            fmt(repair["function_valid_ratio"]),
            fmt((repair["function_valid_ratio"] - vanilla["function_valid_ratio"])
                if vanilla["function_valid_ratio"] is not None
                and repair["function_valid_ratio"] is not None else None),
            str(vanilla["sig_mismatch_count"]),
            str(repair["sig_mismatch_count"]),
            str(repair["sig_filter_denied_skips"]),
            str(repair["sig_filter_arity_skips"]),
            str(repair["denied_functions_learned"]),
            str(repair["contract_summary_prompts"]),
            str(repair["latest_contract_missing_functions"]),
            str(repair["latest_contract_rejected_arities"]),
        ]))

    print()
    if deltas:
        print(f"mean_delta_valid_ratio: {sum(deltas) / len(deltas):.4f}")
    fn_deltas = []
    for seed, paths in pairs.items():
        vanilla = parse_log(paths[args.vanilla_tag])
        repair = parse_log(paths[args.repair_tag])
        if vanilla["function_valid_ratio"] is not None and repair["function_valid_ratio"] is not None:
            fn_deltas.append(repair["function_valid_ratio"] - vanilla["function_valid_ratio"])
    if fn_deltas:
        print(f"mean_delta_function_valid_ratio: {sum(fn_deltas) / len(fn_deltas):.4f}")
    if stmt_deltas:
        print(f"mean_delta_statement_success: {sum(stmt_deltas) / len(stmt_deltas):.4f}")
    if qp_deltas:
        print(f"mean_delta_query_pair_success: {sum(qp_deltas) / len(qp_deltas):.4f}")
    if hinted_ratios:
        print(f"mean_repair_hinted_valid_ratio: {sum(hinted_ratios) / len(hinted_ratios):.4f}")
    if recurrence_rates:
        print(f"mean_repair_failure_class_recurrence: {sum(recurrence_rates) / len(recurrence_rates):.4f}")
    print(f"pairs: {len(pairs)}")


if __name__ == "__main__":
    main()
