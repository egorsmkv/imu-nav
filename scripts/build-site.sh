#!/usr/bin/env bash
# Assemble the GitHub Pages site into build/site (or the directory given as $1).
# Screenshots are taken from docs/images so the README and the site share one copy.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
out="${1:-$root/build/site}"
rm -rf "$out"
mkdir -p "$out/images"
cp -R "$root/site/." "$out/"
cp "$root"/docs/images/*.webp "$out/images/"
touch "$out/.nojekyll"
echo "Site written to $out"
