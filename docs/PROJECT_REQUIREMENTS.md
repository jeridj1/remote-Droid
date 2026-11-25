# Project requirements and implementation plan

## 1. Agreed behavior

### Device identity
Target is the user's Motorola Moto G Pure, codename `ellis`, Android 12, build `S3RHS32.20-42-10-4-2-15-2-4`, active slot `_b`, rooted with Magisk 31.1 by patching the stock boot image and flashing it to `boot_b`.

### Two-app arrangement
1. Device companion on ellis.
2. Controller app on the user's S23 Ultra.

The Moto remains a normal phone. SIM, calls, and ordinary SMS operation must continue working.

### Activation and networking
- Remote access is on-demand, not a permanent always-on connection.
- Tailscale is the preferred private network path and should connect only when the owner activates a session.
- Pair the controller out-of-band. Trust explicitly authorized controller public keys; reject unknown peers.
- No ngrok, WireGuard deployment, home server, hosted relay, or paid remote-control service.
- No automatic reboot/restart behavior.
- No second Android profile and no new ellis lock-screen passcode.
- The earlier SMS-trigger idea is a proposed activation mechanism, not yet proven on this Android build. Preserve normal SMS delivery; do not silently consume or discard ordinary messages. Implement only an explicit, authenticated trigger with sender allowlisting and replay protection if the Android messaging behavior permits it.

## 2. Feature modules

### Phase A: safe foundation
- Device identity and capability report.
- Pairing and key management.
- On-demand Tailscale status/connect/disconnect integration.
- Authenticated command channel.
- Audit log and session indicator/notification.
- Battery, charging, network, storage, and uptime status.

### Phase B: remote administration
- Explicitly authorized shell commands through a constrained root helper.
- App inventory, install/update/uninstall workflows with confirmation for destructive actions.
- File transfer and file management with explicit path scopes and confirmation before deletion.
- Remote ADB/TCP enablement only inside the authenticated private session; shut it down when the session ends.
- USB-OTG device discovery and supported hardware workflows, subject to Android host-mode and driver support.

### Phase C: display and media
- Remote screen viewing/control only through Android-supported capture and consent mechanisms.
- The physical display must not be awakened merely to perform ordinary remote administration.
- Screen capture must follow Android's MediaProjection consent and ongoing notification requirements.
- Camera and microphone access must follow Android permission and foreground-service requirements, with system privacy indicators and an ongoing session notification.
- Do not implement hidden capture, indicator suppression, or bypasses of Android privacy protections. If Android requires an on-device consent step, that step remains required.

## 3. Architecture

- `device/`: Android companion app and a narrowly scoped root helper.
- `controller/`: Android controller app for the authorized S23 Ultra.
- A shared protocol module defines versioned messages, capability negotiation, request IDs, expiry, and error responses.
- Tailscale provides private reachability; application-layer mutual authentication remains mandatory.
- Privileged actions are exposed as named operations, not an unrestricted unauthenticated shell endpoint.
- Each feature is independently switchable.
- Network loss must fail closed. No queued privileged commands should execute later without a fresh authenticated session.

## 4. Engineering constraints and tests

- First build against the exact Android 12 target before considering any downgrade or ROM change.
- Do not flash boot, recovery, or other partitions as part of normal app installation.
- Verify active slot and root state before any device-side setup; never assume slot state remains unchanged.
- Test that ordinary remote administration does not wake the display.
- Test Tailscale activation/deactivation, pairing rejection, replay rejection, and behavior after network loss.
- Test that ordinary incoming SMS still arrives normally.
- Test app-management and file operations with explicit confirmation paths.
- Test screen/camera/microphone behavior against the stock Android 12 privacy and consent requirements.

## 5. Open technical questions

- Whether this exact Motorola firmware allows a reliable on-demand Tailscale service lifecycle without a persistent tunnel.
- Whether a privileged helper can expose the required device-management operations without destabilizing the stock ROM.
- Whether remote ADB can be enabled and bound only to the private Tailscale interface on this build.
- Whether USB-OTG hardware access is practical for the intended Arduino/ST-Link workflows.
- Whether screen capture can be established without waking the physical panel while still honoring Android's consent flow. This must be tested; do not assume root bypasses MediaProjection requirements.
