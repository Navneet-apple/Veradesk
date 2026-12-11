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
| Screen viewing | Implemented | Android MediaProjection consent is always required |
| Touch, swipe, text, keys | Implemented | Requires root; uses allowlisted `input` commands |
| Camera stream | Implemented | Root grant for permission; user-visible camera indicators remain |
| Microphone stream | Implemented | Root grant for permission; user-visible mic indicators remain |
| Device information | Implemented | Root-only extras appear only after root is granted |
| App list | Implemented | Third-party packages |
| File list/read | Implemented | Restricted roots and 6 MB transfer cap |
| Notifications | Implemented | Requires notification-listener access |
| Clipboard | Best effort | Modern Android background-clipboard restrictions apply |
| Reboot/power/Wi-Fi/data/Bluetooth | Best effort | Implemented through allowlisted system commands |
| System/playback audio | Not implemented | Android capture restrictions make this unreliable |
| Internet/NAT traversal | Relay | Both peers dial the relay; no inbound port forwarding needed |
| Screen consent bypass | Not possible | This is an Android security boundary |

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

1. Install and open `controlled-debug.apk`.
2. Tap **Grant root** and approve the prompt in Magisk/KernelSU/APatch. This
   grants camera, microphone, notification and media-read permissions and
   enables the notification listener. Android may still show camera/microphone privacy
   indicators.
3. Tap **Authorize screen sharing** and accept the Android consent dialog.
4. Optional: enter the relay host/port, enable **Relay**, then tap **Apply**.
5. Tap **Start service** and keep the foreground notification alive.
6. Give the host the displayed IP address, port `45871`, pairing code, and
   relay room if relay is enabled.

The screen consent is intentionally requested by the controlled user. Android
does not provide a root-safe way for another app to silently approve
MediaProjection.

### Host device

1. Install and open `host-debug.apk`.
2. Enter the controlled device's IP and port, or tap **Discover on Wi-Fi**.
3. Enter the pairing code shown on the controlled device.
4. For different networks, enable **Connect through relay**, then enter the
   relay host/port, room and the same pairing code.
5. Tap **Connect**.

The first successful connection pins the controlled device identity. If the
controlled app is reinstalled, its identity changes; use **Forget pinned
identity** on the host before reconnecting.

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
- **System audio removed from v1.** Android restricts playback capture and
  routes it inconsistently. Microphone audio is implemented; internal audio is
  documented as unsupported rather than pretending it works.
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
