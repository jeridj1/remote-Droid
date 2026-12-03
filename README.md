# Remote Droid

Remote Droid is a two-app, owner-controlled remote administration project for a rooted Motorola Moto G Pure ("ellis") and an authorized Android controller (the user's S23 Ultra).

## Current target device

- Device: Motorola Moto G Pure
- Codename: `ellis`
- Build fingerprint family: `motorola/ellis_t/ellis`
- Android: 12
- Build: `S3RHS32.20-42-10-4-2-15-2-4`
- Active slot: `_b`
- Root: Magisk 31.1
- Root installation: patched stock `boot.img`, flashed to `boot_b`

## Design priorities

- The Moto G Pure remains a normal, usable phone with its SIM, calls, and SMS working.
- Remote access is activated only when requested by the owner.
- No permanent always-on internet tunnel; use Tailscale on demand.
- No ngrok, hosted relay, home server, or paid remote-control service.
- No automatic reboot/restart behavior.
- No second Android user/profile and no added lock-screen passcode.
- The physical display must not be woken merely to perform ordinary remote administration.
- Pair the controller out-of-band and authenticate it using explicitly authorized public keys.
- Keep the system modular so networking, shell/ADB, app management, file transfer, device status, and hardware/USB-OTG functions can be enabled independently.
- Camera, microphone, and screen-capture functions must use Android's supported permission/consent flows and visible system indicators/notifications. No bypassing or suppressing those protections.

## Repository layout

Three modules:

- `core/`: plain Kotlin/JVM library. Wake-SMS verification, pairing, signed command
  envelopes, replay guard and the session state machine. No Android APIs, fully unit-tested.
- `device/`: the companion app installed on the rooted Moto G Pure. Receives the wake SMS,
  authorizes the controller, and runs the root session scripts.
- `controller/`: the owner-operated controller app for the S23 Ultra. Pairing, the signed
  wake message, connection status and the action dashboard.

Root-specific operations belong in a small, auditable device-side service. Network transport and command authorization must be separate from privileged command execution.

## Build

```sh
# Gradle 8.9+, JDK 17, Android SDK with platform 35 and build-tools 35.0.0
gradle :core:test :device:assembleDebug :controller:assembleDebug
```

Debug APKs land in `device/build/outputs/apk/debug/` and `controller/build/outputs/apk/debug/`.

## Status

Shared authentication, wake, session and command logic is implemented and unit-tested, and
the controller talks to ellis over the session's authenticated ADB port: signed envelope in,
`RD-RESP-1` answer out. Both apps build. Nothing has been installed or exercised on either
phone yet.

Provisioning is in the app, not in a terminal: the ellis setup screen installs the root
scripts, installs Tailscale's official static binaries from the copy bundled inside the APK
(verified against a pinned SHA-256, no download and no Tailscale app on the phone), does the
one-time tailnet sign-in, and can bring the session up over a USB-C cable instead of Tailscale.

```sh
gradle :core:test                       # 89 tests
gradle :controller:testDebugUnitTest    # 20 tests (ADB transport included)
```

Read [`docs/IMPLEMENTATION_STATUS.md`](docs/IMPLEMENTATION_STATUS.md) for the session flow,
the security model, the owner's four platform decisions, and the checks that need a real
phone (root scripts, the `app_process` verifier, ADB interface binding, capture).

Ready to try it on the phones? [`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md) has the APK
locations (including the GitHub Actions artifact), the provisioning order on ellis, pairing,
the one-time ADB authorization prompt, and the on-device test list.

When a fix needs more than status blocks read back through chat,
[`docs/DIRECT_ACCESS.md`](docs/DIRECT_ACCESS.md) puts the phone's `adb` in the assistant's reach
through a Linux box on the same tailnet, opened and closed per session.
