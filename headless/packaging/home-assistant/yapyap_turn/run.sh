#!/bin/sh
# Writes coturn's configuration from the add-on's options and runs it. Media is encrypted end to end by WebRTC, so the
# server speaks no TLS.
set -eu
umask 077
option() { jq -r ".$1 // \"\"" /data/options.json; }
# Pasted values often bring a space along.
public_ip="$(option public_ip | tr -d ' ')"
username="$(option username | tr -d ' ')"
password="$(option password)"

if [ "${#password}" -lt 12 ]; then
  echo "The password must have at least 12 characters: the server is open to the internet."
  exit 1
fi

# The key TURN derives from a password (RFC 8489 §9.2.2), which coturn takes in its place: any character may be in it.
key="$(printf '%s' "$username:yapyap:$password" | md5sum | cut -d ' ' -f 1)"

# The address of the interface that leads out, which the router forwards the ports to.
local_ip="$(ip -4 route get 1.1.1.1 | sed -n 's/.* src \([0-9.]*\).*/\1/p')"
if [ -z "$local_ip" ]; then
  echo "This device has no IPv4 connection to the internet."
  exit 1
fi

cat > /tmp/turnserver.conf << EOF
# IPv4 only: home devices often have public IPv6 addresses, which the ranges below would not cover.
listening-ip=$local_ip
relay-ip=$local_ip
external-ip=$public_ip/$local_ip
listening-port=3478
min-port=49152
max-port=49300
realm=yapyap
lt-cred-mech
user=$username:0x$key
fingerprint
stale-nonce
no-tls
no-tcp-relay
no-multicast-peers
log-file=stdout
simple-log
# Open to the internet: root only until the ports are open.
proc-user=nobody
proc-group=nobody
# A call relayed for both sides goes from this server to itself.
allowed-peer-ip=$local_ip
# Nothing else in the home network can be reached through the server.
denied-peer-ip=0.0.0.0-0.255.255.255
denied-peer-ip=10.0.0.0-10.255.255.255
denied-peer-ip=100.64.0.0-100.127.255.255
denied-peer-ip=127.0.0.0-127.255.255.255
denied-peer-ip=169.254.0.0-169.254.255.255
denied-peer-ip=172.16.0.0-172.31.255.255
denied-peer-ip=192.168.0.0-192.168.255.255
EOF
echo "TURN server for $public_ip, at $local_ip in this network."
exec turnserver -c /tmp/turnserver.conf
