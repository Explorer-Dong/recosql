#!/usr/bin/env python3
"""Statement-level expression depth analysis for --print-statements logs.

Parses executed-statement lines from one or more stdout logs and reports the
distribution of function-nesting depth and paren nesting per statement, both
over all statements and over expression-bearing statements (SELECT / WHERE /
ON / SET clauses, i.e. where generated expressions live).

Usage: analyze_depth.py LOG [LOG ...] [--json]
"""
import argparse
import json
import re
import statistics
import sys

STMT_RE = re.compile(
    r"^\s*(SELECT|INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE|MERGE)\b", re.IGNORECASE
)
# expression-bearing statements: generated expressions appear in these clauses
EXPR_BEARING_RE = re.compile(r"\b(SELECT|WHERE|ON|SET|HAVING|WHEN|THEN|ELSE)\b", re.IGNORECASE)
STRING_RE = re.compile(r"'(?:[^']|'')*'|\"[^\"]*\"")
FUNC_PAREN_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)\s*\($")

OPERATOR_TOKENS = re.compile(
    r"\b(AND|OR|NOT|LIKE|ILIKE|BETWEEN|IN|IS|SIMILAR)\b|"
    r"(?<=[\w)\]])\s*(&&|\|\||<>|!=|<=|>=|=|<|>|&|\||\+|-|\*|/|%)",
    re.IGNORECASE,
)


def strip_sql_comments(line):
    return re.sub(r"--.*$", "", line)


def function_nesting(sql):
    """Exact max nesting of function applications using an explicit stack."""
    stack = []  # entries: True=function paren, False=plain
    max_depth = 0
    fn_depth = 0
    i = 0
    n = len(sql)
    while i < n:
        ch = sql[i]
        if ch == "(":
            j = i - 1
            while j >= 0 and sql[j].isspace():
                j -= 1
            if j >= 0 and (sql[j].isalpha() or sql[j] == "_"):
                k = j
                while k >= 0 and (sql[k].isalnum() or sql[k] == "_"):
                    k -= 1
                ident = sql[k + 1 : j + 1]
                if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", ident):
                    stack.append(True)
                    fn_depth += 1
                    max_depth = max(max_depth, fn_depth)
                    i += 1
                    continue
            stack.append(False)
        elif ch == ")":
            if stack:
                was_fn = stack.pop()
                if was_fn:
                    fn_depth -= 1
        i += 1
    return max_depth


def paren_nesting(sql):
    depth = 0
    max_depth = 0
    for ch in sql:
        if ch == "(":
            depth += 1
            max_depth = max(max_depth, depth)
        elif ch == ")":
            depth = max(0, depth - 1)
    return max_depth


def analyze(log_text):
    all_fn, expr_fn, all_paren, ops = [], [], [], []
    for raw in log_text.splitlines():
        line = strip_sql_comments(raw).strip().rstrip(";")
        if not STMT_RE.match(line):
            continue
        clean = STRING_RE.sub("''", line)
        fn = function_nesting(clean)
        all_fn.append(fn)
        if EXPR_BEARING_RE.search(clean):
            expr_fn.append(fn)
        all_paren.append(paren_nesting(clean))
        ops.append(len(OPERATOR_TOKENS.findall(clean)))
    return all_fn, expr_fn, all_paren, ops


def stats(values):
    if not values:
        return {"n": 0}
    s = sorted(values)
    p90 = s[min(len(s) - 1, int(round(0.9 * len(s)) - 1))]
    return {
        "n": len(s),
        "median": statistics.median(s),
        "p90": p90,
        "max": max(s),
        "ge2": sum(1 for v in s if v >= 2),
        "ge3": sum(1 for v in s if v >= 3),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("logs", nargs="+")
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    report = {}
    for path in args.logs:
        with open(path, errors="replace") as fh:
            text = fh.read()
        all_fn, expr_fn, all_paren, ops = analyze(text)
        report[path] = {
            "statements": stats(all_fn),
            "expression_bearing_fn_nesting": stats(expr_fn),
            "paren_nesting": stats(all_paren),
            "operator_tokens_total": sum(ops),
            "success_rates": re.findall(r"Success rate.*", text)[-2:],
        }
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        for path, r in report.items():
            print(f"== {path}")
            for k, v in r.items():
                print(f"  {k}: {v}")


if __name__ == "__main__":
    sys.exit(main())
