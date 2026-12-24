# Sourced by the scripts that sign packages and repositories (docs/modules/updates.md §4.2). Imports PACKAGE_SIGNING_KEY (an
# ASCII-armored private key without a passphrase, the repository's secret) into a keyring of this run and sets
# SIGNING_KEY_ID to its fingerprint; leaves SIGNING_KEY_ID empty when the secret is not set.
SIGNING_KEY_ID=""
if [ -n "${PACKAGE_SIGNING_KEY:-}" ]; then
  GNUPGHOME="$(mktemp -d)"
  export GNUPGHOME
  gpg --batch --quiet --import <<< "$PACKAGE_SIGNING_KEY"
  SIGNING_KEY_ID="$(gpg --batch --list-secret-keys --with-colons | awk -F: '$1 == "fpr" { print $10; exit }')"
fi
