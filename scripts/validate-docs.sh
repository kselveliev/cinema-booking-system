#!/usr/bin/env bash
# Validates documentation: every ```mermaid block renders (mermaid-cli in Docker) and relative links resolve.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
python3 "$ROOT/scripts/check_links.py"

# Extract mermaid blocks into numbered .mmd files
n=0
while IFS= read -r -d '' md; do
  awk -v out="$WORK" -v base="$(basename "$md" .md)" '
    /^```mermaid/ {inblock=1; i++; file=sprintf("%s/%s-%02d.mmd", out, base, i); next}
    /^```/ && inblock {inblock=0; next}
    inblock {print > file}' "$md"
done < <(find "$ROOT" -name '*.md' -not -path '*/target/*' -not -path '*/.git/*' -print0)
n=$(ls "$WORK"/*.mmd 2>/dev/null | wc -l | tr -d ' ')
echo "rendering $n mermaid diagrams..."
fail=0
for f in "$WORK"/*.mmd; do
  if ! docker run --rm -u "$(id -u):$(id -g)" -v "$WORK:/data" minlag/mermaid-cli:11.4.2 \
       -i "/data/$(basename "$f")" -o "/data/$(basename "$f" .mmd).svg" -q >/dev/null 2>"$WORK/err.txt"; then
    echo "FAILED: $(basename "$f")"; cat "$WORK/err.txt" | head -5; fail=1
  fi
done
[[ $fail == 0 ]] && echo "all $n diagrams render" || { echo "diagram validation failed"; exit 1; }
