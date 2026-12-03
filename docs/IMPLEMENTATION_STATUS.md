# Architecture, status and decisions

## 1. What exists now

| Module | Platform | State |
| --- | --- | --- |
| `core` | plain Kotlin/JVM, no Android APIs | Built, 86 unit tests passing |
| `controller` | Android app for the S23 Ultra | 20 JVM unit tests passing (ADB transport included), APK builds |
| `device` | Android app for ellis (`minSdk 31`, `targetSdk 32`) | APK builds, includes the screen and camera capture services; not yet run on the phone |

`core` is a plain JVM library so the security-critical logic can be tested without an
emulator. Both apps depend on it; nothing in it touches `android.*`.

Verification actually performed in this environment:

- `gradle :core:test` — 86 tests: crypto, envelope signing, authorization, replay, argument
  contracts, command runner, response codec, pairing, wake-SMS, session lifecycle, and the
  Tailscale tar.gz reader (extraction, caps, truncation, SHA-256).
- `gradle :controller:testDebugUnitTest` — 20 tests: ADB packet layout and checksums, the
  ADB RSA public-key struct (`n0inv`, `rr`, limb order), host-key token signatures, a full
  handshake and one shell command against a stand-in `adbd` on loopback, and the command
  builder / response parser.
- `gradle :device:assembleDebug :controller:assembleDebug` — both APKs produced.
- **Not performed:** installing on either phone, `su`, root scripts, Tailscale binaries, SMS
  delivery, real ADB reachability, `app_process` loading the APK as root, or any capture
  (MediaProjection consent, screen frames, camera frames). There is no device or emulator
  here, so no on-device claim below is tested.

## 2. How a session works

1. ellis sits asleep. No tunnel, no service, no notification, no listening socket.
2. The S23 sends one SMS from the owner's number:
   `RD-WAKE-1 <counter> <tag>`, where
   `tag = base32(HMAC-SHA256(wakeSecret, "RD-WAKE-1|<ownerE164>|<counter>"))[0..16]`.
3. `SmsWakeReceiver` checks, in order: wake prefix, originating number is the owner's, counter
   strictly greater than the last accepted one (and not absurdly far ahead), tag matches in
   constant time. The message body never supplies the sender.
4. Only an authenticated message triggers work. Every ordinary text message is untouched.
5. ellis runs `wake.sh` once through Magisk `su`: `tailscaled` up with a baked-in auth key,
   bounded wait for a tailnet address, `adbd` on 5555 for `tailscale0` only with explicit
   `iptables` drops on `wlan0` / `rmnet_*`, then the script exits.
6. Every action the owner taps on the S23 is a signed envelope sent over that ADB port:
   `su -c 'sh /data/adb/remotedroid/run-command.sh <base64 envelope>'`. The script stores the
   envelope and starts a short-lived root process that verifies the signature, then runs one
   allowlisted operation and prints a `RD-RESP-1` block.
7. `session-stop.sh` reverses step 5 exactly: ADB back to USB-only, tunnel down, firewall
   rules removed. Nothing reboots, nothing restarts. The controller reaches it by long-pressing
   the status chip.

The session is a root process tree plus one authenticated port, not an Android service. A
foreground service would need a permanent notification; a background service would be killed
by the platform and would tempt an auto-restart. Both are ruled out by the brief.

## 3. Security model

- **Two identities, deliberately separate.**
  - The *command* identity is a P-256 key in the S23's Android Keystore; the private half is
    not exportable. ellis stores exactly one authorized public key.
  - The *transport* identity is an RSA-2048 ADB host key in the controller's private storage.
    ADB requires SHA-1 token signatures, which Keystore does not reliably permit. Holding it
    only lets a machine talk to `adbd`; it authorizes no operation.
- **Authorization**: every command is a signed, versioned envelope over the protocol version,
  request ID, session ID, signer fingerprint, issue/expiry, operation and arguments. Moving a
  command to another session, another signer, or editing an argument breaks the signature.
- **Arguments**: `OperationArguments` pins each operation's argument set. Unknown names,
  missing required values, non-package `apps.stop` targets, relative paths, `..` and paths
  outside shared storage / the root directory are refused before anything runs.
- **Replay**: request IDs are single-use. The device runner is one process per command, so it
  persists accepted IDs in `replay.log` (root-owned, 0600, last 512). If that file cannot be
  written the command is refused rather than accepted unrecorded. The wake counter must also
  advance monotonically, so a captured SMS cannot be reused.
- **Operations**: a fixed verb list. There is no "run this shell string" operation anywhere;
  paths and package names are validated and then single-quoted for the shell.
- **Fail closed**: a rejection is always answered (`DENIED` / `ERROR` / `UNSUPPORTED`) so the
  controller can tell "refused" from "no answer". On link loss the session is `FAILED`, the
  session ID is cleared and nothing is queued.
- **Out-of-band pairing only**: the offer (device ID, tailnet host, single-use nonce, expiry)
  and the response (controller public key + wake secret, plus the owner number in `RD-AUTH-2`)
  travel as text over USB/screen, or directly between the two apps over the local Wi-Fi while
  the owner has ellis's setup screen open. That link is a bounded UDP exchange on one port:
  ellis answers only for the five minutes its offer is alive, only with the offer it just made,
  and it stops as soon as it pairs or the screen goes away — it is not a service, a daemon or
  an always-on listener, and it adds no static pre-shared key. Re-sending the same response is
  accepted (re-importing the identical code is a no-op); a different response for an offer that
  was already used is refused. The controller keeps one wake secret per device, so retrying
  pairing cannot change the wake tag. Pairing also mirrors the active key record into
  `/data/adb/remotedroid/controller.active` (0600) because the verifier runs outside the app
  sandbox.

## 4. The four platform constraints — owner decisions

All four were reviewed and decided on 28 November 2026. They are now implementation
constraints rather than open questions.

### 4.1 Wake SMS visibility — decided: keep it as built

Remote Droid will **not** seek the default-SMS role on ellis. The authenticated wake text
stays in the family's normal message thread and the owner deletes it. `SmsWakeReceiver` still
calls `abortBroadcast()` on the `SMS_DELIVER` path purely as a no-op safety, and every
ordinary message continues to arrive untouched. Consequence accepted: a wake leaves one line
of `RD-WAKE-1 …` in the thread.

### 4.2 Camera and screen share — decided: use the supported flows, accept the indicators

Capture is to be built with `MediaProjection` and the camera APIs as they are:

- one on-device consent tap per boot, at a moment of physical presence, with the granted
  token kept for that boot;
- the mandatory ongoing MediaProjection notification and the screen-cast status indicator;
- the camera/microphone privacy indicators while capture is actually running;
- nothing suppressed, hidden or bypassed, and no attempt to defeat them.

Indicators appear **only during active capture**. Ordinary administration — network, shell,
apps, files, ADB — stays invisible as before. This supersedes the earlier reading of "nothing
visible on ellis's screen, ever": that constraint still holds for everything except capture
itself, where the platform's own consent UI and indicators are the accepted cost.

This is now built, exactly that way:

- `ScreenConsentActivity` has a translucent theme and draws nothing; it exists only so the
  system consent dialog has something to return to. `screen.start` launches it, the owner
  approves once, and `ScreenCaptureService` (a `mediaProjection` foreground service with the
  ongoing notification) keeps that grant for the rest of the boot.
- `CameraCaptureService` is a `camera` foreground service using Camera2 `TEMPLATE_STILL_CAPTURE`
  on the back camera, JPEG quality 70, no preview surface.
- Both services write `latest-*.jpg` plus a stamp file, and both are `START_NOT_STICKY`: if
  one dies it stays dead until asked again. Nothing reopens the camera or the projection on
  its own.
- Both services post a low-importance ongoing notification with the channel name
  "Remote Droid capture". The screen-cast and camera indicators are whatever Android shows;
  nothing in the app touches them.

### 4.3 ADB interface binding — deferred to on-device verification

`adbd` always binds `0.0.0.0`; there is no option to bind one interface. `wake.sh` therefore
allows 5555 on `tailscale0` and drops it on `wlan0` / `rmnet_*`. The owner will confirm the
interface names (and whether the ROM uses `nftables`) on ellis once it is set up for testing
and report back. Until then this is written code, not a verified guarantee.

### 4.4 Magisk root prompt — accepted as a one-time provisioning step

The first `su` call draws a Magisk approval dialog. During provisioning: Magisk → Superuser →
Apps → Remote Droid → allow and remember. Also grant the `shell` uid root the same way, since
the controller's commands reach ellis as `su` from `adbd`. After that, waking runs no UI.

## 5. The command transport

Built in this iteration, end to end:

```
controller                                   ellis (root)
  tile tap
    -> CommandEnvelope.signWith(keystore P-256)
    -> RemoteCommand.build()      base64 envelope
    -> AdbClient.shell()          CNXN / AUTH(RSA) / OPEN "shell:su -c '…'"
                                    -> run-command.sh
                                         store cmd.in (0600)
                                         CLASSPATH=<apk> app_process RunnerMain
                                              session.state must be "active"
                                              verify signature + replay + arguments
                                              RootExecutor: fixed commands only
                                              print RD-RESP-1 … --RD-END--
                                    <- stdout (pty, CRLF normalised)
    <- CommandResponse.decode()   -> log line + result dialog
```

Design notes worth knowing:

- One connexion per command: no keep-alive, no retry loop, no background socket.
- Old-style `shell:` rather than `shell,v2`: the only thing needed is text output, and one
  less framing layer is one less thing to get wrong on a device that cannot be reached from
  here.
- `app_process` runs the verifier as a plain root process, so no Activity, Service,
  notification or on-screen element is created for a command. **This is the main unverified
  risk**: it must be confirmed on the phone that `app_process` will load the installed APK
  from `/data/app` as root. If it will not, the fallback is a small dexed verifier under
  `/data/adb/remotedroid`, not an Android service.
- `session.close` detaches `session-stop.sh` with `setsid` before answering, because stopping
  the session tears down `adbd` — the channel the answer travels on.

## 6. Capture path

Screen and camera share one shape, because each frame is one signed command rather than a
stream:

```
controller tap "Screen"
  screen.start   -> am start …/.capture.ScreenConsentActivity   (one consent tap)
  (viewer opens, 1 frame / 1.5 s)
  screen.frame   -> am start-foreground-service … ScreenCaptureService  -a …FRAME
                    service writes latest-screen.jpg + latest-screen.stamp
                  runner polls the stamp (bounded, 4 s), base64s the JPEG, returns it
  viewer closed  -> screen.stop  -> am stop-service … ScreenCaptureService
```

- Frames live in `/storage/emulated/0/Android/data/com.jeridj1.remotedroid.device/files/frames`
  because both the app uid and the root runner can read it. Nothing else reads that directory.
- Screen frames are scaled to 540 px wide, JPEG quality 60; camera frames are the largest
  JPEG size at most 1280 px. The runner caps a frame read at 700 000 bytes.
- The stamp file is the handshake, not the mtime: the runner deletes it, asks for a frame,
  and waits for it to reappear. No loop outlives the request.
- A capture failure (no consent, camera permission missing, service not running) is written
  to `latest-*.error` and returned to the controller verbatim, so the owner sees the real
  reason instead of a blank image.

## 7. Not yet built

- **`files.push`**, `network.connect`/`disconnect` beyond the scripts already present, and
  `hardware.usb.list` beyond a `/sys/bus/usb` read.
- **Tailscale provisioning is no longer a manual step.** The CI build fetches Tailscale's
  official static releases (`1.104.7`: arm64 and 32-bit arm, each pinned by SHA-256) and
  bundles both in the device APK's assets, so the phone installs the daemon with no network at all: the app verifies the
  pinned checksum, unpacks `tailscaled` + `tailscale` with a small tar.gz reader in `core`,
  and installs them into `/data/adb/remotedroid/bin` as root. A one-time interactive sign-in
  records the tailnet address, so no auth key is required and the Tailscale *app* is not
  needed on ellis; `tailscale.authkey` is still honoured if present. A build without the
  bundled asset (a local build) falls back to downloading the identical pinned file. Both ARM
  flavours are covered — the first supported ABI picks the archive, so a 32-bit userspace on
  64-bit hardware gets the 32-bit build — and the two archives make the device APK about 78 MB.
- **Loss-of-daemon alert SMS**: not implemented, by design. A watchdog that notices a dead
  process is itself an auto-restart mechanism.

## 8. On-device checks to run before trusting this

1. `su` from the app and from `adb shell` without a prompt after Magisk provisioning.
2. `sh /data/adb/remotedroid/wake.sh 1` brings up a tailnet address and `adbd` on 5555,
   visible from the S23 over the tailnet and *not* from the LAN.
3. `sh /data/adb/remotedroid/run-command.sh <base64>` answers with an `RD-RESP-1` block —
   the `app_process` check above.
4. Ordinary SMS still arrives; the wake SMS arrives too (§4.1).
5. A replayed wake SMS does nothing; a wake from another number does nothing; a replayed
   command answers `DENIED: REPLAYED`.
6. `session-stop.sh` leaves the phone exactly as before: ADB USB-only, no tunnel, no rules.
7. The display never wakes during steps 2–6, and the transport leaves nothing in the
   notification shade.
8. `screen.start` shows the system consent dialog once; after approving, `screen.frame`
   returns a JPEG and the screen-cast indicator is visible while the service lives.
9. Closing the viewer (`screen.stop`) removes the indicator; the next `screen.start` asks for
   consent again only if the phone rebooted or the service was killed.
10. `camera.start` shows the camera indicator, `camera.frame` returns a JPEG, `camera.stop`
    turns the indicator off. If the permission was never granted, the response says so.
