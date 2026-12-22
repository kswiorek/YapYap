#!/bin/sh
# dpkg calls it with "configure" and the version it replaces (empty on a first install); rpm with 1 on a first install
# and 2 on an upgrade.
set -e
if [ "$1" = configure ]; then previous="$2"; elif [ "$1" -gt 1 ]; then previous=yes; else previous=""; fi
systemd-sysusers yapyap-relay.conf
# No systemd running: a package installed into an image.
[ -d /run/systemd/system ] || exit 0
systemctl daemon-reload
if [ -n "$previous" ]; then
  systemctl try-restart yapyap-relay.service
else
  systemctl enable --now yapyap-relay.service yapyap-relay-update.timer
fi
