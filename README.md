# Veradesk

Veradesk is a consent-based Android-to-Android remote support tool. It has two
apps:

- **Veradesk Host** (`dev.veradesk.host`) — the device being used to view and control.
- **Veradesk Controlled** (`dev.veradesk.controlled`) — the device being controlled.

Sessions are end-to-end encrypted. The optional relay only matches peers and
forwards encrypted bytes. Root integration is for explicit setup steps and
allowlisted system operations, not for a remote root shell.

## Status

| Area | State | Notes |
| --- | --- | --- |
| Screen viewing | Implemented | Fullscreen host viewer with minimize/PiP and live quality/FPS/bitrate/scale controls plus a stats overlay; rooted devices use the persistent root capture daemon (H.264 with automatic screencap fallback), non-root devices use one MediaProjection consent per service session |
| Remote terminal | Opt-in | Disabled by default on the controlled device; app-user shell, with a separate root-shell switch, opened per session from the host HUD |
| System/playback audio | Implemented | Captured with the screen stream via Android playback capture (best effort) |
| Touch, swipe, text, keys | Implemented | Requires root; uses allowlisted `input` commands |
| Camera stream | Implemented | Fullscreen viewer with in-view camera controls; user-visible indicators remain |
| Microphone stream | Implemented | Fullscreen live waveform; user-visible mic indicators remain |
| Device information | Implemented | Root-only extras appear only after root is granted |
| App list | Implemented | Third-party packages |
| File list/read | Implemented | Restricted roots and 6 MB transfer cap |
| Notifications | Implemented | Requires notification-listener access |
| Clipboard | Best effort | Modern Android background-clipboard restrictions apply |
| Reboot/power/Wi-Fi/data/Bluetooth | Best effort | Implemented through allowlisted system commands |
| Internet/NAT traversal | Relay | Both peers dial the relay; no inbound port forwarding needed |
| Screen consent bypass | Root only | On a rooted device the privileged daemon captures without a per-session dialog; non-root devices still require Android's visible confirmation |
| Persistent access | Root only | The one-tap grant installs `/data/adb/service.d/veradesk_boot.sh`; the agent and daemon are restarted after boot and kept alive by a watchdog |

## Requirements

- Android 10 (API 29) or newer.
- Root manager: Magisk, KernelSU, KernelSU Next, or APatch for privileged setup.
- JDK 17 and Android SDK 34 to build.
- Node.js 18+ only if self-hosting the relay.

## Build

Open the repository in Android Studio and run the `host` or `controlled`
configuration, or build from a terminal:

```bash
./gradlew :host:assembleDebug :controlled:assembleDebug
```

Outputs:

```text
host/build/outputs/apk/debug/host-debug.apk
controlled/build/outputs/apk/debug/controlled-debug.apk
```

The debug APKs are signed with the local debug key and install on any device.
Release builds should use your own signing key. See
[`docs/BUILDING.md`](docs/BUILDING.md), including the ARM64/AAPT2 workaround used
in the current development environment.

## Quick start

### Controlled device

1. Install and open `controlled-debug.apk`. The app requests camera,
   microphone and notification permissions automatically. If a root manager is
   present it also grants them in one step and enables notification access.
2. On the first screen tap **Grant Everything Permanently** and approve the
   one-time root prompt. Veradesk grants the remaining permissions, starts the
   privileged capture daemon, and installs the boot autostart script so the
   agent and screen capture come back after a lock or reboot.
3. If the device is not rooted, accept Android's screen-capture confirmation
   instead. This is the only system dialog Android allows for non-root capture
   and it lasts for the current service session.
4. Share the **Device ID** shown in the dashboard (or on the setup screen) and
   the **password** printed under it. The ID is stable; the password can be
   rotated at any time. You can also tap **Copy Invite** to send a LAN/relay
   ticket instead.

On rooted devices screen capture does not use MediaProjection, so no per-session
screen dialog appears. The ongoing foreground notification stays visible and
screen access can be revoked at any time. If a ROM rejects the virtual display,
the daemon automatically uses `screencap`; the host can also tap **Compat** to
force that pipeline.

### Host device

1. Install and open `host-debug.apk`.
2. Enter the controlled device's **Remote ID** and tap **Connect**. On the first
   connection the app asks for the device password, then connects through the
   relay automatically from any network.
3. On the same Wi-Fi you can instead tap **Search** under Nearby devices, or
   **Paste invite** / **Scan QR** for a one-tap LAN or relay ticket.
4. If no relay is built into the app, open **Advanced · Connect by address**
   once, set the relay host/port, and future ID connections reuse it.

The first successful connection pins the controlled device identity. If the
controlled app is reinstalled, its identity changes; use **Forget pinned
device identity** on the host before reconnecting.

## Relay

Run a relay on any host reachable by both devices:

```bash
VDRELAY_PORT=45870 node relay/server.js
```

### One-ID (anywhere) setup

The controlled device's **Device ID** is also its relay room, so no separate
directory service is needed. Point both APKs at the same relay at build time:

```bash
VERADESK_RELAY_HOST=relay.example.com VERADESK_RELAY_PORT=45870 \
  ./gradlew :host:assembleDebug :controlled:assembleDebug
```

or set `veradeskRelayHost` / `veradeskRelayPort` in `gradle.properties`. The
controlled app then keeps an outbound relay connection while it runs, and a host
can connect with just the ID plus the password from anywhere. Without a built-in
relay, set the relay host once in the controlled setup wizard and once in the
host's Advanced section.

The relay is stateless and does not need TLS: Veradesk's ECDH/AES-GCM channel is
end-to-end encrypted inside the relayed stream. It only learns ephemeral
connection metadata, room names and timing. See
[`relay/README.md`](relay/README.md).

## Security in one paragraph

Peers perform an ephemeral ECDH P-256 handshake, derive directional AES-256-GCM
keys with HKDF-SHA256, bind the handshake transcript to the pairing code, and
confirm with HMAC-SHA256. Every frame is authenticated with a per-direction
sequence number. The long-term identity key is pinned on first use. The relay
can forward bytes but cannot decrypt them. The controlled app enforces rate
limits, a fixed command allowlist, restricted file roots and a 6 MB file cap.
See [`docs/SECURITY.md`](docs/SECURITY.md) for the threat model.

## Design decisions and changes from the original plan

- **Kotlin app layer, isolated protocol core.** A pure-Rust Android app was
  replaced with Kotlin UI/services and a `:core` module containing crypto,
  framing and protocol. This keeps the Android integration reliable while
  leaving a clean boundary for a future Rust core.
- **Custom secure channel instead of WebRTC.** WebRTC would add a large native
  dependency and ICE/TURN complexity here. The current design uses TCP directly
  on a LAN or through the relay. It is fully end-to-end encrypted and much
  easier to audit. The tradeoff is no UDP media transport and no built-in
  jitter buffer; audio is raw PCM over the encrypted channel.
- **Root capture is opt-in and visible.** On a rooted device the daemon runs as
  a privileged helper (`app_process` via `su`) and mirrors the display itself,
  so MediaProjection is not involved and a per-session dialog is not needed.
  The controlled device still shows the ongoing foreground notification and the
  screen capability can be disabled at any time. Non-root devices keep using
  Android's mandatory MediaProjection confirmation.
- **Persistent, self-healing capture.** The one-tap grant installs a
  `/data/adb/service.d` boot script and a boot receiver. A watchdog reconnects
  the daemon after a lock cycle, an app-process reclaim or a reboot. If a ROM
  accepts a virtual display but never mirrors frames, the daemon automatically
  falls back to `screencap`; the host can also request compatibility capture.
- **Root for setup, not for a shell.** Camera/microphone permissions and
  notification-listener access can be granted with `su`, but Android 14
  foreground-service types, privacy indicators and boot restrictions still
  apply. Remote commands are allowlisted; there is no arbitrary remote `sh`.
- **System audio is best effort.** Screen streaming captures device playback
  with Android's `AudioPlaybackCaptureConfiguration`. Apps that opt out of
  playback capture stay silent, and some OEMs route audio differently. Audio is
  carried separately from the microphone stream, so the screen viewer never
  accidentally turns on the microphone.
- **Files are deliberately limited.** The controlled bridge only reads under
  `/sdcard`, `/storage/emulated`, `/data/media` and `/data/local/tmp`, with a
  6 MB cap per transfer. This avoids turning the app into a general filesystem
  exfiltration tool.

## Documentation

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — modules and session flow.
- [`docs/SECURITY.md`](docs/SECURITY.md) — crypto, trust model, limitations.
- [`docs/CAPABILITIES.md`](docs/CAPABILITIES.md) — commands, permissions, caveats.
- [`docs/BUILDING.md`](docs/BUILDING.md) — Android Studio, CLI, ARM64 toolchain.
- [`relay/README.md`](relay/README.md) — relay deployment and protocol.

## Legal and ethical use

Use Veradesk only on devices you own or are explicitly authorized to support.
The controlled device shows a foreground notification while the service runs,
and screen sharing requires on-device consent. Do not modify the app to hide
these indicators or to capture another person's device without permission.
