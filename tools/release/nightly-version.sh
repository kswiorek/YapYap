#!/usr/bin/env bash
# Prints the version of today's nightly build of this checkout: the newest release tag behind it and the date (UTC),
# 1.2.3-beta4-nightly20270131. It ranks after that tag and before the next one, so whatever comes next installs over it
# (docs/modules/updates.md §4.1). Needs the whole history and its tags.
set -euo pipefail
tag="$(git describe --tags --abbrev=0 --match 'v[0-9]*')"
version="${tag#v}"
[[ "$version" == *-beta ]] && version="${version}1"
echo "$version-nightly$(date -u +%Y%m%d)"
