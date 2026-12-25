#!/usr/bin/env bash
# Builds this machine's desktop installer the way the release workflow does, to try a change without waiting for it: the
# .rpm on Linux, the .dmg on a Mac. It installs over a released YapYap and keeps its data, and the next release installs
# over it.
#   build-local.sh [--install]
#   build-local.sh --version     only prints the version
# The version is the tag's on a tagged commit without changes, else the beta after the newest tag. APP_VERSION sets another.
set -euo pipefail
cd "$(dirname "$0")/../.."

fail() { echo "$*" >&2; exit 1; }

# The newest of the release tags read from stdin, a release after its betas.
newest_tag() { { grep -E '^v[0-9]+\.[0-9]+\.[0-9]+(-beta[0-9]*)?$' || true; } | head -n 1; }
tags() { git -c versionsort.suffix=-beta tag --sort=-v:refname "$@"; }

resolve_version() {
  if [ -n "${APP_VERSION:-}" ]; then echo "$APP_VERSION"; return; fi
  git fetch --quiet --tags || echo "Not every tag could be fetched; counting on from the ones here." >&2
  local tag here
  here="$(tags --points-at HEAD | newest_tag)"
  tag="$(tags | newest_tag)"
  [ -n "$tag" ] || fail "No release tag to count on from; set APP_VERSION."
  if [ "$here" = "$tag" ] && [ -z "$(git status --porcelain)" ]; then
    tag="${tag#v}"
    [[ "$tag" == *-beta ]] && tag="${tag}1"
    echo "$tag"
    return
  fi
  [[ "$tag" =~ ^v([0-9]+)\.([0-9]+)\.([0-9]+)(-beta([0-9]*))?$ ]]
  local numbers="${BASH_REMATCH[1]}.${BASH_REMATCH[2]}"
  if [ -n "${BASH_REMATCH[4]}" ]; then
    echo "$numbers.${BASH_REMATCH[3]}-beta$((${BASH_REMATCH[5]:-1} + 1))"
  else
    echo "$numbers.$((BASH_REMATCH[3] + 1))-beta1"
  fi
}

build_desktop() {
  local binaries=composeApp/build/compose/binaries/main-release package
  case "$(uname -s)" in
    Linux)
      ./gradlew :composeApp:packageReleaseLinuxRpm -PappVersion="$version" --console=plain
      package="$(ls "$binaries"/rpm/yapyap-*.rpm)"
      echo "Built $package"
      # rpm and not dnf, which does nothing when this version is installed already, as after a second local build.
      # Only the workflow has the key that signs packages, and Fedora's rpm refuses one without a signature.
      if $install; then sudo rpm -U --nosignature --replacepkgs --oldpackage "$package"; fi
      ;;
    Darwin)
      ./gradlew :composeApp:packageReleaseDmg -PappVersion="$version" --console=plain
      codesign --verify --strict "$binaries/app/YapYap.app"
      package="$(ls -t "$binaries"/dmg/YapYap-*.dmg | head -n 1)"
      echo "Built $package"
      if $install; then open "$package"; fi
      ;;
    *) fail "Builds the desktop app on Linux and macOS only." ;;
  esac
}

install=false
case "${1:-}" in
  "") ;;
  --install) install=true ;;
  --version) resolve_version; exit ;;
  *) fail "Usage: $0 [--install], or --version" ;;
esac
version="$(resolve_version)"
echo "Building YapYap $version"
build_desktop
