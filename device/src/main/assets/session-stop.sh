#!/system/bin/sh
# Remote Droid — session stop.
#
# Reverses wake.sh exactly: ADB back to USB-only, tunnel down, firewall rules removed.
# No reboot, no app restart, no service bounce. Runs once and exits.

set -u

DIR=/data/adb/remotedroid
LOG=$DIR/session.log
STATE=$DIR/session.state
SOCK=$DIR/tailscaled.sock
IFACE=tailscale0
PORT=5555
TS=$(date -u +%Y-%m-%dT%H:%M:%SZ)

log() { echo "$TS stop $*" >> "$LOG"; }

setprop service.adb.tcp.port -1
stop adbd 2>/dev/null
start adbd 2>/dev/null
log "adbd back to USB only"

for iface in "$IFACE" wlan0 rmnet_data0 rmnet_data1 rmnet_data2; do
  while iptables -D INPUT -i "$iface" -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null; do :; done
  while iptables -D INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP 2>/dev/null; do :; done
done
log "firewall rules removed"

if [ -x "$DIR/bin/tailscale" ] && [ -S "$SOCK" ]; then
  "$DIR/bin/tailscale" --socket="$SOCK" down >> "$LOG" 2>&1 || true
fi

if [ -f "$DIR/tailscaled.pid" ]; then
  PID=$(cat "$DIR/tailscaled.pid")
  if kill -0 "$PID" 2>/dev/null; then
    kill "$PID" 2>/dev/null
    i=0
    while kill -0 "$PID" 2>/dev/null && [ $i -lt 10 ]; do
      sleep 1
      i=$((i + 1))
    done
  fi
  rm -f "$DIR/tailscaled.pid"
fi
log "tailscaled stopped"

echo "dormant" > "$STATE"
log "session dormant"
