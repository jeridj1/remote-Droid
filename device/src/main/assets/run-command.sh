#!/system/bin/sh
# Remote Droid — root-side command entry point.
#
# The controller hands one signed envelope here over the authenticated ADB channel. This
# script does exactly three things: store the envelope, start the verifier, report its exit
# code. It does not parse, trust or execute the envelope itself — the verifier in the app
# checks the P-256 signature and the allowlist before anything privileged runs.
#
# Started by the controller as:  su -c 'sh /data/adb/remotedroid/run-command.sh <base64>'

set -u

B64="${1:-}"
DIR=/data/adb/remotedroid
PKG=com.jeridj1.remotedroid.device
RUNNER=com.jeridj1.remotedroid.device.cli.RunnerMain

if [ -z "$B64" ]; then
  echo "RD-ERROR: no command was supplied"
  exit 2
fi

mkdir -p "$DIR" 2>/dev/null
chmod 700 "$DIR" 2>/dev/null

printf %s "$B64" | base64 -d > "$DIR/cmd.in" 2>/dev/null
if [ ! -s "$DIR/cmd.in" ]; then
  echo "RD-ERROR: could not store the command"
  exit 2
fi
chmod 600 "$DIR/cmd.in"

APK=$(pm path "$PKG" 2>/dev/null | head -n 1 | cut -d: -f2)
if [ -z "$APK" ]; then
  echo "RD-ERROR: $PKG is not installed"
  exit 3
fi

# Not an Android component: app_process runs the verifier as a plain root process, so no
# Activity, Service, notification or on-screen element is involved.
CLASSPATH="$APK" app_process /system/bin "$RUNNER"
echo "RD-EXIT:$?"
