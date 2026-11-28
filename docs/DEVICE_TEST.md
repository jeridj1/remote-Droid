# Installing and testing on the two phones

This is the step-by-step for the first real-device run: ellis (Moto G Pure, Magisk 31.1,
Android 12) and the controller (S23 Ultra). The four owner decisions this build assumes are
recorded in [`IMPLEMENTATION_STATUS.md`](IMPLEMENTATION_STATUS.md) §4; the checks at the end
are the same list as §8 there, in the order you will actually hit them.

Nothing here reboots either phone. Every step is a one-shot command or a button.

## 1. Where the APKs are

**From GitHub Actions (no build machine needed).** Every push to `main` runs
`.github/workflows/android-build.yml`, which runs both test suites, assembles the apps and
uploads them as one artifact:

1. Open the repository → **Actions** → **Android build** → the newest green run.
2. Scroll to **Artifacts** → download `remote-droid-debug-apks.zip`.
3. Unzip it: `device-debug.apk` is for ellis, `controller-debug.apk` is for the S23.

**From a local build.**

```sh
gradle :device:assembleDebug :controller:assembleDebug
# device/build/outputs/apk/debug/device-debug.apk
# controller/build/outputs/apk/debug/controller-debug.apk
```

Install with `adb install -r device-debug.apk` and `adb install -r controller-debug.apk`.

These are debug builds signed with a debug keystore. Two different machines (and two
different CI runs) produce *different* debug keys, so if Android answers
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`, uninstall the old build first (`adb uninstall
com.jeridj1.remotedroid.device` / `…controller`). That costs a re-pair on ellis, so pick one
source of APKs and stay with it for the whole test.

## 2. Provision ellis (once)

Install `device-debug.apk`, then open **Remote Droid** on the phone. Do these in order — the
pairing offer carries the tailnet host, so it must be set first.

| Step | Button | What it does |
| --- | --- | --- |
| 1 | **Request SMS permission** | Grants `RECEIVE_SMS`. Without it the wake SMS never reaches the receiver. |
| 2 | **Grant camera permission** | Grants `CAMERA` for remote camera. Screen share does not use it. |
| 3 | **Install root scripts** | Draws the Magisk prompt → **Allow** (and remember). Writes `/data/adb/remotedroid/{wake.sh,session-stop.sh,run-command.sh}` (0700) and creates `wake.secret` (0600). The status line must read `wake secret ... installed`. |
| 4 | **Set owner number** | The S23's number in E.164 (`+1555…`). Only this number may wake ellis, and it is bound into the wake tag. |
| 5 | **Set tailnet host** | The name ellis joins the tailnet as. `wake.sh` runs `tailscale up --hostname=ellis`, so this must be `ellis` or the MagicDNS name you actually gave it. The controller dials exactly this string. |
| 6 | **New pairing offer** | Copies one single-use offer to the clipboard and writes `pairing-offer.txt`. Takes a few minutes to expire. |

Also grant root to the `shell` uid: **Magisk → Superuser →** find `shell` and allow it. The
controller's commands arrive as `su` from `adbd`, i.e. as that uid; without it every command
hangs on an approval dialog nobody is looking at.

The status block at the top is the source of truth for steps 1–3 (`root`, `wake secret`,
`sms permission`, `camera perm`, `owner number`, `tailnet host`).

## 3. Tailscale files on ellis (once)

The repo does **not** ship Tailscale binaries. `wake.sh` expects exactly three paths:

| Path | Contents |
| --- | --- |
| `/data/adb/remotedroid/bin/tailscaled` | arm64 `tailscaled` executable, mode 0700 |
| `/data/adb/remotedroid/bin/tailscale` | arm64 `tailscale` CLI executable, mode 0700 |
| `/data/adb/remotedroid/tailscale.authkey` | a reusable tailnet auth key, mode 0600 |

Take the two executables from the Tailscale Android app's `arm64-v8a` native libraries (they
are ordinary ELF binaries with a `.so` name) or from a Tailscale Magisk build, rename them as
above, then:

```sh
adb push tailscaled /data/local/tmp/tailscaled
adb push tailscale  /data/local/tmp/tailscale
adb shell su -c 'mkdir -p /data/adb/remotedroid/bin && cp /data/local/tmp/tailscaled /data/local/tmp/tailscale /data/adb/remotedroid/bin/ && chmod 700 /data/adb/remotedroid/bin/*'
adb shell su -c 'cat > /data/adb/remotedroid/tailscale.authkey && chmod 600 /data/adb/remotedroid/tailscale.authkey'
# paste the key, then Ctrl-D
```

Without an auth key `wake.sh` falls back to interactive `tailscale up`, which prints a login
URL into `session.log` and never finishes by itself — this design has no interactive login.

## 4. Pair the controller (out of band, no network)

The offer and the response travel as text, never over a socket.

1. On **ellis**: **New pairing offer**. The text is on the clipboard. Get it to the S23 —
   paste it into a note or a message to yourself, or
   `adb pull /sdcard/Android/data/com.jeridj1.remotedroid.device/files/pairing-offer.txt`.
2. On the **S23**: install `controller-debug.apk`, open it, tap **Pair with ellis**.
   Paste the offer, then ellis's number, then *this* phone's number (it must be the same
   number as step 4 on ellis). Tap **Create response**.
3. The app copies an `RD-AUTH-1|…` code and shows it. Get that back to ellis.
4. On **ellis**: **Import controller pairing code**, paste, **Authorize**. Expect
   `paired: SHA256:…`. This writes `wake.secret` and `/data/adb/remotedroid/controller.active`
   — if root is not working it says so instead of pretending.

The controller now shows `ellis · <device id> · <tailnet host> · <number>` and the primary
button becomes **Wake ellis**. Long-pressing that button forgets the pairing.

## 5. The one-time ADB authorization

The controller has its own RSA host key, so the first ADB connection from it is a stranger to
ellis's `adbd` and Android will show **“Allow USB debugging?”** on ellis. This is the only
time a dialog is expected:

1. Wake ellis's screen, tick **Always allow from this computer**, tap **Allow**.
2. That key is now in `/data/misc/adb/adb_keys` and no later session asks again.

If you would rather pre-authorize it, the controller's key lives in
`/data/data/com.jeridj1.remotedroid.controller/files/adb_host_key.pkcs8` (private PKCS#8; the
public half in `adb_keys` format can be derived from it, but the dialog is one tap).

## 6. Run the test

On the S23, with Wi-Fi/data on and the Tailscale app signed in to the same tailnet:

1. Tap **Wake ellis**. The app sends the signed SMS; ellis verifies sender + counter + HMAC,
   then runs `wake.sh` as root. Status goes `Waking` → `Connected` after the probe hits
   `tailscale:5555` (takes a few seconds; tap **Re-check connection** if it lags).
2. The wake text `RD-WAKE-1 …` appears in the normal message thread on ellis. That is the
   accepted behaviour (§4.1) — delete it.
3. Each tile is one signed command, and its dialog shows the raw `RD-RESP-1` body:
   - **Apps** → running apps list.
   - **ADB** → enables/confirms ADB.
   - **Files** → shared-storage listing.
   - **Hardware** → `/sys/bus/usb` listing.
   - **Screen** → consent dialog once, then the live viewer (1 frame / 1.5 s). Closing the
     viewer sends `screen.stop`.
   - **Camera** → camera indicator, then the viewer; closing sends `camera.stop`.
4. Long-press the status chip → **Close session** runs `session-stop.sh`: ADB back to
   USB-only, tunnel down, firewall rules removed.

To test the scripts before trusting the SMS path, run them by hand — this does not advance
the app's wake counter, so a later real SMS with counter 1 still works:

```sh
adb shell su -c 'sh /data/adb/remotedroid/wake.sh 0'      # tunnel + adbd up
adb shell su -c 'cat /data/adb/remotedroid/session.state' # -> active
adb shell su -c 'sh /data/adb/remotedroid/session-stop.sh'
```

## 7. What to look for, in order

1. `su` from the app (**Install root scripts**) and from `adb shell` runs with no prompt
   after the Magisk grant.
2. `wake.sh` gives a tailnet address, and port 5555 answers from the S23 over the tailnet
   but **not** from the LAN (`nc -z <ellis-lan-ip> 5555` from a laptop → refused/timeout).
3. A tile answers with an `RD-RESP-1` block. This is the `app_process` check: if it prints
   `RD-EXIT:` with a Java error instead, the root runner cannot load the APK and the fallback
   in `IMPLEMENTATION_STATUS.md` §5 applies — tell me what it printed.
4. Ordinary SMS still arrives normally; the wake SMS arrives too.
5. A replayed wake SMS does nothing, a wake from another number does nothing, and a replayed
   command answers `DENIED: REPLAYED`.
6. `session-stop.sh` leaves the phone as it was: `getprop service.adb.tcp.port` → `-1`, no
   `tailscaled` process, no 5555 rules in `iptables -L INPUT -n`.
7. The screen never turns on during steps 2, 3, 5 and 6, and nothing appears in the shade.
8. Screen share: consent once after a boot, frames flow, screen-cast indicator visible only
   while the viewer/service lives, gone after **screen.stop**.
9. Camera: indicator on during capture only, frames arrive, `camera.stop` clears it.
10. After a reboot none of it comes back on its own — no daemon, no service, no notification.

## 8. When something fails

Everything on ellis is logged; nothing retries in the background.

```sh
adb shell su -c 'tail -n 40 /data/adb/remotedroid/session.log'
adb shell su -c 'cat /data/adb/remotedroid/session.state'        # dormant|waking|active|failed
adb shell su -c 'tail -n 40 /data/adb/remotedroid/tailscaled.log'
adb shell su -c 'cat /sdcard/Android/data/com.jeridj1.remotedroid.device/files/frames/latest-screen.error'
```

The ellis app's own screen shows the last 25 log lines plus `session`, `last wake` and
`wake counter`, which is usually enough to tell “SMS never arrived” (counter unchanged) from
“scripts failed” (`failed`).

## 9. Known gaps while testing

- `files.push` still answers `UNSUPPORTED`; `network.connect`/`disconnect` are wrappers over
  the existing scripts; `hardware.usb.list` is a `/sys/bus/usb` read.
- Screen capture needs one consent tap after each boot, with the ongoing MediaProjection
  notification and the screen-cast indicator visible while it runs — per §4.2.
- `wake.sh` assumes legacy `iptables` and interfaces `wlan0` / `rmnet_data*`. If ellis uses
  `nftables` or different interface names, LAN reachability on 5555 is the symptom; send me
  `iptables -L INPUT -n` and `ip link` from ellis.
