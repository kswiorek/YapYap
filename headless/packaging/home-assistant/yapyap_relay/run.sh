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
  (if .relay_storage_mb | set then "[Router]", "relayStoragePledgeBytes = \(.relay_storage_mb * 1048576)" else empty end),
  (if .network_policy_url | set then "[Network]", "networkPolicyUrl = \(.network_policy_url | @json)" else empty end),
  (if .turn_address | set then
    (.turn_address | if test(":") then . else . + ":3478" end) as $server |
    "[Services]",
    "iceServerUrls = \("stun:\($server) turn:\($server) turn:\($server)?transport=tcp" | @json)",
    "iceServerUsername = \(.turn_username // "" | @json)",
    "iceServerCredential = \(.turn_password // "" | @json)"
  else empty end)
' /data/options.json > /data/relay/userSettings.toml.new
mv /data/relay/userSettings.toml.new /data/relay/userSettings.toml

if jq -e '(.turn_address // "") != "" and ((.turn_username // "") == "" or (.turn_password // "") == "")' \
  /data/options.json > /dev/null; then
  echo "The TURN server is not offered: it needs turn_username and turn_password too."
fi

exec yapyap-relay run --data-dir /data/relay --key-file /data/keys/keyring
