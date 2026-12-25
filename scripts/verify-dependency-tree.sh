#!/usr/bin/env bash
set -euo pipefail

tree_file=""
expect_root=""
min_mtime=""
forbid_patterns=()

while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --file)
      tree_file="${2:?Missing --file value}"
      shift 2
      ;;
    --expect-root)
      expect_root="${2:?Missing --expect-root value}"
      shift 2
      ;;
    --min-mtime)
      min_mtime="${2:?Missing --min-mtime value}"
      shift 2
      ;;
    --forbid)
      forbid_patterns+=("${2:?Missing --forbid pattern}")
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

if [[ -z "${tree_file}" || -z "${expect_root}" ]]; then
  echo "Usage: $0 --file <path> --expect-root <coord-prefix> [--min-mtime <epoch>] [--forbid <regex> ...]" >&2
  exit 2
fi

python3 - "${tree_file}" "${expect_root}" "${min_mtime}" "${forbid_patterns[@]}" <<'PY'
import os
import re
import sys
from pathlib import Path

tree_path = Path(sys.argv[1])
expect_root = sys.argv[2]
min_mtime_raw = sys.argv[3]
forbid_patterns = sys.argv[4:]

if not tree_path.is_file():
    print(f"[FAIL][dependency-tree] file does not exist: {tree_path}", file=sys.stderr)
    sys.exit(1)

if not os.access(tree_path, os.R_OK):
    print(f"[FAIL][dependency-tree] file is not readable: {tree_path}", file=sys.stderr)
    sys.exit(1)

stat = tree_path.stat()
if stat.st_size <= 0:
    print(f"[FAIL][dependency-tree] file is empty: {tree_path}", file=sys.stderr)
    sys.exit(1)

if min_mtime_raw:
    min_mtime = float(min_mtime_raw)
    if stat.st_mtime < min_mtime:
        print(
            f"[FAIL][dependency-tree] stale file mtime={stat.st_mtime:.3f} < min_mtime={min_mtime:.3f}: {tree_path}",
            file=sys.stderr,
        )
        sys.exit(1)

try:
    content = tree_path.read_text(encoding="utf-8")
except Exception as exc:
    print(f"[FAIL][dependency-tree] failed to read {tree_path}: {exc}", file=sys.stderr)
    sys.exit(1)

lines = [line for line in content.splitlines() if line.strip()]
if not lines:
    print(f"[FAIL][dependency-tree] file contains only whitespace: {tree_path}", file=sys.stderr)
    sys.exit(1)

if not any(expect_root in line for line in lines):
    print(
        f"[FAIL][dependency-tree] missing expected root coordinate '{expect_root}' in {tree_path}",
        file=sys.stderr,
    )
    sys.exit(1)

violations = []
for pattern in forbid_patterns:
    compiled = re.compile(pattern)
    matched = [line for line in lines if compiled.search(line)]
    if matched:
        violations.append((pattern, matched))

if violations:
    for pattern, matched in violations:
        print(f"[FAIL][dependency-tree] forbidden dependency pattern '{pattern}' matched in {tree_path}:", file=sys.stderr)
        for line in matched:
            print(f"  {line}", file=sys.stderr)
    sys.exit(1)

print(
    f"[PASS][dependency-tree] {tree_path}: non-empty ({len(lines)} lines), root='{expect_root}', "
    f"checked {len(forbid_patterns)} forbidden pattern(s)"
)
PY
