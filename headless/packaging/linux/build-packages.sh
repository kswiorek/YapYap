#!/usr/bin/env bash
# Builds the relay's .deb and .rpm for this machine's processor into the directory given, from
# `./gradlew :headless:installDist`. Needs APP_VERSION, nfpm, zip and JAVA_HOME: a Temurin JDK 21, whose runtime runs on an
# old glibc (a distribution's own JDK needs that distribution's, and Debian 12 then cannot start the relay).
set -euo pipefail
out="$(mkdir -p "$1" && cd "$1" && pwd)"
packaging="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export APP_VERSION

case "$(uname -m)" in
  x86_64) native=x86_64 PACKAGE_ARCH=amd64 ;;
  aarch64) native=aarch64 PACKAGE_ARCH=arm64 ;;
  *) echo "No relay package for $(uname -m)" >&2; exit 1 ;;
esac
export PACKAGE_ARCH

cp "$packaging"/* "$work/"
stage="$work/relay"
cp -r "$packaging/../../build/install/yapyap-relay" "$stage"
rm "$stage"/bin/*.bat
# These jars carry their native library for every system; the others are some 60 MB a board never loads.
zip -q -d "$stage"/lib/resource-lib-tor-jvm-*.jar $(unzip -Z1 "$stage"/lib/resource-lib-tor-jvm-*.jar \
  | grep '/tor/native/.*[^/]$' | grep -v "/native/linux-libc/$native/")
zip -q -d "$stage"/lib/sqlite-jdbc-*.jar $(unzip -Z1 "$stage"/lib/sqlite-jdbc-*.jar \
  | grep '^org/sqlite/native/.*[^/]$' | grep -v "/native/Linux/$native/")

# The modules and options of the container image (Containerfile).
"$JAVA_HOME/bin/jlink" \
  --add-modules java.base,java.management,java.naming,java.net.http,java.sql,jdk.crypto.ec,jdk.unsupported \
  --strip-debug --no-man-pages --no-header-files --compress=zip-6 --generate-cds-archive \
  --output "$stage/jre"

cd "$work"
for packager in deb rpm; do
  nfpm package --packager "$packager" --target "$out/"
done
ls -l "$out"
