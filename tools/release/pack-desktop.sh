#!/usr/bin/env bash
# Makes release files of the desktop builds' artifacts, downloaded into the directory given: zips each portable, the
# installers stay as they are.
set -euo pipefail
cd "$1"
ls -R .
if [ -z "$(find . -type f)" ]; then
  echo "::error::No build produced any files"
  exit 1
fi
# GitHub changes a ~ in a file's name, which the RPM of a beta has. A nightly's has a + too, which links would encode.
find . -type f -name '*.rpm' | while read -r file; do
  named="${file//[\~+]/-}"
  [ "$named" = "$file" ] || mv "$file" "$named"
done
for d in YapYap-portable-*; do
  [ -d "$d" ] && zip -qr "$d.zip" "$d"
done
ls -lh -- *.zip */*.rpm */*.msi */*.exe */*.dmg 2>/dev/null || true
