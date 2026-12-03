#!/usr/bin/env bash
# rd-bridge.sh — turn this Debian machine into the assistant's way into the phone.
#
# Run it once, as your normal user (it asks for sudo where it needs it):
#
#     bash rd-bridge.sh
#
# After that, each time you want the assistant to be able to work:
#
#     rd-open            # starts ssh, reachable over the tailnet only, and adb
#     rd-close           # stops ssh and the adb server again
#
# Nothing here starts by itself, nothing here reboots anything, and nothing here
# touches either phone. The phone is only reachable while you have it plugged in
# over USB or while ellis has its own tailnet session up.
set -euo pipefail

log()  { printf '\n== %s\n' "$*"; }
warn() { printf '!! %s\n' "$*" >&2; }
die()  { printf 'xx %s\n' "$*" >&2; exit 1; }

ME=$(id -un)
HOME_DIR=$HOME

[ "$(id -u)" -ne 0 ] || die "run this as your normal user, not with sudo: bash rd-bridge.sh"
command -v apt-get >/dev/null 2>&1 || die "this script is for Debian/Ubuntu; no apt-get found"
command -v sudo >/dev/null 2>&1 || die "sudo is required"
sudo -v || die "sudo authentication failed"

log "1/5 packages"
missing=()
for pkg in adb openssh-server curl; do
    dpkg -s "$pkg" >/dev/null 2>&1 || missing+=("$pkg")
done
if [ ${#missing[@]} -gt 0 ]; then
    sudo apt-get update
    sudo apt-get install -y "${missing[@]}"
else
    echo "already installed: adb openssh-server curl"
fi
# udev rules, so adb can open a plugged-in phone as your user and not just as root
if ! dpkg -s android-sdk-platform-tools-common >/dev/null 2>&1; then
    sudo apt-get install -y android-sdk-platform-tools-common || \
        warn "could not install android-sdk-platform-tools-common; unplug and replug the phone if adb cannot see it"
fi
id -nG "$ME" | grep -qw plugdev || sudo usermod -aG plugdev "$ME"

log "2/5 tailscale"
if ! command -v tailscale >/dev/null 2>&1; then
    curl -fsSL https://tailscale.com/install.sh | sudo sh
else
    echo "already installed: $(tailscale version | head -n1)"
fi
sudo systemctl enable --now tailscaled >/dev/null
ts() { sudo tailscale "$@"; }
if ts ip -4 >/dev/null 2>&1; then
    echo "this machine is already signed in to the tailnet"
else
    echo "a browser link will appear below: open it and approve this machine."
    ts up --hostname="rd-$(hostname -s)"
fi
TSIP=$(ts ip -4 | head -n1)
[ -n "$TSIP" ] || die "tailscale did not report an address; run 'sudo tailscale status' and see what it says"
echo "tailnet address of this machine: $TSIP"

log "3/5 ssh, tailnet only, key only, stopped until you open it"
sudo install -d -m 0755 /etc/ssh/sshd_config.d
drop=/etc/ssh/sshd_config.d/60-rd-tailnet.conf
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
cat >"$tmp" <<EOF
# Remote Droid bridge. Written by tools/rd-bridge.sh; safe to delete.
# No LAN listener: ssh binds to the tailnet address only.
ListenAddress ${TSIP}
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
AllowUsers ${ME}
EOF
sudo install -m 0644 "$tmp" "$drop"
if ! sudo sshd -t; then
    sudo rm -f "$drop"
    die "sshd rejected the setting, so it was removed again; nothing was changed"
fi
echo "ssh now accepts ${ME} only, over the tailnet only. If this box already served other\n   accounts over ssh, delete $drop first and rd-open will still work for ${ME}."
if [ "$(stat -c %a "$HOME_DIR")" -gt 755 ] 2>/dev/null; then
    warn "$HOME_DIR is more permissive than 755, and sshd refuses keys in that case. Fix with: chmod go-w $HOME_DIR"
fi
sudo systemctl enable ssh >/dev/null
if [ -n "${SSH_CONNECTION:-}" ]; then
    warn "you are connected over ssh, so ssh was left running; 'rd-close' will stop it"
else
    sudo systemctl stop ssh 2>/dev/null || true
    echo "ssh is installed but stopped: it only runs after you type rd-open"
fi

log "4/5 your account's key slot"
install -d -m 0700 "$HOME_DIR/.ssh"
touch "$HOME_DIR/.ssh/authorized_keys"
chmod 600 "$HOME_DIR/.ssh/authorized_keys"
echo "the assistant gives you one public key line in chat; add it with:"
echo "  printf '%s\\n' '<the key line>' >> $HOME_DIR/.ssh/authorized_keys"

log "5/5 rd-open / rd-close"
install -d -m 0755 "$HOME_DIR/.local/bin"
cat >"$HOME_DIR/.local/bin/rd-open" <<EOF
#!/usr/bin/env bash
# Open the bridge for one session. rd-close shuts it again.
set -uo pipefail
sudo systemctl start ssh || { echo "ssh did not start: sudo journalctl -u ssh -n 20"; exit 1; }
ip=\$(sudo tailscale ip -4 | head -n1)
echo "ssh open on the tailnet only, as ${ME}@\${ip}"
adb start-server >/dev/null 2>&1
if [ \$# -ge 1 ]; then
    adb connect "\$1:5555"
fi
adb devices -l 2>/dev/null || true
echo "an empty list means this box cannot see a phone: plug ellis in over USB,"
echo "or run 'rd-open <ellis-tailnet-ip>' while ellis has its own session up"
echo "when you are done: rd-close"
EOF
cat >"$HOME_DIR/.local/bin/rd-close" <<'EOF'
#!/usr/bin/env bash
# Shut the bridge again: no ssh listener, no adb server.
set -uo pipefail
sudo systemctl stop ssh
adb kill-server >/dev/null 2>&1 || true
echo "closed: ssh is stopped and the adb server is gone"
EOF
chmod 0755 "$HOME_DIR/.local/bin/rd-open" "$HOME_DIR/.local/bin/rd-close"

cat <<EOF

== done

This machine : $ME@$TSIP  (tailnet name rd-$(hostname -s))
Open a session: $HOME_DIR/.local/bin/rd-open       (add a phone address: rd-open \$ELLIS_TAILNET_IP)
Close it     : $HOME_DIR/.local/bin/rd-close

Two things still need you, both in chat:
  1. the assistant's public key line, appended to $HOME_DIR/.ssh/authorized_keys
  2. your approval of the assistant's own tailnet node, when it asks for it

Back here, that is it. Nothing else on this machine changes.
EOF
