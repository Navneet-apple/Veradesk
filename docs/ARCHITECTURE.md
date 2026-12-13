# Architecture

## Modules

| Module | Package | Responsibility |
| --- | --- | --- |
| `:core` | `dev.veradesk.core` | Identity, pairing, crypto, secure channel, framing, discovery, relay client, shared constants |
| `:host` | `dev.veradesk.host` | Invite/discovery UI, fullscreen screen/camera/mic viewers, mini player, gesture mapping, audio playback, session controls |
| `:controlled` | `dev.veradesk.controlled` | Foreground service, automatic permission bootstrap, screen/camera/mic/system-audio capture, input injection, files, notifications, clipboard, system actions |
| `relay` | Node.js | Stateless room matcher and encrypted byte pipe |

The apps do not share a process. They share only the wire protocol in `:core`.

## Session flow

```text
Host                         Relay (optional)                Controlled
 |                                |                             |
 |-- TCP connect (LAN or relay) --------------------------------->|
 |<------------------------- TCP accepted ------------------------|
 |                                                                |
 |==== SecureChannel handshake (ECDH P-256 + HKDF + AES-GCM) =====|
 |     pairing code binds transcript, identity keys are pinned    |
 |                                                                |
 |-- {"kind":"cmd","name":"info_get"} --------------------------->|
 |<- {"kind":"evt","name":"info", ...} ---------------------------|
 |-- screen_start ----------------------------------------------->|
 |<- SCREEN frames (JPEG + native display size) ------------------|
 |-- input_tap / input_swipe / input_text ----------------------->|
 |<- CAMERA frames, AUDIO/SYSTEM_AUDIO frames, status/error events-|
 |-- disconnect (or socket close) ------------------------------->|
```

For relay mode both apps dial the relay. The controlled app reconnects to the
relay while the service is running and no session is active. The relay room is
the controlled device's stable nine-digit **Device ID**, so a host needs only
that ID plus the password; it does not need the LAN address. Build-time
`VERADESK_RELAY_HOST` / `VERADESK_RELAY_PORT` values (or the manual relay fields)
determine which relay both apps join.

## Core protocol

### Handshake

1. Both sides generate an ephemeral EC P-256 key pair and send a hello:
   magic, role, device id, name, identity public key, ephemeral public key and
   a 32-byte nonce.
2. Both compute a transcript hash over the ordered host hello, controlled hello
   and the pairing code.
3. Both derive a shared secret from the ephemeral keys and expand it with
   HKDF-SHA256 into host-to-controlled, controlled-to-host and confirmation
   keys.
4. Each side sends an HMAC confirmation, verifies the peer's confirmation, and
   pins the peer's long-term identity fingerprint.

After the handshake, every frame is `length | 12-byte IV | AES-256-GCM`.
The AES-GCM AAD is the per-direction sequence number, preventing reordering and
replay within a session.

### Messages

JSON envelopes carry commands, events and errors:

```json
{"kind":"cmd","name":"input_tap","data":{"x":540,"y":1200}}
{"kind":"evt","name":"status","data":{"message":"Screen streaming started"}}
{"kind":"err","name":"error","data":{"message":"..."}}
```

Binary frames carry screen, camera and audio payloads; their metadata is
encoded in the payload header rather than JSON to avoid per-frame JSON cost.

## Controlled service

- `ControlService` is a foreground service with `mediaProjection`, `camera`,
  `microphone` and `dataSync` types. The type is upgraded when capture starts.
- A LAN `ServerSocket` listens on `45871`; NSD advertises `_veradesk._tcp`.
- The relay loop dials out when relay mode is enabled, which works behind NAT.
- `sessionActive` ensures only one session at a time.
- Handshake failures are rate limited: 8 failures in 5 minutes lock new
  sessions for 60 seconds.
- Capture objects live only while the service is alive. Screen consent is
  requested by the activity and passed to the service as a MediaProjection
  token.

### Capture and control

- `ScreenStreamer` creates one `VirtualDisplay` from the authorized projection
  and encodes downscaled frames as JPEG.
- `CameraStreamer` uses Camera2 with a JPEG `ImageReader`; the requested camera
  facing falls back to the first available camera.
- `MicStreamer` reads 16 kHz mono PCM and sends `AUDIO` frames.
- `SystemAudioStreamer` captures media/game playback from the active
  MediaProjection and sends `SYSTEM_AUDIO` frames alongside the screen.
- `TerminalSession` runs `/system/bin/sh` as the app user, or `su -c` when the
  controlled user enables the separate root-shell switch. It is a consented
  per-session process with no PTY and is killed when the session or terminal
  closes.
- `InputInjector` keeps a local `su` shell open for allowlisted `input`
  commands. Coordinates and key codes are integers; text is sanitized.
- `FileBridge`, `DeviceInfoProvider`, `ClipboardBridge` and `SystemActions`
  wrap allowlisted root commands. They never accept a raw shell string from
  the network.

## Host

- `HostClient` performs connection, handshake, command sending, frame decoding
  and event dispatch on a background thread.
- `RemoteScreenView` letterboxes the latest frame and maps taps/swipes back to
  the controlled device's native pixel coordinates.
- `AudioPlayer` plays PCM through `AudioTrack`; microphone and system audio use
  separate players so they can be muted independently.
- `MicWaveView` renders a live amplitude waveform for microphone frames.
- `SessionActivity` exposes screen, mic, camera, text, key, files, clipboard,
  notifications, device info, app list, terminal and system actions. The HUD
  adds live stream settings (quality, FPS, bitrate, capture scale), a stats
  overlay (FPS, throughput, RTT, capture mode, resolution) and a terminal panel.
  Screen and camera open fullscreen with minimize, a floating mini player and
  Picture-in-Picture when the host leaves the app.
- `HostClient` tries the direct LAN transport and automatically falls back to
  the relay when both relay settings and local network attempts are available.
  A `ping`/`pong` loop measures round-trip time for the stats overlay.

## Failure behavior

- A wrong pairing code fails the confirmation step and counts as a failed
  attempt on the controlled side.
- A changed controlled identity fails pin verification; the host must clear
  the pinned identity to reconnect.
- MediaProjection tokens do not survive a service restart. The controlled user
  must authorize screen sharing again.
- Relay connections are retried with a delay. LAN and relay transports use the
  same secure channel.
- The host resets screen state when an error mentions screen capture or
  consent, so the UI does not remain stuck in the "on" state.
