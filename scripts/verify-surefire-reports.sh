#!/usr/bin/env bash
set -euo pipefail

context="default"
min_mtime=""
expect_dialect=""

while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --context)
      context="${2:?Missing --context value}"
      shift 2
      ;;
    --min-mtime)
      min_mtime="${2:?Missing --min-mtime value}"
      shift 2
      ;;
    --expect-dialect)
      expect_dialect="${2:?Missing --expect-dialect value}"
      shift 2
      ;;
    --)
      shift
      break
      ;;
    -*)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
    *)
      break
      ;;
  esac
done

if [[ "$#" -eq 0 ]]; then
  echo "Usage: $0 [--context <label>] [--min-mtime <epoch-seconds>] [--expect-dialect mysql|postgresql] <xml-path>[:<expected-fqcn>]:<min-tests> [...]" >&2
  exit 2
fi

python3 - "$context" "$min_mtime" "$expect_dialect" "$@" <<'PY'
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

context = sys.argv[1]
min_mtime_raw = sys.argv[2]
expect_dialect = sys.argv[3].strip().lower()
specs = sys.argv[4:]

min_mtime = float(min_mtime_raw) if min_mtime_raw else None
if expect_dialect and expect_dialect not in ("mysql", "postgresql"):
    print(f"[FAIL][{context}] unsupported --expect-dialect: {expect_dialect}", file=sys.stderr)
    sys.exit(2)

DIALECT_RULES = {
    "mysql": {
        "required_patterns": [
            (r"jdbc:mysql://", "JDBC URL jdbc:mysql://"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*product=MySQL\b", "live JDBC metadata product=MySQL"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*version=8\.4\.", "live JDBC metadata version=8.4.*"),
        ],
        "forbidden_patterns": [
            (r"jdbc:postgresql://", "PostgreSQL JDBC URL"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*product=PostgreSQL\b", "PostgreSQL JDBC metadata"),
            (r"\btc\.postgres:", "Testcontainers postgres image"),
        ],
    },
    "postgresql": {
        "required_patterns": [
            (r"jdbc:postgresql://", "JDBC URL jdbc:postgresql://"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*product=PostgreSQL\b", "live JDBC metadata product=PostgreSQL"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*version=16\.", "live JDBC metadata version=16.*"),
        ],
        "forbidden_patterns": [
            (r"jdbc:mysql://", "MySQL JDBC URL"),
            (r"\[YCR-DIALECT-EVIDENCE\][^\n]*product=MySQL\b", "MySQL JDBC metadata"),
            (r"\btc\.mysql:", "Testcontainers mysql image"),
        ],
    },
}


def parse_spec(spec: str):
    parts = spec.rsplit(":", 2)
    if len(parts) == 3 and parts[2].isdigit():
        path_str, expected_fqcn, min_str = parts
        return Path(path_str), expected_fqcn, int(min_str)
    parts2 = spec.rsplit(":", 1)
    if len(parts2) == 2 and parts2[1].isdigit():
        path = Path(parts2[0])
        stem = path.name
        expected_fqcn = stem[len("TEST-"):-len(".xml")] if stem.startswith("TEST-") and stem.endswith(".xml") else ""
        return path, expected_fqcn, int(parts2[1])
    path = Path(spec)
    stem = path.name
    expected_fqcn = stem[len("TEST-"):-len(".xml")] if stem.startswith("TEST-") and stem.endswith(".xml") else ""
    return path, expected_fqcn, 1


total_executed = 0
failed = False

for spec in specs:
    path, expected_fqcn, min_tests = parse_spec(spec)
    reasons = []

    if not path.is_file():
        print(f"[FAIL][{context}] missing surefire report: {path}", file=sys.stderr)
        failed = True
        continue

    stat = path.stat()
    if stat.st_size <= 0:
        print(f"[FAIL][{context}] empty surefire report: {path}", file=sys.stderr)
        failed = True
        continue

    if min_mtime is not None and stat.st_mtime < min_mtime:
        reasons.append(f"stale report mtime={stat.st_mtime:.3f} < min_mtime={min_mtime:.3f}")

    try:
        root = ET.parse(path).getroot()
    except ET.ParseError as exc:
        print(f"[FAIL][{context}] malformed XML in {path}: {exc}", file=sys.stderr)
        failed = True
        continue

    if root.tag != "testsuite":
        reasons.append(f"unexpected root tag={root.tag}")

    suite_name = root.attrib.get("name", "")
    if expected_fqcn and suite_name != expected_fqcn:
        reasons.append(f"testsuite name mismatch: expected={expected_fqcn}, actual={suite_name or '<empty>'}")

    tests = int(root.attrib.get("tests", "0"))
    failures = int(root.attrib.get("failures", "0"))
    errors = int(root.attrib.get("errors", "0"))
    skipped = int(root.attrib.get("skipped", "0"))

    testcases = root.findall("testcase")
    testcase_count = len(testcases)
    testcase_skipped = sum(1 for tc in testcases if tc.find("skipped") is not None)
    testcase_failures = sum(1 for tc in testcases if tc.find("failure") is not None)
    testcase_errors = sum(1 for tc in testcases if tc.find("error") is not None)

    if testcase_count != tests:
        reasons.append(f"testcase element count={testcase_count} != testsuite tests={tests}")
    if testcase_skipped != skipped:
        reasons.append(f"testcase skipped elements={testcase_skipped} != testsuite skipped={skipped}")
    if testcase_failures != failures:
        reasons.append(f"testcase failure elements={testcase_failures} != testsuite failures={failures}")
    if testcase_errors != errors:
        reasons.append(f"testcase error elements={testcase_errors} != testsuite errors={errors}")

    if expected_fqcn:
        wrong_classnames = sorted({
            tc.attrib.get("classname", "")
            for tc in testcases
            if tc.attrib.get("classname", "") != expected_fqcn
            and not tc.attrib.get("classname", "").startswith(expected_fqcn + "$")
        })
        if wrong_classnames:
            reasons.append(f"testcase classname mismatch: expected={expected_fqcn}, found={wrong_classnames}")

    executed = tests - skipped
    total_executed += max(executed, 0)

    if tests <= 0 or executed < min_tests:
        reasons.append(f"executed={executed} < min={min_tests}")
    if skipped > 0:
        reasons.append(f"skipped={skipped}")
    if failures > 0:
        reasons.append(f"failures={failures}")
    if errors > 0:
        reasons.append(f"errors={errors}")

    if expect_dialect:
        system_out_chunks = [el.text or "" for el in root.findall(".//system-out")]
        system_out_text = "\n".join(system_out_chunks)
        rules = DIALECT_RULES[expect_dialect]
        for pattern, desc in rules["required_patterns"]:
            if not re.search(pattern, system_out_text):
                reasons.append(f"missing {expect_dialect} runtime evidence ({desc})")
        for pattern, desc in rules["forbidden_patterns"]:
            if re.search(pattern, system_out_text):
                reasons.append(f"found conflicting dialect evidence ({desc})")
        if expected_fqcn and f"testClass={expected_fqcn}" not in system_out_text:
            reasons.append(f"missing dialect evidence bound to testClass={expected_fqcn}")

    status = "PASS"
    if reasons:
        status = "FAIL"
        failed = True

    detail = f" ({'; '.join(reasons)})" if reasons else ""
    stream = sys.stderr if status == "FAIL" else sys.stdout
    print(
        f"[{status}][{context}] {suite_name or path.name}: "
        f"tests={tests}, executed={executed}, skipped={skipped}, failures={failures}, errors={errors}{detail}",
        file=stream,
    )

print(f"[SUMMARY][{context}] reports={len(specs)}, total_executed={total_executed}, dialect={expect_dialect or 'n/a'}")
if failed or total_executed <= 0:
    sys.exit(1)
PY
