#!/bin/sh
# dpkg calls it with "remove" or "upgrade", rpm with the number of versions left. The data and the keys stay.
set -e
case "$1" in remove | 0) ;; *) exit 0 ;; esac
[ -d /run/systemd/system ] || exit 0
systemctl disable --now yapyap-relay-update.timer yapyap-relay.service
