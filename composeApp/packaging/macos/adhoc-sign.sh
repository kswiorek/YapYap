#!/usr/bin/env bash
# Ad-hoc signs the Intel macOS release app image when Compose's NoCertificateSigner leaves it unsigned.
# Mirrors Compose's Apple Silicon signing path: every runtime executable and dylib/jnilib with the runtime
# entitlements, then the runtime bundle, then the app bundle with its own entitlements, all with hardened runtime.
set -euo pipefail

app="$1"
entitlements="$2"
runtime_entitlements="$3"
runtime="$app/Contents/runtime"

# `find -type f` skips symlinks. Java's isExecutable() || name.endsWith(".dylib") || name.endsWith(".jnilib").
while IFS= read -r -d '' file; do
    case "$file" in
        *.dylib|*.jnilib) ;;
        *) [ -x "$file" ] || continue ;;
    esac
    codesign --force --sign - --options runtime --entitlements "$runtime_entitlements" "$file"
done < <(find "$runtime" -type f -print0)

codesign --force --sign - --options runtime --entitlements "$runtime_entitlements" "$runtime"
codesign --force --sign - --options runtime --entitlements "$entitlements" "$app"
