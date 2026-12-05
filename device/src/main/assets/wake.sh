#!/system/bin/sh
# Remote Droid — session start.
#
# Runs as root exactly once per authenticated wake SMS, then exits. Deliberately has no
# loop, no watchdog, no supervisor and no restart path: if a step fails it is logged and the
# script exits so the owner can decide what to do next.
#
# Provisioning is done from the Remote Droid app on the phone, not by adb push:
#   bin/tailscaled, bin/tailscale   "Install / repair Tailscale" installs Tailscale's
#                                   official static release for this phone's CPU (arm64
#                                   or 32-bit arm) from the copy bundled inside the app
#                                   (0700)
#   tailscale.authkey               optional; a reusable auth key makes the join silent on a
#                                   fresh state. After the app's one-time "Sign in to
#                                   Tailscale" this file is not needed.
#   hostname                        this phone's node name (default: ellis)
#
# Nothing here wakes the display, starts an activity, or shows a notification.

set -u

DIR=/data/adb/remotedroid
LOG=$DIR/session.log
STATE=$DIR/session.state
SOCK=$DIR/tailscaled.sock
IFACE=tailscale0
PORT=5555
COUNTER="${1:-unknown}"
STAMP=$(date -u +%Y-%m-%dT%H:%M:%SZ)
TSD=$DIR/bin/tailscaled
TSC=$DIR/bin/tailscale
HOST=$(cat "$DIR/hostname" 2>/dev/null | tr -d '\r\n')
[ -n "$HOST" ] || HOST=ellis

log() { echo "$STAMP wake[$COUNTER] $*" >> "$LOG"; }

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null

# "Already running" has to mean a daemon that is actually signed in. A daemon left behind by
# an abandoned sign-in attempt stays alive but logged out; treating that as a session made
# every later wake exit as "duplicate wake ignored", so the phone looked dead while the
# owner's texts were being accepted. Only a daemon with a tailnet address counts.
if [ -f "$DIR/tailscaled.pid" ] && kill -0 "$(cat "$DIR/tailscaled.pid")" 2>/dev/null; then
  if [ -x "$TSC" ] && [ -n "$("$TSC" --socket="$SOCK" ip -4 2>/dev/null | head -n 1)" ]; then
    log "session already running; duplicate wake ignored"
    exit 0
  fi
  OLD=$(cat "$DIR/tailscaled.pid")
  log "stale tailscaled pid $OLD is alive but has no tailnet address; replacing it"
  kill "$OLD" 2>/dev/null
  n=0
  while kill -0 "$OLD" 2>/dev/null && [ $n -lt 10 ]; do
    sleep 1
    n=$((n + 1))
  done
  kill -9 "$OLD" 2>/dev/null
  # A `tailscale up` client still waiting on that daemon holds the abandoned login URL.
  for p in $(ps -A -o PID,ARGS 2>/dev/null | awk '/remotedroid\/bin\/tailscale/ && / up / {print $1}'); do
    kill "$p" 2>/dev/null
  done
  rm -f "$DIR/tailscaled.pid" "$SOCK"
fi

echo "waking" > "$STATE"
log "start"

if [ ! -x "$TSD" ] || [ ! -x "$TSC" ]; then
  log "missing tailscale binaries in $DIR/bin; open Remote Droid and tap 'Install / repair Tailscale'"
  echo "failed no-binaries" > "$STATE"
  exit 1
fi

if [ ! -e /dev/net/tun ]; then
  log "no /dev/net/tun; this kernel cannot provide a tailnet interface"
  echo "failed no-tun" > "$STATE"
  exit 1
fi

# A connected Tailscale app on this phone owns the same 100.64/10 routes. Both tunnels up at
# once fight over them, so say so in the log instead of leaving a mystery.
if ip -4 addr show 2>/dev/null | grep -q 'inet 100\.'; then
  log "WARNING a tailnet interface is already up (Tailscale app connected); stop it for this session"
fi

# No daemon is alive (checked above), so a socket or pid file left behind is stale; remove it
# so tailscaled binds a fresh one instead of failing with "failed no-socket".
rm -f "$DIR/tailscaled.pid" "$SOCK"

# Android's netd sends fwmark 0x80000, the mark tailscaled puts on its own sockets, into the
# `main` table, which has no default route; the daemon then fails every control request with
# "network is unreachable" and never gets a node key. Point that mark at whichever table
# currently carries the default route. Recomputed each wake because the phone moves between
# mobile data and Wi-Fi.
ROUTE_TABLE=$(ip route get 1.1.1.1 2>/dev/null | sed -n 's/.* table \([A-Za-z0-9_.]*\).*/\1/p' | head -n 1)
[ -n "$ROUTE_TABLE" ] || ROUTE_TABLE=main
ip rule del pref 5200 2>/dev/null
if ip rule add pref 5200 fwmark 0x80000/0xff0000 lookup "$ROUTE_TABLE" 2>/dev/null; then
  log "routing rule: fwmark 0x80000 -> table $ROUTE_TABLE"
else
  log "could not install fwmark routing rule for table $ROUTE_TABLE"
fi

# Only flags the daemon itself accepts belong here. Netfilter is a `tailscale up` setting, not a
# tailscaled one: passing it here makes tailscaled print usage and exit with
# "flag provided but not defined: -netfilter-mode", which reads as "failed no-socket" later.
"$TSD" \
  --state="$DIR/tailscaled.state" \
  --socket="$SOCK" \
  --tun="$IFACE" \
  >> "$DIR/tailscaled.log" 2>&1 &
echo $! > "$DIR/tailscaled.pid"
log "tailscaled started pid $(cat "$DIR/tailscaled.pid")"

# Wait (bounded) for the control socket to appear. No infinite retry.
i=0
while [ $i -lt 15 ]; do
  [ -S "$SOCK" ] && break
  sleep 1
  i=$((i + 1))
done
if [ ! -S "$SOCK" ]; then
  log "tailscaled socket never appeared; aborting (see tailscaled.log)"
  echo "failed no-socket" > "$STATE"
  exit 1
fi

# `tailscale up` blocks indefinitely when the node needs an interactive login, so it runs in
# the background and this script only waits for an address. A kill afterwards is safe: the
# daemon, not the client, holds the node.
# --netfilter-mode=off: tailscaled must not touch Android's firewall, which this script owns.
set -- --socket="$SOCK" up --hostname="$HOST" --accept-dns=false --netfilter-mode=off
if [ -r "$DIR/tailscale.authkey" ]; then
  set -- "$@" --authkey="$(cat "$DIR/tailscale.authkey")"
fi
"$TSC" "$@" >> "$LOG" 2>&1 &
UP=$!

IP=""
i=0
while [ $i -lt 30 ]; do
  IP=$("$TSC" --socket="$SOCK" ip -4 2>/dev/null | head -n 1)
  [ -n "$IP" ] && break
  sleep 1
  i=$((i + 1))
done
kill $UP 2>/dev/null

if [ -z "$IP" ]; then
  log "no tailnet address; if login is required, open Remote Droid and tap 'Sign in to Tailscale'"
  echo "failed no-address" > "$STATE"
  exit 1
fi
log "tailnet address $IP"
echo "$IP" > "$DIR/session.ip"

# ADB over TCP is reachable only through the tailnet interface. Every other interface is
# explicitly dropped, including Wi-Fi and mobile data.
iptables -C INPUT -i "$IFACE" -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null \
  || iptables -I INPUT -i "$IFACE" -p tcp --dport "$PORT" -j ACCEPT
for iface in wlan0 rmnet_data0 rmnet_data1 rmnet_data2; do
  iptables -C INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP 2>/dev/null \
    || iptables -I INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP
done

setprop service.adb.tcp.port "$PORT"
stop adbd 2>/dev/null
start adbd 2>/dev/null
log "adbd listening on $IFACE:$PORT"

echo "active" > "$STATE"
log "session active"
