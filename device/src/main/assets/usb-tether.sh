#!/system/bin/sh
# Remote Droid — USB (RNDIS) internet sharing for ellis.
#
# Why this exists:
#   * sys.usb.config "rndis,adb" makes init link configs/b.1/f2 to ffs.adb twice, so no
#     rndis0 netdev is ever created and the USB-tethering toggle in Settings does nothing.
#   * "cmd tethering" has no implementation on this build, so even with rndis0 present
#     nothing installs a DHCP server, NAT, ip rules or routes for the tether link.
# This script recreates the gadget function link and installs the pieces Android's
# TetherController would have installed: routes, ip rules, MASQUERADE, MSS clamp, udhcpd.
#
# Idempotent; safe to re-run at any time:
#   su -c 'sh /data/adb/service.d/rd-usb-tether.sh'

LOG=/data/local/tmp/rd-usb-tether.log
G=/config/usb_gadget/g1

CLIENT_IF=rndis0
CLIENT_IP=192.168.42.129
CLIENT_PREFIX=24
CLIENT_NET=192.168.42.0/24
POOL_START=192.168.42.130
POOL_END=192.168.42.150

TBL_FWD=100
TBL_BACK=101
RULE_FWD=21000
RULE_LOCAL=21010
RULE_BACK=21020

CONF=/data/local/tmp/udhcpd.conf
LEASES=/data/local/tmp/udhcpd.leases
PIDFILE=/data/local/tmp/udhcpd.pid
BUSYBOX=/data/adb/magisk/busybox

log() { echo "$(date '+%m-%d %H:%M:%S') $*" >>"$LOG"; }

log "--- start (pid $$) ---"

# ---------------------------------------------------------------- upstream ---
find_upstream() {
    UP_IF=""
    UP_GW=""
    for t in ccmni2 ccmni0 ccmni1; do
        gw=$(ip route show table "$t" 2>/dev/null | awk '$1=="default" && $2=="via" {print $3; exit}')
        if [ -n "$gw" ]; then
            UP_IF=$t
            UP_GW=$gw
            return 0
        fi
    done
    for t in ccmni2 ccmni0 ccmni1; do
        if ip -4 addr show "$t" 2>/dev/null | grep -q 'inet '; then
            UP_IF=$t
            return 0
        fi
    done
    return 1
}

# At boot this runs before mobile data is attached, so wait for it (up to ~2 min)
# instead of giving up and leaving the link unconfigured.
tries=0
while ! find_upstream; do
    tries=$((tries + 1))
    if [ $tries -gt 24 ]; then
        log "FATAL: no cellular interface with an address (is mobile data on?)"
        echo "rd-usb-tether: no cellular interface up"
        exit 1
    fi
    [ $tries -eq 1 ] && log "waiting for mobile data to come up"
    sleep 5
done
log "upstream=$UP_IF gw=${UP_GW:-none}"

# ------------------------------------------------------------------ gadget ---
CFG=""
for d in "$G"/configs/b.*; do
    [ -e "$d" ] && CFG=$d && break
done
if [ -z "$CFG" ]; then
    log "FATAL: no $G/configs/b.* config"
    echo "rd-usb-tether: usb config missing"
    exit 1
fi

if [ ! -d "$G/functions/rndis.gs4" ]; then
    mkdir "$G/functions/rndis.gs4" 2>>"$LOG" && log "created functions/rndis.gs4"
fi

if [ ! -d "$G/functions/rndis.gs4" ]; then
    log "FATAL: cannot create the rndis function"
    echo "rd-usb-tether: rndis function missing"
    exit 1
fi

WANT='../../../../usb_gadget/g1/functions/rndis.gs4'
HAVE=$(readlink "$CFG/f2" 2>/dev/null)
if [ "$HAVE" = "$WANT" ]; then
    log "gadget: f2 already -> rndis.gs4"
else
    UDC_NAME=$(cat "$G/UDC" 2>/dev/null)
    [ -z "$UDC_NAME" ] && UDC_NAME=$(ls /sys/class/udc 2>/dev/null | head -1)
    log "gadget: relinking f2 (was '${HAVE:-absent}'), udc=$UDC_NAME"
    [ -n "$(cat "$G/UDC" 2>/dev/null)" ] && echo "" >"$G/UDC" 2>>"$LOG"
    i=0
    while [ -n "$(cat "$G/UDC" 2>/dev/null)" ] && [ $i -lt 20 ]; do
        sleep 0.1
        i=$((i + 1))
    done
    ( cd "$CFG" && rm -f f2 && ln -s "$WANT" f2 ) 2>>"$LOG"
    if [ -n "$UDC_NAME" ]; then
        echo "$UDC_NAME" >"$G/UDC" 2>>"$LOG" || log "gadget: rebind failed"
    fi
    sleep 1
    if [ "$(getprop init.svc.adbd)" != "running" ]; then
        log "gadget: restarting adbd after rebind"
        setprop ctl.restart adbd
    fi
    log "gadget: rebound"
fi

i=0
while [ ! -e "/sys/class/net/$CLIENT_IF" ] && [ $i -lt 50 ]; do
    sleep 0.1
    i=$((i + 1))
done
if [ ! -e "/sys/class/net/$CLIENT_IF" ]; then
    log "FATAL: $CLIENT_IF did not appear"
    echo "rd-usb-tether: $CLIENT_IF missing"
    exit 1
fi

# ------------------------------------------------------------- l2/l3 setup ---
ip link set "$CLIENT_IF" up
ip addr add "$CLIENT_IP/$CLIENT_PREFIX" dev "$CLIENT_IF" 2>>"$LOG"
log "$CLIENT_IF=$(ip -4 addr show "$CLIENT_IF" | awk '/inet / {print $2; exit}')"

echo 1 >/proc/sys/net/ipv4/ip_forward
for f in "$CLIENT_IF" "$UP_IF"; do
    [ -w "/proc/sys/net/ipv4/conf/$f/rp_filter" ] && echo 2 >"/proc/sys/net/ipv4/conf/$f/rp_filter"
done

# --------------------------------------------------------------- routing -----
# Client -> internet. Without this the kernel hits Android's final
# "32000: from all unreachable" rule, because forwarded packets never match the
# "iif lo" rules and the main table is not consulted for them.
if [ -n "$UP_GW" ]; then
    ip route replace default via "$UP_GW" dev "$UP_IF" table $TBL_FWD
else
    ip route replace default dev "$UP_IF" table $TBL_FWD
fi
ip route replace "$CLIENT_NET" dev "$CLIENT_IF" table $TBL_FWD

# Internet -> client. Deliberately no default route here so stray inbound traffic
# is not sent straight back into the modem.
ip route replace "$CLIENT_NET" dev "$CLIENT_IF" table $TBL_BACK

ip rule del from "$CLIENT_NET" lookup $TBL_FWD 2>/dev/null
ip rule add from "$CLIENT_NET" lookup $TBL_FWD pref $RULE_FWD
ip rule del iif "$CLIENT_IF" lookup $TBL_FWD 2>/dev/null
ip rule add iif "$CLIENT_IF" lookup $TBL_FWD pref $RULE_LOCAL
ip rule del iif "$UP_IF" lookup $TBL_BACK 2>/dev/null
ip rule add iif "$UP_IF" lookup $TBL_BACK pref $RULE_BACK
log "routes/rules installed (tables $TBL_FWD,$TBL_BACK)"

# -------------------------------------------------------------------- NAT ----
iptables -t nat -C tetherctrl_nat_POSTROUTING -o "$UP_IF" -j MASQUERADE 2>/dev/null ||
    iptables -t nat -A tetherctrl_nat_POSTROUTING -o "$UP_IF" -j MASQUERADE 2>>"$LOG"

iptables -C FORWARD -i "$CLIENT_IF" -j ACCEPT 2>/dev/null ||
    iptables -I FORWARD 1 -i "$CLIENT_IF" -j ACCEPT 2>>"$LOG"
iptables -C FORWARD -o "$CLIENT_IF" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null ||
    iptables -I FORWARD 1 -o "$CLIENT_IF" -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>>"$LOG"

# The cellular link's MTU is smaller than the 1500 the PC sees, so clamp TCP MSS or
# the PC blackholes every full-size response.
for dir in -o -i; do
    iptables -t mangle -C FORWARD "$dir" "$CLIENT_IF" -p tcp --tcp-flags SYN,RST SYN \
        -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null && continue
    iptables -t mangle -A FORWARD "$dir" "$CLIENT_IF" -p tcp --tcp-flags SYN,RST SYN \
        -j TCPMSS --clamp-mss-to-pmtu 2>>"$LOG"
done
log "nat/forward/mss installed"

# ------------------------------------------------------------------- DHCP ----
DNS_LIST="${RD_DNS:-$(getprop net.dns1) $(getprop net.dns2)}"
DNS_LIST=$(echo "$DNS_LIST")
case "$DNS_LIST" in
    *[0-9].[0-9]*) ;;
    *) DNS_LIST="1.1.1.1 8.8.8.8" ;;
esac

cat >"$CONF" <<EOF
start $POOL_START
end $POOL_END
interface $CLIENT_IF
opt dns $DNS_LIST
opt router $CLIENT_IP
opt subnet 255.255.255.0
opt lease 86400
lease_file $LEASES
EOF
[ -f "$LEASES" ] || : >"$LEASES"
log "dhcp conf written (dns: $DNS_LIST)"

# Exactly one DHCP server on the link: stop any previous instance first, then start a
# detached one so it survives the shell that launched it.
old=$(ps -A -o PID,ARGS 2>/dev/null | awk '/udhcpd -f .*udhcpd\.conf$/ {print $1}')
if [ -n "$old" ]; then
    kill $old 2>/dev/null
    sleep 0.3
    log "stopped previous udhcpd ($old)"
fi
: >"$PIDFILE"
"$BUSYBOX" setsid "$BUSYBOX" udhcpd -f "$CONF" >>"$LOG" 2>&1 </dev/null &
echo $! >"$PIDFILE"
sleep 1
if kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
    log "udhcpd started (pid $(cat "$PIDFILE")) serving $POOL_START-$POOL_END"
else
    log "ERROR: udhcpd exited (see log above)"
    rm -f "$PIDFILE"
fi

# ----------------------------------------------------- maintenance channel ----
# The gadget function that used to carry USB ADB is now RNDIS, so after a reboot the only
# way back into the phone is the cable. Keep ADB on that cable link and nowhere else: the
# ACCEPT is scoped to rndis0, and every other interface is dropped explicitly because
# Android's own rule set allows ADB on any interface once a TCP port is set.
setprop service.adb.tcp.port 5555
stop adbd 2>/dev/null
start adbd 2>/dev/null
iptables -C INPUT -i "$CLIENT_IF" -p tcp --dport 5555 -j ACCEPT 2>/dev/null ||
    iptables -I INPUT -i "$CLIENT_IF" -p tcp --dport 5555 -j ACCEPT 2>>"$LOG"
for iface in wlan0 rmnet_data0 rmnet_data1 rmnet_data2 "$UP_IF"; do
    iptables -C INPUT -i "$iface" -p tcp --dport 5555 -j DROP 2>/dev/null ||
        iptables -I INPUT -i "$iface" -p tcp --dport 5555 -j DROP 2>>"$LOG"
done
log "adbd on $CLIENT_IF:5555 (cable maintenance channel)"

echo "rd-usb-tether: upstream=$UP_IF gw=${UP_GW:-none} client=$CLIENT_IP"
log "--- done ---"
