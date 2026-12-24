# Reads GitHub's list of releases and writes the newest complete one as {version, tag, feed, packages}, or null.
# `feed` is the site's release.json (docs/modules/updates.md §4.1; the app's ReleaseFeed.kt reads it), `packages` the files the
# package repositories list. Complete means that every asset below is uploaded: the release workflows finish at
# different times, and none of a half-uploaded release may be offered. A tag with a suffix (v1.2.3-beta) is never
# offered.
# The Android notice links to the release page, so the feed names one APK: the play flavor's. Releases up to 0.4 had no
# flavors.
def androidApk($v; $files):
  "YapYap-\($v)-universal.apk" as $unflavored
  | if $files[$unflavored] != null then $unflavored else "YapYap-\($v)-play-universal.apk" end;
def feedAssets($v; $files): {
  "linux-x64": "yapyap-\($v)-1.x86_64.rpm",
  "windows-x64": "YapYap-\($v).msi",
  "macos-x64": "YapYap-\($v)-macOS-x64.dmg",
  "android": androidApk($v; $files)
};
def packages($v): [
  "yapyap-\($v)-1.x86_64.rpm",
  "yapyap-relay-\($v)-1.x86_64.rpm",
  "yapyap-relay-\($v)-1.aarch64.rpm",
  "yapyap-relay_\($v)-1_amd64.deb",
  "yapyap-relay_\($v)-1_arm64.deb"
];
[ .[]
  | select((.draft or .prerelease) | not)
  | select(.tag_name | test("^v[0-9]+\\.[0-9]+\\.[0-9]+$"))
  | . as $release
  | (.tag_name | ltrimstr("v")) as $v
  | (.assets | map(select(.state == "uploaded" and (.digest // "" | startswith("sha256:"))) | {key: .name, value: .})
      | from_entries) as $files
  | select([feedAssets($v; $files)[], packages($v)[]] | all($files[.] != null))
  | {
      version: $v,
      tag: .tag_name,
      feed: {
        schema: 1,
        version: $v,
        url: .html_url,
        assets: (feedAssets($v; $files) | map_values($files[.] | {url: .browser_download_url, sha256: (.digest | ltrimstr("sha256:"))}))
      },
      packages: packages($v)
    }
]
| max_by(.version | split(".") | map(tonumber))
