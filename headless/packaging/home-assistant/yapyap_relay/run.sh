#!/bin/sh
# Starts the relay with the add-on's options as its settings. The options are the whole of userSettings.toml and
# services.toml: both are written again at every start, so an option taken out goes back to its default and a service
# taken out is no longer offered. A JSON string is a TOML string too.
set -eu
umask 077
mkdir -p /data/relay

jq -r '
  def set: . != null and . != "";
  (if .relay_storage_mb | set then "[Router]", "relayStoragePledgeBytes = \(.relay_storage_mb * 1048576)" else empty end),
  (if .network_policy_url | set then "[Network]", "networkPolicyUrl = \(.network_policy_url | @json)" else empty end)
' /data/options.json > /data/relay/userSettings.toml.new
mv /data/relay/userSettings.toml.new /data/relay/userSettings.toml

# A service is written only once all it needs is there: the relay reads the file whole or not at all.
jq -r '
  def set: . != null and . != "";
  # Pasted values often bring a space along.
  (.turn_address, .turn_username) |= (if . == null then null else gsub("^ +| +$"; "") end) |
  # The four public identifiers out of google-services.json: those of the YapYap app, or of the first one in it.
  (.firebase_google_services // "" | try fromjson catch null | objects // {}) as $services |
  ([$services | .client[]?] | (map(select(.client_info?.android_client_info?.package_name? == "org.yapyap")) + .)[0])
    as $client |
  {
    projectId: $services.project_info?.project_id?,
    applicationId: $client.client_info?.mobilesdk_app_id?,
    apiKey: $client.api_key?[0]?.current_key?,
    senderId: $services.project_info?.project_number?,
    serviceAccount: .firebase_service_account
  } as $gateway |
  (if (.turn_address | set) and (.turn_username | set) and (.turn_password | set) then
    (.turn_address | if test(":") then . else . + ":3478" end) as $server |
    "[iceServer]",
    "urls = \(["stun:\($server)", "turn:\($server)", "turn:\($server)?transport=tcp"] | @json)",
    "username = \(.turn_username | @json)",
    "credential = \(.turn_password | @json)"
  else empty end),
  (if [$gateway[] | set] | all then
    "[pushGateway]",
    ($gateway | to_entries[] | "\(.key) = \(.value | tostring | @json)")
  else empty end)
' /data/options.json > /data/relay/services.toml.new
mv /data/relay/services.toml.new /data/relay/services.toml

# Says $3 when one of the options that $2 names is set and services.toml has no table $1.
incomplete() {
  if ! grep -qxF "[$1]" /data/relay/services.toml &&
    jq -e --arg names "$2" '[.[$names | split(" ")[]] | . != null and . != ""] | any' /data/options.json > /dev/null; then
    echo "$3"
  fi
}
incomplete iceServer "turn_address" \
  "The TURN server is not offered: it needs turn_username and turn_password too."
incomplete pushGateway "firebase_google_services firebase_service_account" \
  "Firebase is not set up: it needs the whole google-services.json and the whole service account key file."

exec yapyap-relay run --data-dir /data/relay --key-file /data/keys/keyring
