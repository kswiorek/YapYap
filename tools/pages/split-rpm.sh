#!/usr/bin/env bash
# Splits the release's desktop RPM into the packages the dnf repository offers, so that an update downloads only what
# changed (docs/modules/updates.md §4.2): yapyap, and the yapyap-libs and yapyap-runtime it needs, which keep their version
# for as long as their content stays the same.
# usage: split-rpm.sh <full rpm> <url of the live repository> <repository folder> [<base repository folder>]
# A package whose content the base repository has is left to that one, which every user of this repository has too.
# Writes the packages and packages.json into the folder. packages.json lists, newest first, the releases in the
# repository with their packages; the next run reads it from the live site. The release before this one stays, since
# dnf goes by metadata that can be hours old.
# Needs rpmbuild, rpm2archive, python3, jq, curl, and what sign-rpms.sh needs.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
full="$(realpath "$1")"
live="${2%/}"
repo="$(realpath "$3")"
base="${4:+$(realpath "$4")}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

version="$(rpm -qp --qf '%{VERSION}' "$full")"
arch="$(rpm -qp --qf '%{ARCH}' "$full")"
mkdir "$work/root" "$work/split" "$work/rpms"
# Not rpm2cpio: Ubuntu's refuses the format of jpackage's RPM.
rpm2archive -n - < "$full" | tar -x -p -C "$work/root"
python3 "$here/split-content.py" "$work/root" "$work/split"

# Only a missing file means that there is no split repository yet. Any other failure ends the run: starting over would
# make everyone download all of it again.
status="$(curl -sSL --retry 5 -o "$work/live.json" -w '%{http_code}' "$live/packages.json?at=$(date +%s)")"
case "$status" in
  200) ;;
  404) echo '[]' > "$work/live.json" ;;
  *) echo "::error::$live/packages.json answered $status"; exit 1 ;;
esac

take_live() { # <file> <sha256>
  [ -e "$repo/$1" ] || curl -fsSL --retry 5 -o "$repo/$1" "$live/$1"
  echo "$2  $repo/$1" | sha256sum --check --quiet
}

echo '[]' > "$work/packages.json"
# Puts a package into the repository, the live one if its content is the same, and sets $package_version.
add_package() { # <name> <summary> <spec lines naming what it requires> <what else its content depends on>
  local content known file same='first(.[].packages[] | select(.name == $name and .content == $content and .in_base != true)) // empty'
  content="$({ cat "$work/split/$1.content" "$here/split.spec"; echo "$2 $3 $4"; } | sha256sum | cut -d' ' -f1)"
  known="$(jq -c --arg name "$1" --arg content "$content" "$same" "$work/live.json")"
  if [ -z "$known" ] && [ -n "$base" ]; then
    known="$(jq -c --arg name "$1" --arg content "$content" "$same | .in_base = true" "$base/packages.json")"
  fi
  if [ "$(jq -r '.in_base' <<< "$known")" = true ]; then
    package_version="$(jq -r '.version' <<< "$known")"
    echo "$1: $package_version, the base repository's"
  elif [ -n "$known" ]; then
    take_live "$(jq -r '.file' <<< "$known")" "$(jq -r '.sha256' <<< "$known")"
    package_version="$(jq -r '.version' <<< "$known")"
    echo "$1: $package_version, unchanged"
  else
    package_version="$version"
    echo "$3" > "$work/requires"
    rpmbuild -bb --quiet --target "$arch" --define "_topdir $work/rpmbuild" --define "_rpmdir $work/rpms" \
      --define "_rpmfilename %%{NAME}-%%{VERSION}-%%{RELEASE}.%%{ARCH}.rpm" \
      --define "package $1" --define "package_version $version" --define "package_summary $2" \
      --define "requires_file $work/requires" --define "content_root $work/split/$1" \
      --define "content_files $work/split/$1.files" "$here/split.spec"
    file="$1-$version-1.$arch.rpm"
    "$here/sign-rpms.sh" "$work/rpms/$file"
    mv "$work/rpms/$file" "$repo/$file"
    known="$(jq -nc --arg name "$1" --arg version "$version" --arg file "$file" --arg content "$content" \
      --arg sha256 "$(sha256sum "$repo/$file" | cut -d' ' -f1)" '$ARGS.named')"
    echo "$1: $version, new"
  fi
  jq --argjson package "$known" '. + [$package]' "$work/packages.json" > "$work/next.json"
  mv "$work/next.json" "$work/packages.json"
}

add_package yapyap-runtime "YapYap's Java runtime and large libraries" "" ""
requires="Requires: yapyap-runtime = $package_version-1"
add_package yapyap-libs "YapYap's smaller libraries" "" ""
requires+=$'\n'"Requires: yapyap-libs = $package_version-1"
while read -r dependency; do
  requires+=$'\n'"Requires: $dependency"
done < <(rpm -qp --requires "$full" | grep -vE '^(rpmlib\(|/bin/sh$)' | sort -u)
add_package yapyap "YapYap" "$requires" "$version"

# The newest release in the live repository that is older than this one. A newer one was withdrawn.
echo null > "$work/previous.json"
while read -r release; do
  if [ "$(rpm --eval "%{lua: print(rpm.vercmp('$(jq -r '.version' <<< "$release")', '$version'))}")" = -1 ]; then
    echo "$release" > "$work/previous.json"
    while read -r file sha256; do
      take_live "$file" "$sha256"
    done < <(jq -r '.packages[] | select(.in_base != true) | "\(.file) \(.sha256)"' <<< "$release")
    break
  fi
done < <(jq -c '.[]' "$work/live.json")

jq -n --arg version "$version" --slurpfile packages "$work/packages.json" --slurpfile previous "$work/previous.json" \
  '[{version: $version, packages: $packages[0]}, ($previous[0] // empty)]' > "$repo/packages.json"
