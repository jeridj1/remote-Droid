#!/system/bin/sh
# Remote Droid — one-time Tailscale sign-in on ellis.
#
# Starts tailscaled as root, asks the control plane for a login URL, waits (bounded) for the
# owner to approve it in a browser, records the tailnet address, then brings the tunnel back
# down and stops the daemon. Afterwards wake.sh can call `tailscale up` without any auth key,
# because the node key in tailscaled.state remembers the login.
#
# Idempotent and bounded: if the wait expires it says so and leaves tailscaled running, and
# running it again completes the job once the login went through.
#
# Never runs during an active session, and never reboots or restarts anything else.

set -u

DIR=/data/adb/remotedroid
LOG=$DIR/session.log
SOCK=$DIR/tailscaled.sock
IFACE=tailscale0
STATE=$DIR/login.state
URLFILE=$DIR/login.url
IPFILE=$DIR/session.ip
TSD=$DIR/bin/tailscaled
TSC=$DIR/bin/tailscale
TIMEOUT="${1:-240}"
HOST=$(cat "$DIR/hostname" 2>/dev/null | tr -d '\r\n')
[ -n "$HOST" ] || HOST=ellis

log() { echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) signin $*" >> "$LOG"; }

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null
rm -f "$URLFILE"
: > "$DIR/login.log"

if [ ! -x "$TSD" ] || [ ! -x "$TSC" ]; then
  log "missing tailscale binaries in $DIR/bin"
  echo "failed no-binaries" > "$STATE"
  echo "Missing Tailscale binaries. Tap 'Install / repair Tailscale' first."
  exit 1
fi

# Only a running tailscaled is a real conflict: its socket and the one this script wants are
# the same file. An active session that is not using Tailscale (the USB cable link) is fine.
if [ -f "$DIR/tailscaled.pid" ] && kill -0 "$(cat "$DIR/tailscaled.pid")" 2>/dev/null; then
  log "refusing to sign in while a session's tailscaled is running"
  echo "failed session-active" > "$STATE"
  echo "A session is using Tailscale right now. Tap 'Close remote session', then sign in again."
  exit 1
fi

# No daemon is running (checked above), so anything left over is stale: remove the socket
# and pid so tailscaled binds a fresh one instead of failing on a dead one.
rm -f "$DIR/tailscaled.pid" "$SOCK"

# netd routes fwmark 0x80000 (tailscaled marks its own sockets with it) into the `main` table,
# which has no default route, so the daemon cannot reach the control plane and no login URL is
# ever produced. Send that mark to the table that currently carries the default route.
ROUTE_TABLE=$(ip route get 1.1.1.1 2>/dev/null | sed -n 's/.* table \([A-Za-z0-9_.]*\).*/\1/p' | head -n 1)
[ -n "$ROUTE_TABLE" ] || ROUTE_TABLE=main
ip rule del pref 5200 2>/dev/null
if ip rule add pref 5200 fwmark 0x80000/0xff0000 lookup "$ROUTE_TABLE" 2>/dev/null; then
  log "routing rule: fwmark 0x80000 -> table $ROUTE_TABLE"
else
  log "could not install fwmark routing rule for table $ROUTE_TABLE"
fi

# Netfilter is a `tailscale up` setting. tailscaled rejects it as an unknown flag, prints usage,
# and exits, which then surfaces as a missing control socket.
"$TSD" \
  --state="$DIR/tailscaled.state" \
  --socket="$SOCK" \
  --tun="$IFACE" \
  >> "$DIR/tailscaled.log" 2>&1 &
echo $! > "$DIR/tailscaled.pid"
i=0
while [ $i -lt 15 ]; do
  [ -S "$SOCK" ] && break
  sleep 1
  i=$((i + 1))
done
if [ ! -S "$SOCK" ]; then
  log "control socket never appeared"
  echo "failed no-socket" > "$STATE"
  echo "tailscaled did not start. See $DIR/tailscaled.log."
  exit 1
fi

IP=$("$TSC" --socket="$SOCK" ip -4 2>/dev/null | head -n 1)
if [ -z "$IP" ]; then
  echo pending > "$STATE"
  "$TSC" --socket="$SOCK" up --hostname="$HOST" --accept-dns=false --netfilter-mode=off \
    >> "$DIR/login.log" 2>&1 &
  i=0
  while [ $i -lt "$TIMEOUT" ]; do
    IP=$("$TSC" --socket="$SOCK" ip -4 2>/dev/null | head -n 1)
    [ -n "$IP" ] && break
    if [ ! -s "$URLFILE" ]; then
      U=$(grep -oE 'https://login\.tailscale\.com/[A-Za-z0-9/_-]+' "$DIR/login.log" 2>/dev/null | head -n 1)
      if [ -n "$U" ]; then
        printf '%s\n' "$U" > "$URLFILE"
        log "login url ready"
      fi
    fi
    sleep 1
    i=$((i + 1))
  done
fi

if [ -z "$IP" ]; then
  log "no tailnet address after ${TIMEOUT}s; tailscaled left running for a later retry"
  echo "waiting" > "$STATE"
  echo "No tailnet address yet. Approve the login link, then tap 'Sign in to Tailscale' again."
  exit 2
fi

printf '%s\n' "$IP" > "$IPFILE"
echo "ok $IP" > "$STATE"
log "signed in with tailnet address $IP"

"$TSC" --socket="$SOCK" down >> "$LOG" 2>&1 || true
PID=$(cat "$DIR/tailscaled.pid" 2>/dev/null)
if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
  kill "$PID" 2>/dev/null
fi
rm -f "$DIR/tailscaled.pid"
log "tailscaled stopped after sign-in"

echo "Signed in. This phone's tailnet address is $IP."
