#!/system/bin/sh
# Remote Droid — session over a USB cable instead of the tailnet.
#
# Turns ellis into a USB network device (RNDIS) and exposes ADB on TCP only on that USB
# interface, so the controller can dial the cable's own address. No internet, no Wi-Fi, no
# tunnel: this is the "type C to type C cable" path.
#
# The other phone must be the USB host (Samsung phones do this; if the cable's role is wrong
# nothing appears and this script says so). Afterwards session-stop.sh restores the USB
# functions and closes ADB.

set -u

DIR=/data/adb/remotedroid
LOG=$DIR/session.log
STATE=$DIR/session.state
PORT=5555

log() { echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) usb $*" >> "$LOG"; }

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null

PREV=$(getprop sys.usb.config)
log "usb functions were '$PREV'"

# The boot-time tether script (rd-usb-tether.sh) keeps RNDIS attached permanently. When it
# has already built the link, `svc usb setFunctions rndis` must not run: it relinks
# configs/b.1/f2 back to adb, which tears the tether down and leaves the computer offline.
if ip -4 addr show rndis0 2>/dev/null | grep -q 'inet '; then
  log "rndis0 already up (permanent USB tether); leaving the gadget alone"
else
  [ -f "$DIR/usb.prev" ] || printf '%s\n' "$PREV" > "$DIR/usb.prev"
  if ! svc usb setFunctions rndis 2>/dev/null && ! svc usb setFunction rndis 2>/dev/null; then
    log "could not switch the USB gadget to rndis"
    echo "failed usb-function" > "$STATE"
    echo "The phone refused to switch its USB mode to RNDIS."
    exit 1
  fi
fi

# The tethering service configures the interface once the gadget reports RNDIS; give it a
# bounded moment, then read the real address instead of assuming 192.168.42.129.
i=0
IFACE=""
IP=""
while [ $i -lt 20 ]; do
  for candidate in rndis0 usb0; do
    LINE=$(ip -4 addr show "$candidate" 2>/dev/null | grep 'inet ' | head -n 1)
    if [ -n "$LINE" ]; then
      IFACE=$candidate
      IP=$(printf '%s\n' "$LINE" | sed 's/.*inet \([0-9.]*\).*/\1/')
      break
    fi
  done
  [ -n "$IP" ] && break
  sleep 1
  i=$((i + 1))
done

if [ -z "$IP" ]; then
  log "no USB network address after 20s; is the cable plugged into a host?"
  echo "failed no-usb-address" > "$STATE"
  echo "No USB network came up. Plug the cable in, make sure the controller phone is the USB host, then try again."
  exit 1
fi
log "usb interface $IFACE address $IP"

iptables -C INPUT -i "$IFACE" -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null \
  || iptables -I INPUT -i "$IFACE" -p tcp --dport "$PORT" -j ACCEPT
for iface in wlan0 rmnet_data0 rmnet_data1 rmnet_data2; do
  iptables -C INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP 2>/dev/null \
    || iptables -I INPUT -i "$iface" -p tcp --dport "$PORT" -j DROP
done

setprop service.adb.tcp.port "$PORT"
stop adbd 2>/dev/null
start adbd 2>/dev/null
log "adbd listening on $IFACE ($IP):$PORT"

printf '%s\n' "$IP" > "$DIR/session.ip"
echo "active" > "$STATE"
log "usb session active"

echo "USB link up. Controller address: $IP"
