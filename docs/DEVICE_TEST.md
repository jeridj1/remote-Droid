# Installing and testing on the two phones

This is the step-by-step for the first real-device run: ellis (Moto G Pure, Magisk 31.1,
Android 12) and the controller (S23 Ultra). The four owner decisions this build assumes are
recorded in [`IMPLEMENTATION_STATUS.md`](IMPLEMENTATION_STATUS.md) §4; the checks at the end
are the same list as §8 there, in the order you will actually hit them.

Nothing here reboots either phone and nothing needs a terminal on a computer. Every step is a
button in the app on the phone.

## 1. Where the APKs are

**From GitHub Actions (no build machine needed).** Every push to `main` runs
`.github/workflows/android-build.yml`, which runs both test suites, assembles the apps and
uploads them as one artifact:

1. Open the repository → **Actions** → **Android build** → the newest green run.
2. Scroll to **Artifacts** → download `remote-droid-debug-apks.zip`.
3. Unzip it: `device-debug.apk` is for ellis, `controller-debug.apk` is for the S23.

The device APK is about 78 MB because it carries both Tailscale builds (64-bit arm64 and
32-bit arm) inside it, so ellis never downloads anything while you set it up. The controller
APK is about 1 MB.

**From a local build.**

```sh
gradle :device:assembleDebug :controller:assembleDebug
# device/build/outputs/apk/debug/device-debug.apk
# controller/build/outputs/apk/debug/controller-debug.apk
```

Install with `adb install -r device-debug.apk` and `adb install -r controller-debug.apk`.
A local build has no copy of the archive (it is fetched by CI, not committed), so that APK
falls back to downloading the same pinned file once during setup.

These are debug builds signed with a debug keystore. Two different machines (and two
different CI runs) produce *different* debug keys, so if Android answers
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`, uninstall the old build first (`adb uninstall
com.jeridj1.remotedroid.device` / `…controller`). That costs a re-pair on ellis, so pick one
source of APKs and stay with it for the whole test.

## 2. Provision ellis in one tap

Install `device-debug.apk`, open **Remote Droid** on ellis, and tap **One-tap setup**. Approve
the two permission dialogs and the Magisk prompt (**Allow**, and remember the choice).

That one button does everything that used to be a terminal session:

| Step | What happens |
| --- | --- |
| Permissions | Asks for `RECEIVE_SMS` and `CAMERA`. |
| Root scripts | Writes `/data/adb/remotedroid/{wake.sh,session-stop.sh,run-command.sh,tailscale-signin.sh,usb-link.sh}` (0700) and creates `wake.secret` (0600). |
| Device name | Writes `/data/adb/remotedroid/hostname` (`ellis` by default; change it with **Set device name**). |
| Tailscale | Unpacks the official static release for the phone's CPU (`1.104.7`; the APK carries both the arm64 and 32-bit arm archives and picks one from the first supported ABI), checks its pinned SHA-256, streams `tailscaled` + `tailscale` into `/data/adb/remotedroid/bin` (0700) through `su`, and checks each file's size afterwards. No download, and no Tailscale app needed on ellis. Every step goes to `/data/adb/remotedroid/install.log`. |
| Sign-in | Starts the daemon once and shows the tailnet login link. Approve it, and the app records ellis's tailnet address as the controller address. |

Everything it did is echoed into the status block, so a failed step is visible instead of
silent. The status block is the source of truth:

```
root .......... Magisk su available
wake secret ... installed (/data/adb/remotedroid/wake.secret)
wake tag ...... ABCD1234
sms permission  granted
camera perm ... granted
owner number .. (unset)
device name ... ellis
tailscale ..... 1.104.7
last install .. 2026-12-03 09:14 ok — Tailscale 1.104.7 installed in /data/adb/remotedroid/bin (from the copy bundled in this app).
tailnet ....... 100.x.y.z
controller addr 100.x.y.z
```

The `abi` line is what the phone reports for itself. A 32-bit Android userspace on 64-bit
hardware reads something like `armeabi-v7a, armeabi`, and the install log then names the
archive it chose (`using tailscale_1.104.7_arm.tgz`).

`last install` is the outcome of the most recent **Install / repair Tailscale** run and it
survives the screen being redrawn, so a failure cannot scroll past unseen. When it says
`FAILED` the message is the reason: no root, a size or checksum mismatch, `tailscaled`
refusing to start, or the exact `su` error from writing the file.

Two things it cannot do for you:

- **Owner number** (**Set owner number**): the S23's number in E.164 (`+1555…`). Only this
  number may wake ellis, and it is bound into the signed wake tag.
- **Pairing**, in §4 below.

Also grant root to the `shell` uid: **Magisk → Superuser →** find `shell` and allow it. The
controller's commands arrive as `su` from `adbd`, i.e. as that uid; without it every command
hangs on an approval dialog nobody is looking at.

### The Tailscale app is not needed on ellis

The Tailscale **app** plays no part in this build. The device APK carries Tailscale's own
static `tailscaled` and `tailscale`, and **Install / repair Tailscale** re-runs the install
into `/data/adb/remotedroid/bin` at any time; nothing needs `adb push` and nothing needs the
app. If the app is still installed and signed in on ellis, disconnect it while a session runs
(§3a) — two tunnels on one phone fight over the same routes.

`tailscale.authkey` is not required either: the one-time sign-in is enough and `wake.sh` calls
`tailscale up` without a key afterwards. If you prefer a reusable auth key (from
<https://login.tailscale.com/admin/settings/keys>), put it in
`/data/adb/remotedroid/tailscale.authkey` (0600) and the join stays silent even on a fresh
state.

## 3. Pick the network: Tailscale or a USB-C cable

### 3a. Tailscale (works from anywhere)

After the sign-in in §2 there is nothing else to do. Two things matter for a session to work:

- **On ellis, disconnect the Tailscale app for the duration of a session.** Your own
  `tailscaled` owns the same `100.64.0.0/10` routes, and two tunnels on the phone fight over
  them. `wake.sh` notices and writes a `WARNING` line to `session.log` when the app's tunnel is
  already up.
- **On the S23, the Tailscale app must stay connected.** The controller dials a tailnet
  address, so its own app is the way out.

The controller address is the tailnet *IP* (`100.x.y.z`), not a MagicDNS name, so it keeps
working with MagicDNS off and cannot be confused with the Tailscale app's own node.

### 3b. USB-C cable (no internet, no tunnel)

The cable path makes ellis offer a USB network to the other phone and opens ADB on that
interface only. On ellis: plug the cable, then tap **USB cable link (start session)**.

- ellis reads the address the tethering service actually assigned (normally `192.168.42.129`)
  and stores it as the controller address; the app shows it.
- The S23 must be the USB **host**. If nothing appears within ~20 seconds the script says
  `No USB network came up` and nothing else changes — that means the cable's role did not
  come out right. A USB-C OTG adapter on the S23 end is the reliable version of this.
- The cable link *is* the session: it sets `session.adb.tcp.port`, opens 5555 on the cable
  interface, and **Close remote session** (or `session-stop.sh`) restores the phone's normal
  USB functions (`mtp,adb`) and closes ADB again.
- While the link is up the S23 gets its internet through ellis (that is what USB tethering
  does). Turn the link off when you are done if that matters.

Whichever link you use, the address is recorded in the pairing. **Pair while the link you
intend to use is up** — to switch links later, create a new pairing offer on ellis and pair
again.

## 4. Pair the controller (one tap on each phone)

Put both phones on the same Wi-Fi — not a guest network. Then:

1. On **ellis**: **Pair over Wi-Fi (one tap)**. It opens its offer for five minutes and stops
   the moment it pairs.
2. On the **S23**: **Pair with ellis** → **Find ellis on Wi-Fi**. The first time it asks for
   two numbers (ellis's, and this phone's own, which becomes the owner number on ellis);
   after that they are remembered.
3. That is the whole exchange. The S23 broadcasts one search packet, ellis answers with its
   offer, the S23 sends its key and a wake secret back over the same link, and ellis installs
   them as root. Both phones then show the same eight-character **wake tag** and the pairing
   is confirmed automatically.

Nothing is copied, nothing is typed, and the tag comparison is part of the pairing rather than
something you have to notice later.

### The code path, when the search cannot see ellis

A router that isolates Wi-Fi clients will block the broadcast. Nothing else is affected:

1. On **ellis**: **New pairing offer** (or **Copy code instead** in the listening dialog).
2. On the **S23**: **Pair with ellis** → **Paste a code instead**, paste the offer, **Create
   response**.
3. On **ellis**: **Import controller pairing code**, paste the code, **Authorize**.
4. On the **S23**: **Confirm tag** and type the tag ellis now shows.

Both paths write the same things on ellis: `wake.secret`, `/data/adb/remotedroid/controller.active`,
and the owner number from the code. If root is not working the import says so instead of
pretending.

The controller shows `ellis · <device id> · <address> · <number> · tag ABCD2345` and the
primary button becomes **Wake ellis**. Long-pressing that button forgets the pairing.

### If the two phones report different tags

That message means ellis is holding an older wake secret than the S23 — the code never landed,
or an older build made a new secret on every attempt. It is not a broken phone and nothing
needs reinstalling:

- The S23 **keeps the same wake secret** across attempts, so every code it produces has the
  same tag.
- Re-run the pairing (one tap, or the code path), then press **Confirm tag** on the S23 and
  type what ellis shows. The two match as soon as ellis takes a code.
- Sending the same code twice is safe: ellis accepts a repeat of the code it already installed,
  and only refuses a *different* code for an offer it has already used.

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

**Over Tailscale**, on the S23 with Wi-Fi/data on and the Tailscale app signed in:

1. Tap **Wake ellis**. The app sends the signed SMS; ellis verifies sender + counter + HMAC,
   then runs `wake.sh` as root. Status goes `Waking` → `Connected` after the probe hits
   `tailscale:5555` (a few seconds; the button becomes **Re-check connection**).
2. The wake text `RD-WAKE-1 …` appears in the normal message thread on ellis. That is the
   accepted behaviour (§4.1) — delete it.

**Over the USB cable** there is no SMS: start the link in §3b, then open the controller and
tap **Re-check connection**. When the chip says `Connected`, the tiles work; no wake message
is sent. The cable is optional and stays a fallback only: bonding over Wi-Fi (above) and the
tailnet are the supported path, and nothing depends on the cable being used.

Then, either way, each tile is one signed command and its dialog shows the raw `RD-RESP-1`
body:

- **Apps** → running apps list.
- **ADB** → enables/confirms ADB.
- **Files** → shared-storage listing.
- **Hardware** → `/sys/bus/usb` listing.
- **Screen** → consent dialog once, then the live viewer (1 frame / 1.5 s). Closing the
  viewer sends `screen.stop`.
- **Camera** → camera indicator, then the viewer; closing sends `camera.stop`.

Long-press the status chip → **Close session** runs `session-stop.sh`: ADB back to USB-only,
tunnel down, firewall rules removed, USB functions restored.

To test the scripts before trusting the SMS path, run them by hand — this does not advance the
app's wake counter, so a later real SMS with counter 1 still works:

```sh
adb shell su -c 'sh /data/adb/remotedroid/wake.sh 0'      # tunnel up, adbd on 5555
adb shell su -c 'cat /data/adb/remotedroid/session.ip'    # tailnet address
adb shell su -c 'sh /data/adb/remotedroid/session-stop.sh'
```

## 7. What to look for, in order

1. `su` from the app (**One-tap setup**) and from `adb shell` runs with no prompt after the
   Magisk grant.
2. **Install / repair Tailscale** ends with `Tailscale 1.104.7 installed` and the status block
   reads `tailscale ..... 1.104.7`. If it does not, `last install` on the same screen says why,
   and the log section below it shows the folder listings and `install.log`.
3. **Sign in to Tailscale** shows a `login.tailscale.com` link; after approving it the status
   block shows a `100.x.y.z` address and the controller address matches it.
4. `wake.sh` gives the same tailnet address, and port 5555 answers from the S23 over the
   tailnet but **not** from the LAN (`nc -z <ellis-lan-ip> 5555` from a laptop →
   refused/timeout).
5. A tile answers with an `RD-RESP-1` block. This is the `app_process` check: if it prints
   `RD-EXIT:` with a Java error instead, the root runner cannot load the APK and the fallback
   in `IMPLEMENTATION_STATUS.md` §5 applies — tell me what it printed.
6. Ordinary SMS still arrives normally; the wake SMS arrives too.
7. A replayed wake SMS does nothing, a wake from another number does nothing, and a replayed
   command answers `DENIED: REPLAYED`.
8. `session-stop.sh` leaves the phone as it was: `getprop service.adb.tcp.port` → `-1`, no
   `tailscaled` process, no 5555 rules in `iptables -L INPUT -n`, `getprop sys.usb.config`
   back to `mtp,adb`.
9. The screen never turns on during steps 4, 5, 7 and 8, and nothing appears in the shade.
10. Screen share: consent once after a boot, frames flow, screen-cast indicator visible only
    while the viewer/service lives, gone after **screen.stop**.
11. Camera: indicator on during capture only, frames arrive, `camera.stop` clears it.
12. After a reboot none of it comes back on its own — no daemon, no service, no notification.

## 8. When something fails

Everything on ellis is logged; nothing retries in the background.

```sh
adb shell su -c 'tail -n 40 /data/adb/remotedroid/session.log'
adb shell su -c 'cat /data/adb/remotedroid/session.state'        # dormant|waking|active|failed
adb shell su -c 'cat /data/adb/remotedroid/login.state'          # pending|waiting|ok <ip>
adb shell su -c 'cat /data/adb/remotedroid/login.url'
adb shell su -c 'tail -n 40 /data/adb/remotedroid/tailscaled.log'
adb shell su -c 'tail -n 20 /data/adb/remotedroid/login.log'
adb shell su -c 'ip -4 addr show'
```

`session.state` tells you which half failed:

| `session.state` | Meaning |
| --- | --- |
| `failed no-binaries` | `/data/adb/remotedroid/bin` is empty — **Install / repair Tailscale**; `last install` and `install.log` say why |
| `failed no-socket` | `tailscaled` did not start; read `tailscaled.log` |
| `failed no-address` | The node needs a sign-in — **Sign in to Tailscale**, then wake again |
| `failed no-tun` | The kernel has no `/dev/net/tun`; this build cannot host a tailnet interface |
| `failed no-usb-address` | The cable's USB role did not come out right; try an OTG adapter on the S23 |

The ellis app's own screen shows the last 25 log lines plus `session`, `last wake` and
`wake counter`, which is usually enough to tell “SMS never arrived” (counter unchanged) from
“scripts failed” (`failed`).

You do not need a file manager or `adb` to see the root folder: the app prints an `ls -l` of
`/data/adb/remotedroid` and of `/data/adb/remotedroid/bin`, then the session log, `install.log`
and the tail of `tailscaled.log` in its **Folders and logs** section. That whole section is
selectable and is included in every copy/save/share of the diagnostics.

A wake never makes the app itself hang: the receiver records the counter, starts `wake.sh` in
its own session and returns immediately, so the screen can be opened and refreshed while the
script is still working (`session` goes `waking` → `active`). If a wake ever shows
**Remote Droid isn't responding**, that build ran the script inside the SMS broadcast; the
counter was still recorded, so the phone shows `wake #N accepted` after reopening even though
the session may never have started — check `session` and `session.log` before trusting it.

`last wake` is written in plain language; it is the first thing to read:

| `last wake` says | Meaning |
| --- | --- |
| `wake #3 accepted` | The tag verified and `wake.sh` ran. |
| `wake ignored: no wake secret on this phone — pair again` | Pairing never landed on ellis, or root could not write `wake.secret`. |
| `wake ignored: tag mismatch — the two phones hold different secrets; pair again` | Both sides have a secret, but not the same one: ellis never took the S23's latest code. Re-pair (one tap) and press **Confirm tag** on the S23. |
| `wake ignored: unknown sender …1234` | The SMS came from a number that is not the owner number from §2. |
| `wake ignored: counter already used (replayed)` | An older wake text was delivered again, or the controller's counter went backwards. |

### Getting a report off ellis without a cable

Reading a log should not need a computer. The status and log text on ellis is selectable, and
under **Folders and logs** there are three buttons:

| Button | What it does |
| --- | --- |
| **Copy status and log** | Puts the status block, the two folder listings and the log tails on the clipboard, ready to paste into a message to yourself. |
| **Save status and log…** | Opens the system file picker (Documents by default) and writes `remotedroid-diagnostics-<stamp>.txt`. No storage permission is involved. |
| **Share status and log…** | Sends the same text through the share sheet — Quick Share to the S23, email to yourself, or a message. |

**New pairing offer** gets the same treatment: **Share** and **Save to file** sit next to the
copied offer text. Nothing leaves the phone unless you pick an app in the share sheet.

## 9. Optional: letting me work on ellis directly

[`DIRECT_ACCESS.md`](DIRECT_ACCESS.md) is the shortcut for when round-tripping status blocks
through chat is what is slowing a fix down: one command on a Linux box, one key line, one
approval per session, and then `adb` on the phone is in reach. Nothing in this document
depends on it.

## 10. Known gaps while testing

- **ARM only** (arm64-v8a, or armeabi-v7a/armeabi): any other ABI is refused with a clear
  message rather than installing the wrong binary. Both archives ship in the APK — about
  36 MB each, which is why the device APK is about 77 MB — and that is the entire cost of not
  downloading on the phone. A 32-bit userspace on 64-bit hardware (ellis reports
  `armeabi-v7a, armeabi`) gets the 32-bit build.
- **The controller still needs the Tailscale app on the S23** to reach a tailnet address (or use
  the USB-C cable, which needs no tunnel at all). Only ellis is freed from the app.
- The **USB-C cable path is untested**: whether two phones negotiate the host/device role on a
  plain C-to-C cable depends on the phones. The script reads the address that actually came up
  and fails loudly, but the cable itself is the variable.
- The **controller address is fixed at pairing time**, so switching between Tailscale and the
  cable means creating a new pairing offer.
- The **Tailscale app on ellis must be disconnected during a session** (see §3a).
- `files.push` still answers `UNSUPPORTED`; `network.connect`/`disconnect` are wrappers over
  the existing scripts; `hardware.usb.list` is a `/sys/bus/usb` read.
- Screen capture needs one consent tap after each boot, with the ongoing MediaProjection
  notification and the screen-cast indicator visible while it runs — per §4.2.
- `wake.sh` assumes legacy `iptables` and interfaces `wlan0` / `rmnet_data*`. If ellis uses
  `nftables` or different interface names, LAN reachability on 5555 is the symptom; send me
  `iptables -L INPUT -n` and `ip link` from ellis.
