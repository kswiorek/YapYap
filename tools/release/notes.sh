#!/usr/bin/env bash
# Prints a tag's release text: the tag's own message if it has one (git tag -a), the newest changes since the release
# before it, what each file is for (downloads.md), and a link to all the changes.
# A beta and the nightly follow the tag before them, a stable release the last stable one. The three release workflows write the same
# release, so each gives it this same text. Needs the whole history and its tags.
set -euo pipefail
tag="$1"
here="$(dirname "$0")"
max=10
# git describe matches globs: a stable release skips the tags with a suffix.
only_stable=()
[[ "$tag" == *-* || "$tag" == nightly ]] || only_stable=(--exclude '*-*')
previous="$(git describe --tags --abbrev=0 --match 'v[0-9]*' "${only_stable[@]}" "$tag^" 2>/dev/null || true)"

if [ "$(git cat-file -t "refs/tags/$tag")" = "tag" ]; then
  git for-each-ref --format='%(contents:subject)%0a%0a%(contents:body)' "refs/tags/$tag"
  echo
fi

# What no user of a release would notice is left out (.maister/docs/standards/global/commits.md lists the prefixes).
mapfile -t changes < <(git log --no-merges --format='%s' "${previous:+$previous..}$tag" \
  | grep -vE '^(docs|tests?|testnet|ci|pages)(\([^)]*\))?:' || true)
if [ "${#changes[@]}" -gt 0 ]; then
  printf -- '- %s\n' "${changes[@]:0:max}"
  [ "${#changes[@]}" -le "$max" ] || echo "- and $((${#changes[@]} - max)) more"
  echo
fi
cat "$here/downloads.md"
if [ -n "$previous" ]; then
  echo "**Full changelog:** https://github.com/$GITHUB_REPOSITORY/compare/$previous...$tag"
fi
