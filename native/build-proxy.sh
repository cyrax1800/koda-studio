#!/bin/sh
set -e
repo=$(cd "$(dirname "$0")/.." && pwd)
if ! command -v c++ >/dev/null 2>&1; then
  echo "c++ compiler not found; skipping native koda-lsp proxy build" >&2
  exit 0
fi
if [ "${KODA_PORTABLE:-0}" = "1" ]; then
  repo_macro=""
  node_macro="node"
else
  repo_macro="$repo"
  node_macro=$(command -v node || echo node)
fi
mkdir -p "$repo/server"
out="$repo/server/koda-lsp"
tmp="$out.tmp.$$"
c++ -O3 -std=c++20 -Wall -Wextra -pthread \
  -DKODA_REPO_ROOT="\"$repo_macro\"" \
  -DKODA_NODE="\"$node_macro\"" \
  "$repo/native/koda-lsp.cpp" -o "$tmp"
mv -f "$tmp" "$out"
chmod +x "$out"
echo "Built $out"
