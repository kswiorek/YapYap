#!/usr/bin/env bash
# Signs the RPMs given, in place, before they are uploaded to a release. Needs rpmsign and gpg.
set -euo pipefail
. "$(dirname "$0")/signing-key.sh"
if [ -z "$SIGNING_KEY_ID" ]; then
  echo "::warning::PACKAGE_SIGNING_KEY is not set: the RPMs stay unsigned and no package repository will list them"
  exit 0
fi
# Ubuntu's rpm looks for gpg2.
rpmsign --define "__gpg $(command -v gpg)" --define "_gpg_name $SIGNING_KEY_ID" --addsign "$@"
rm -rf "$GNUPGHOME"
