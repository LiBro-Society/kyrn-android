#!/usr/bin/env bash
# Fail-closed verification that every third-party GitHub Action in .github/workflows/
# is pinned to a full 40-character lowercase hexadecimal commit SHA.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
WORKFLOW_DIR="${1:-$PROJECT_ROOT/.github/workflows}"

if [ ! -d "$WORKFLOW_DIR" ]; then
  echo "error: workflow directory not found: $WORKFLOW_DIR" >&2
  exit 1
fi

checked=0
violations=0

shopt -s nullglob
for wf in "$WORKFLOW_DIR"/*.yml "$WORKFLOW_DIR"/*.yaml; do
  line_no=0
  while IFS= read -r raw_line || [ -n "$raw_line" ]; do
    line_no=$((line_no + 1))
    # Strip trailing CR if present
    line="${raw_line%$'\r'}"
    # Skip full-line comments
    if [[ "$line" =~ ^[[:space:]]*# ]]; then
      continue
    fi
    # Match YAML "uses:" directives (step or reusable workflow)
    if [[ "$line" =~ ^[[:space:]]*-?[[:space:]]*uses:[[:space:]]*([^[:space:]#]+) ]]; then
      ref="${BASH_REMATCH[1]}"
      # Strip surrounding single or double quotes if any
      ref="${ref#\"}"
      ref="${ref%\"}"
      ref="${ref#\'}"
      ref="${ref%\'}"
      # Local actions (./...) are in-repo and exempt from external SHA pinning
      if [[ "$ref" == ./* ]]; then
        continue
      fi
      checked=$((checked + 1))
      if [[ ! "$ref" =~ ^[^@]+@[0-9a-f]{40}$ ]]; then
        echo "error: unpinned GitHub Action in ${wf}:${line_no}: ${ref}" >&2
        violations=$((violations + 1))
      fi
    fi
  done < "$wf"
done

if [ "$checked" -eq 0 ]; then
  echo "error: no external GitHub Action uses: references found in $WORKFLOW_DIR" >&2
  exit 1
fi

if [ "$violations" -gt 0 ]; then
  echo "error: found ${violations} unpinned GitHub Action reference(s)" >&2
  exit 1
fi

echo "Verified ${checked} GitHub Action reference(s): all pinned to 40-char commit SHAs."
