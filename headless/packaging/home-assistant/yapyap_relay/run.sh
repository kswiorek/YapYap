#!/bin/sh
# Starts the relay with the add-on's options as its settings. The options are the whole of userSettings.toml: it is
# written again at every start, so an option taken out goes back to its default. A JSON string is a TOML string too.
set -eu
umask 077
mkdir -p /data/relay
jq -r '
  def set: . != null and . != "";
  # Pasted values often bring a space along.
  (.turn_address, .turn_username) |= (if . == null then null else gsub("^ +| +$"; "") end) |
  # The four public identifiers out of google-services.json: those of the YapYap app, or of the first one in it.
  (.firebase_google_services // "" | try fromjson catch null | objects // {}) as $services |
  ([$services | .client[]?] | (map(select(.client_info?.android_client_info?.package_name? == "org.yapyap")) + .)[0])
    as $client |
  (if .relay_storage_mb | set then "[Router]", "relayStoragePledgeBytes = \(.relay_storage_mb * 1048576)" else empty end),
  (if .network_policy_url | set then "[Network]", "networkPolicyUrl = \(.network_policy_url | @json)" else empty end),
  (if .turn_address | set then
    (.turn_address | if test(":") then . else . + ":3478" end) as $server |
    "[Services]",
    "iceServerUrls = \("stun:\($server) turn:\($server) turn:\($server)?transport=tcp" | @json)",
    "iceServerUsername = \(.turn_username // "" | @json)",
    "iceServerCredential = \(.turn_password // "" | @json)"
  else empty end),
  (if (.firebase_google_services | set) or (.firebase_service_account | set) then
    "[PushGateway]",
    "fcmProjectId = \($services.project_info?.project_id? // "" | tostring | @json)",
    "fcmSenderId = \($services.project_info?.project_number? // "" | tostring | @json)",
    "fcmApplicationId = \($client.client_info?.mobilesdk_app_id? // "" | tostring | @json)",
    "fcmApiKey = \($client.api_key?[0]?.current_key? // "" | tostring | @json)",
    "fcmServiceAccount = \(.firebase_service_account // "" | @json)"
  else empty end)
' /data/options.json > /data/relay/userSettings.toml.new
mv /data/relay/userSettings.toml.new /data/relay/userSettings.toml

if jq -e '(.turn_address // "") != "" and ((.turn_username // "") == "" or (.turn_password // "") == "")' \
  /data/options.json > /dev/null; then
  echo "The TURN server is not offered: it needs turn_username and turn_password too."
fi

if grep -q '^fcm[A-Za-z]* = ""$' /data/relay/userSettings.toml; then
  echo "Firebase is not set up: it needs the whole google-services.json and the whole service account key file."
fi

exec yapyap-relay run --data-dir /data/relay --key-file /data/keys/keyring
