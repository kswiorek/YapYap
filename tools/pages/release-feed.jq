# Reads GitHub's list of releases and writes the newest complete one as {version, tag, feed, packages}, or null. With
# `--argjson beta true` a beta counts too, so the answer is the newest beta or the release after it.
# `feed` is the site's release.json or release-beta.json (docs/modules/updates.md §4.1; the app's ReleaseFeed.kt reads
# it), `packages` the files the package repositories list. Complete means that every asset below is uploaded: the release workflows finish at
# different times, and none of a half-uploaded release may be offered. The nightly's tag is never offered.
# An Android app looks for the APK of its own flavor and processor, and installs it. `android` is for versions up to 0.4.4-beta1,
# which only link to the release page. Releases up to 0.4.0 had no flavors.
def androidApks($v; $files):
  "YapYap-\($v)-universal.apk" as $unflavored
  | if $files[$unflavored] != null then {"android": $unflavored} else
      {"android": "YapYap-\($v)-play-universal.apk"}
      + ([("play", "foss") as $flavor | ("arm64-v8a", "x86_64") as $abi | "\($flavor)-\($abi)"
          | {key: "android-\(.)", value: "YapYap-\($v)-\(.).apk"}] | from_entries)
    end;
def feedAssets($v; $files): {
  "linux-x64": "yapyap-\($v)-1.x86_64.rpm",
  "windows-x64": "YapYap-\($v).msi",
  "macos-x64": "YapYap-\($v)-macOS-x64.dmg"
} + androidApks($v; $files);
def packages($v): [
  "yapyap-\($v)-1.x86_64.rpm",
  "yapyap-relay-\($v)-1.x86_64.rpm",
  "yapyap-relay-\($v)-1.aarch64.rpm",
  "yapyap-relay_\($v)-1_amd64.deb",
  "yapyap-relay_\($v)-1_arm64.deb"
];
# [major, minor, patch, beta]; `v1.2.3-beta` is beta 1, and a release ranks after its betas.
def rank: capture("^(?<numbers>[0-9.]+)(?<beta>-beta(?<number>[0-9]*))?$")
  | (.numbers | split(".") | map(tonumber))
    + [if .beta == null then infinite elif .number == "" then 1 else (.number | tonumber) end];
[ .[]
  | select(.draft | not)
  | select(.tag_name | test("^v[0-9]+\\.[0-9]+\\.[0-9]+" + (if $beta then "(-beta[0-9]*)?$" else "$" end)))
  | select($beta or (.prerelease | not))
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
| max_by(.version | rank)
