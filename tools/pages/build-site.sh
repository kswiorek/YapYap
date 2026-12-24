#!/usr/bin/env bash
# Builds the GitHub Pages site into the directory given: the network policy of this checkout, and from the newest
# complete release its feed and the package repositories (docs/modules/updates.md §2.1, §4). A deployment replaces the whole
# site, so this always builds all of it, from the repository and the releases alone.
# Needs gh (GH_TOKEN, GITHUB_REPOSITORY), jq, and for the repositories PACKAGE_SIGNING_KEY, gpg, rpm, createrepo_c and
# apt-ftparchive; split-rpm.sh names what splitting the RPM needs.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
site="$1"
mkdir -p "$site"
site="$(cd "$site" && pwd)"
work="$(mktemp -d)"
owner="${GITHUB_REPOSITORY%%/*}"
site_url="https://${owner,,}.github.io/${GITHUB_REPOSITORY##*/}"

cp "$here/../../network.toml" "$site/network.toml"

gh api "repos/$GITHUB_REPOSITORY/releases?per_page=30" > "$work/releases.json"
jq -f "$here/release-feed.jq" "$work/releases.json" > "$work/release.json"
if [ "$(jq -r 'type' "$work/release.json")" = "null" ]; then
  echo "::warning::No release has all its files yet: the site has no release feed and no package repositories"
  exit 0
fi
tag="$(jq -r '.tag' "$work/release.json")"
echo "Publishing $tag"
jq '.feed' "$work/release.json" > "$site/release.json"

. "$here/signing-key.sh"
if [ -z "$SIGNING_KEY_ID" ]; then
  echo "::warning::PACKAGE_SIGNING_KEY is not set: the site has no package repositories"
  exit 0
fi
packages="$work/packages"
mkdir "$packages"
mapfile -t patterns < <(jq -r '.packages[] | "--pattern", .' "$work/release.json")
gh release download "$tag" --repo "$GITHUB_REPOSITORY" --dir "$packages" "${patterns[@]}"

# dnf refuses a package this key did not sign, so a release built before the key was set gets no repositories; the
# policy and the feed are published all the same.
gpg --batch --armor --export "$SIGNING_KEY_ID" > "$work/yapyap.asc"
mkdir "$work/rpmdb"
rpmkeys --dbpath "$work/rpmdb" --import "$work/yapyap.asc"
if ! rpmkeys --dbpath "$work/rpmdb" --define '_pkgverify_level signature' --checksig "$packages"/*.rpm; then
  echo "::warning::The RPMs of $tag are not signed with PACKAGE_SIGNING_KEY: the site has no package repositories"
  exit 0
fi
mv "$work/yapyap.asc" "$site/yapyap.asc"

# dnf: the desktop app is split into packages that are on the site, so that an update downloads only what changed. The
# relay's packages stay the release's own files, with only their metadata on the site.
mkdir "$work/relay" "$work/desktop" "$work/merged" "$site/rpm"
"$here/split-rpm.sh" "$packages"/yapyap-[0-9]*.rpm "$site_url/rpm" "$site/rpm"
mv "$packages"/yapyap-relay-*.rpm "$work/relay/"
createrepo_c --quiet --baseurl "https://github.com/$GITHUB_REPOSITORY/releases/download/$tag/" "$work/relay"
createrepo_c --quiet --baseurl "$site_url/rpm/" --outputdir "$work/desktop" "$site/rpm"
mergerepo_c --all --repo "$work/relay" --repo "$work/desktop" --outputdir "$work/merged"
mv "$work/merged/repodata" "$site/rpm/repodata"
gpg --batch --armor --local-user "$SIGNING_KEY_ID" --detach-sign "$site/rpm/repodata/repomd.xml"
cat > "$site/yapyap.repo" <<REPO
[yapyap]
name=YapYap
baseurl=$site_url/rpm/
enabled=1
gpgcheck=1
repo_gpgcheck=1
gpgkey=$site_url/yapyap.asc
metadata_expire=6h
REPO

# apt cannot name a package on another host, so the .deb files are on the site too.
mkdir -p "$site/deb/pool"
mv "$packages"/*.deb "$site/deb/pool/"
cd "$site/deb"
for arch in amd64 arm64; do
  mkdir -p "dists/stable/main/binary-$arch"
  apt-ftparchive --arch "$arch" packages pool > "dists/stable/main/binary-$arch/Packages"
  gzip -k9 "dists/stable/main/binary-$arch/Packages"
done
apt-ftparchive -o APT::FTPArchive::Release::Origin=YapYap -o APT::FTPArchive::Release::Label=YapYap \
  -o APT::FTPArchive::Release::Suite=stable -o APT::FTPArchive::Release::Codename=stable \
  -o APT::FTPArchive::Release::Architectures="amd64 arm64" -o APT::FTPArchive::Release::Components=main \
  release dists/stable > "$work/Release"
mv "$work/Release" dists/stable/Release
gpg --batch --local-user "$SIGNING_KEY_ID" --clearsign --output dists/stable/InRelease dists/stable/Release
cat > "$site/yapyap.sources" <<SOURCES
Types: deb
URIs: $site_url/deb
Suites: stable
Components: main
Signed-By: /etc/apt/keyrings/yapyap.asc
SOURCES
