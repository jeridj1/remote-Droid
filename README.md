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

The intended project has two Android applications:

- `device/`: the companion/agent installed on the rooted Moto G Pure.
- `controller/`: the owner-operated controller app for the S23 Ultra.

Root-specific operations belong in a small, auditable device-side service. Network transport and command authorization must be separate from privileged command execution.

## Status

Initial requirements and architecture captured. Implementation has not yet been built or tested on the phone.
