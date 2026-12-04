#!/bin/sh
set -e
repo=$(cd "$(dirname "$0")/.." && pwd)
[ -f "$repo/server/koda-sync.jar" ] || (cd "$repo" && npm run build:sidecar)
sh "$repo/native/build-wordindex.sh"
[ -x "$repo/server/kotlin-lsp/bin/kotlin-lsp" ] || (cd "$repo" && npm run build:lsp)
node "$repo/esbuild.mjs" --production
node=$(command -v node)
bin_dir="$HOME/.koda-studio/bin"
mkdir -p "$bin_dir"
target="$bin_dir/koda-lsp"

if command -v c++ >/dev/null 2>&1 && [ -f "$repo/native/koda-lsp.cpp" ]; then
  tmp="$target.tmp.$$"
  c++ -O3 -std=c++20 -Wall -Wextra -pthread \
    -DKODA_REPO_ROOT="\"$repo\"" \
    -DKODA_NODE="\"$node\"" \
    "$repo/native/koda-lsp.cpp" -o "$tmp"
  mv -f "$tmp" "$target"
  chmod +x "$target"
  mkdir -p "$repo/server"
  cp -f "$target" "$repo/server/koda-lsp"
  echo "Installed native $target (repo: $repo)"
else
  cat > "$target" <<WRAPPER
#!/bin/sh
exec "$node" "$repo/dist/zed-launcher.cjs" "\$@"
WRAPPER
  chmod +x "$target"
  echo "Installed Node wrapper $target -> $repo/dist/zed-launcher.cjs"
fi
