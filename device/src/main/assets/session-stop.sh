#!/system/bin/sh
# Remote Droid — session stop.
#
# Reverses wake.sh (and usb-link.sh) exactly: ADB back to USB-only, tunnel down, firewall
# rules removed, USB functions restored. No reboot, no app restart, no service bounce. Runs
# once and exits.

set -u

DIR=/data/adb/remotedroid
LOG=$DIR/session.log
STATE=$DIR/session.state
SOCK=$DIR/tailscaled.sock
IFACE=tailscale0
PORT=5555
STAMP=$(date -u +%Y-%m-%dT%H:%M:%SZ)

log() { echo "$STAMP stop $*" >> "$LOG"; }

setprop service.adb.tcp.port -1
stop adbd 2>/dev/null
start adbd 2>/dev/null
log "adbd back to USB only"

for iface in "$IFACE" rndis0 usb0 wlan0 rmnet_data0 rmnet_data1 rmnet_data2; do
  while iptables -D INPUT -i "$iface" -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null; do :; done
  while iptables -D INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP 2>/dev/null; do :; done
done
log "firewall rules removed"

# wake.sh installs a pref-5200 rule so tailscaled's fwmark reaches the default route table;
# drop it again so a dormant phone has no extra routing state.
if ip rule del pref 5200 2>/dev/null; then
  log "fwmark routing rule removed"
fi

# usb-link.sh switched the USB gadget to RNDIS for the cable link; put back whatever was
# there before (normally mtp,adb) so the port is still a normal USB device afterwards.
if [ -f "$DIR/usb.prev" ]; then
  PREV=$(cat "$DIR/usb.prev")
  if [ "$(getprop sys.usb.config)" = "rndis" ] && [ -n "$PREV" ] && [ "$PREV" != "rndis" ]; then
    svc usb setFunctions "$PREV" 2>/dev/null || svc usb setFunction "$PREV" 2>/dev/null
    log "usb functions restored to $PREV"
  fi
  rm -f "$DIR/usb.prev"
fi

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
