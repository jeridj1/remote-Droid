#!/system/bin/sh
# Remote Droid — session start.
#
# Runs as root exactly once per authenticated wake SMS, then exits. Deliberately has no
# loop, no watchdog, no supervisor and no restart path: if a step fails it is logged and the
# script exits so the owner can decide what to do next.
#
# Provisioning (one time, owner):
#   /data/adb/remotedroid/bin/tailscaled      tailscale daemon binary
#   /data/adb/remotedroid/bin/tailscale       tailscale CLI binary
#   /data/adb/remotedroid/tailscale.authkey   auth key (0600) so the tailnet join is silent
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
TS=$(date -u +%Y-%m-%dT%H:%M:%SZ)

log() { echo "$TS wake[$COUNTER] $*" >> "$LOG"; }

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null

if [ -f "$DIR/tailscaled.pid" ] && kill -0 "$(cat "$DIR/tailscaled.pid")" 2>/dev/null; then
  log "session already running; duplicate wake ignored"
  exit 0
fi

echo "waking" > "$STATE"
log "start"

if [ ! -x "$DIR/bin/tailscaled" ]; then
  log "missing $DIR/bin/tailscaled; aborting without restart"
  echo "failed" > "$STATE"
  exit 1
fi

"$DIR/bin/tailscaled" \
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
  log "tailscaled socket never appeared; aborting"
  echo "failed" > "$STATE"
  exit 1
fi

if [ -r "$DIR/tailscale.authkey" ]; then
  AUTHKEY=$(cat "$DIR/tailscale.authkey")
  "$DIR/bin/tailscale" --socket="$SOCK" up \
    --authkey="$AUTHKEY" --hostname=ellis --accept-dns=false \
    >> "$LOG" 2>&1
else
  # No auth key: the tailnet join needs an interactive login, which this design does not do.
  "$DIR/bin/tailscale" --socket="$SOCK" up >> "$LOG" 2>&1
fi

IP=""
i=0
while [ $i -lt 25 ]; do
  IP=$("$DIR/bin/tailscale" --socket="$SOCK" ip -4 2>/dev/null | head -n 1)
  [ -n "$IP" ] && break
  sleep 1
  i=$((i + 1))
done

if [ -z "$IP" ]; then
  log "no tailnet address; aborting"
  echo "failed" > "$STATE"
  exit 1
fi
log "tailnet address $IP"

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
