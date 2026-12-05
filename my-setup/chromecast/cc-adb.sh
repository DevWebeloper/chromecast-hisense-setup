#!/usr/bin/env bash
# Connect adb to the Chromecast by name, not by a typed IP:port.
# Wireless debugging picks a new port every time it is turned on, so the
# port is read from mDNS (_adb-tls-connect._tcp). `adb mdns services` is not
# used: on this PC it reports a Docker bridge address instead of the LAN one.
# Prints the serial to use with `adb -s`.
#   ./cc-adb.sh                 connect, print serial
#   ./cc-adb.sh shell ...       connect, then run an adb command on it
set -euo pipefail
NAME_IP=${CC_HOST:?set CC_HOST to the Chromecast IP, e.g. CC_HOST=192.168.1.50}   # give it a fixed IP on the router

port=$(timeout 8 avahi-browse -rtp _adb-tls-connect._tcp 2>/dev/null \
  | awk -F';' -v ip="$NAME_IP" '$1=="=" && $3=="IPv4" && $8==ip && !p {p=$9} END {print p}')
[ -n "$port" ] || { echo "Chromecast debugging not found. Turn on Wireless debugging on it." >&2; exit 1; }

serial="$NAME_IP:$port"
out=$(adb connect "$serial" 2>&1 || true)
[[ $out == *"connected to"* ]] || {
  echo "Connect refused. Pair first: Wireless debugging > Pair device with pairing code, then" >&2
  echo "  adb pair $NAME_IP:<pairing port> <code>   (pairing port: avahi-browse -rtp _adb-tls-pairing._tcp)" >&2
  exit 1; }

if [ $# -gt 0 ]; then adb -s "$serial" "$@"; else echo "$serial"; fi
