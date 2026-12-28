#!/usr/bin/env bash
# Names the version a release workflow builds, as APP_VERSION in the job's environment: 1.2.3 from the tag v1.2.3,
# 1.2.3-beta4 from v1.2.3-beta4 (v1.2.3-beta is beta 1). Any other tag fails rather than releasing another version; a
# run without a tag takes gradle.properties' appVersion. BUILD_VERSION, which the nightly build sets, goes before both.
set -euo pipefail
if [ -n "${BUILD_VERSION:-}" ]; then
  version="$BUILD_VERSION"
elif [ "$GITHUB_REF_TYPE" = "tag" ]; then
  if ! [[ "$GITHUB_REF_NAME" =~ ^v([0-9]+\.[0-9]+\.[0-9]+)(-beta([0-9]*))?$ ]]; then
    echo "::error::Cannot read a version from tag '$GITHUB_REF_NAME'. Use a tag like v1.2.3 or v1.2.3-beta4."
    exit 1
  fi
  version="${BASH_REMATCH[1]}"
  if [ -n "${BASH_REMATCH[2]}" ]; then
    version="$version-beta${BASH_REMATCH[3]:-1}"
  fi
else
  version="$(sed -n 's/^appVersion=//p' "$(dirname "$0")/../../gradle.properties" | tr -d '\r')"
fi
echo "Building $version"
echo "APP_VERSION=$version" >> "$GITHUB_ENV"
