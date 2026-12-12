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
| Screen viewing | Implemented | Fullscreen host viewer with minimize/PiP; Android shows one system consent per session |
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
| Screen consent bypass | Not possible | Android requires a visible system confirmation; Veradesk prompts it automatically |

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
2. Follow **Step 1–3** on screen. Tap **Set everything up automatically** to
   grant permissions, start the agent and open the screen-capture prompt.
3. Accept Android's screen-capture confirmation. This is the only system
   dialog Android allows and it lasts for the current session.
4. In **Step 4**, tap **Copy connection invite** (or **Share invite…**) and send
   it to the helper. It contains the LAN address, port, pairing code and relay
   settings.

Android does not provide a root-safe way for another app to silently approve
MediaProjection, so the system confirmation always appears. Veradesk asks for
it automatically instead of hiding it behind separate setup steps.

### Host device

1. Install and open `host-debug.apk`.
2. Tap **Paste invite from clipboard** and the host fills everything in and
   connects automatically. You can also tap **Search on this Wi-Fi**, select
   the controlled device, enter the pairing code and tap **Connect**.
3. For different networks, enable **Both devices are on different networks
   (use relay)** and enter the relay host/port, room and pairing code.

The first successful connection pins the controlled device identity. If the
controlled app is reinstalled, its identity changes; use **Forget pinned
device identity** on the host before reconnecting.

## Relay

Run a relay on any host reachable by both devices:

```bash
VDRELAY_PORT=45870 node relay/server.js
```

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
- **No silent screen capture.** MediaProjection consent cannot be bypassed by
  root, including on Android 14. The controlled user must authorize screen
  sharing. Root is used to reduce other permission prompts, not to defeat this
  boundary.
- **Root for setup, not for a shell.** Camera/microphone permissions and
  notification-listener access can be granted with `su`, but Android 14
  foreground-service types, privacy indicators and screen consent still apply.
  Remote commands are allowlisted; there is no arbitrary remote `sh`.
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
