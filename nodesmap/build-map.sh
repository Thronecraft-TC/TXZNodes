#!/usr/bin/env bash
# Build the standard NodesMap jar from this folder's source.
# The upstream base.jar and libraries live in the split source kit under release-inputs/parts.
set -euo pipefail
cd "$(dirname "$0")"
here="$PWD"
kit=$(mktemp -d)
trap 'rm -rf "$kit"' EXIT
cat release-inputs/parts/standard-source.part* > "$kit/source.zip"
unzip -q "$kit/source.zip" 'milzzynodesmap/base.jar' 'milzzynodesmap/deps/*' -d "$kit"
work="$kit/build"
mkdir -p "$work"
cp -r milzzynodesmap/src milzzynodesmap/web milzzynodesmap/tools milzzynodesmap/rebuild.sh "$work/"
cp "$kit/milzzynodesmap/base.jar" "$work/"
cp -r "$kit/milzzynodesmap/deps" "$work/"
(cd "$work" && bash rebuild.sh)
mkdir -p "$here/build"
cp "$work/dist/milzzynodesmap.jar" "$here/build/milzzynodesmap.jar"
echo "Built $here/build/milzzynodesmap.jar"
