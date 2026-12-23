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

# The relay reads services.toml whole or not at all, so a service with something wrong in its options is left out, for the
# other one to work. $1 says what to print: the services' tables, or what is wrong.
services() {
  jq -r --arg print "$1" '
    def set: . != null and . != "";
    def text: type == "string" and test("[^ \t\r\n]");
    def json: . // "" | try fromjson catch null | objects // {};
    # Pasted values often bring a space along.
    (.turn_address, .turn_username) |= (if . == null then null else gsub("^ +| +$"; "") end) |

    (if .turn_address | set | not then null
    elif .turn_address | test("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?(:[0-9]{1,5})?$") | not then
      "turn_address is not a name or an IP address, with \":port\" after it if need be"
    elif .turn_address | test(":") and (split(":")[1] | tonumber | . < 1 or . > 65535) then
      "the port in turn_address is not one from 1 to 65535"
    elif [.turn_username, .turn_password | set] | all | not then
      "it needs turn_username and turn_password too"
    elif [.turn_username, .turn_password | utf8bytelength <= 256] | all | not then
      "turn_username or turn_password is longer than 256 bytes"
    else "" end) as $turn_problem |

    # The four public identifiers out of google-services.json: those of the YapYap app, or of the first one in it.
    (.firebase_google_services | json) as $app |
    ([$app | .client[]?] | (map(select(.client_info?.android_client_info?.package_name? == "org.yapyap")) + .)[0])
      as $client |
    {
      projectId: ($app.project_info?.project_id? // null),
      applicationId: ($client.client_info?.mobilesdk_app_id? // null),
      apiKey: ($client.api_key?[0]?.current_key? // null),
      senderId: ($app.project_info?.project_number? // null | if . == null then . else tostring end)
    } as $identifiers |
    (.firebase_service_account | json) as $key |
    (if [.firebase_google_services, .firebase_service_account | set] | any | not then null
    elif [$identifiers[] | text and utf8bytelength <= 256] | all | not then
      "firebase_google_services is not the whole google-services.json of a project with an Android app"
    elif $key.type != "service_account"
        or ([$key.project_id, $key.client_email, $key.token_uri, $key.private_key | text] | all | not)
        or ($key.token_uri | startswith("https://") | not)
        or ($key.private_key | test("^\\s*-----BEGIN PRIVATE KEY-----[^-]+-----END PRIVATE KEY-----\\s*$") | not) then
      "firebase_service_account is not the whole private key file (JSON) of a service account"
    else "" end) as $firebase_problem |

    if $print == "problems" then
      ($turn_problem | if set then "The TURN server is not offered: \(.)." else empty end),
      ($firebase_problem | if set then "Firebase is not set up: \(.)." else empty end)
    else
      (if $turn_problem == "" then
        (.turn_address | if test(":") then . else . + ":3478" end) as $server |
          "[iceServer]",
          "urls = \(["stun:\($server)", "turn:\($server)", "turn:\($server)?transport=tcp"] | @json)",
          "username = \(.turn_username | @json)",
          "credential = \(.turn_password | @json)"
      else empty end),
      (if $firebase_problem == "" then
        "[pushGateway]",
        ($identifiers | to_entries[] | "\(.key) = \(.value | @json)"),
        "serviceAccount = \(.firebase_service_account | @json)"
      else empty end)
    end
  ' /data/options.json
}
services tables > /data/relay/services.toml.new
mv /data/relay/services.toml.new /data/relay/services.toml
services problems

exec yapyap-relay run --data-dir /data/relay --key-file /data/keys/keyring
