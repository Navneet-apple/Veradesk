# Capabilities

## Host commands

| Command | Event / media | Permission or dependency |
| --- | --- | --- |
| `screen_start` | `VIDEO` H.264 frames, or `SCREEN` JPEG fallback + `SYSTEM_AUDIO` | Root capture daemon on rooted devices; otherwise MediaProjection consent |
| `screen_compat` | status | Root daemon; forces the always-available `screencap` pipeline |
| `screen_config` | status | Same permission as `screen_start`; applies live FPS, bitrate and capture scale |
| `screen_stop` | status | — |
| `screen_audio_start` | `SYSTEM_AUDIO` PCM frames | Root daemon (REMOTE_SUBMIX) or MediaProjection + `RECORD_AUDIO` |
| `screen_audio_stop` | status | — |
| `camera_start` | `CAMERA` JPEG frames | Root or automatic grant for `CAMERA`; FGS camera type |
| `camera_stop` | status | — |
| `mic_start` | `AUDIO` PCM frames | Root or automatic grant for `RECORD_AUDIO`; FGS microphone type |
| `mic_stop` | status | — |
| `input_tap` | status on failure | Root |
| `input_swipe` | status on failure | Root |
| `input_text` | status on failure | Root; printable ASCII, spaces become `%s` |
| `input_key` | status on failure | Root; numeric key code |
| `info_get` | `info` JSON | Root only for thermal/service extras |
| `apps_get` | `apps` JSON | Root or package manager |
| `files_list` | `file_list` JSON | Root for system roots; allowed roots only |
| `file_get` | `file_data` JSON | Root; 6 MB cap |
| `notifications_get` | `notifications` JSON | Notification-listener access |
| `clipboard_get` | `clipboard` JSON | Direct read if focused, root fallback |
| `clipboard_set` | `clipboard` JSON | Root `cmd clipboard set` fallback |
| `system` | status | Root; fixed action allowlist |
| `terminal_open` | `terminal` started/error | Terminal capability and remote-terminal setting enabled on the controlled device |
| `terminal_input` | `terminal` data | Same as `terminal_open`; UTF-8 bytes, base64 on the wire |
| `terminal_resize` | — | Same as `terminal_open`; recorded, pipes have no PTY |
| `terminal_close` | status | — |
| `ping` | `pong` | — |
| `disconnect` | closes session | — |

## Controlled setup

- **Grant Everything Permanently** requests runtime permissions, runs the root
  grants below when a root manager is present, enables the notification
  listener, installs the boot autostart script, starts the agent and waits for
  the privileged capture daemon. On non-root devices the screen-capture prompt
  is opened instead.
- **Grant all permissions** runs `pm grant`, `appops set` and
  `cmd notification allow_listener`. It does not grant MediaProjection.
- **Allow screen sharing** (non-root only) opens Android's mandatory system
  confirmation. The resulting MediaProjection token lasts for the life of the
  foreground service. Rooted devices use the daemon and skip this prompt.
- **Try Manual Setup** (Permissions tab) steps through the runtime permission
  prompts, notification access, overlay access, battery optimization, and screen
  consent one at a time for devices without root.
- **Start agent** starts the foreground service and LAN listener.
- **Stop everything** removes the notification and releases capture.
- **Copy connection invite** packs the LAN address, port, code and relay
  settings into a `VD1:` ticket that the host can paste in one tap.
- **New code** rotates the pairing code; existing identity pins remain.
- **Forget remembered helpers** clears pins, code and relay room.
- **Relay** makes the controlled app dial out to the relay while idle.
- **Remote terminal** is opt-in and off by default. **Allow root shell** is a
  second switch and only takes effect when root access is authorized.

## Android restrictions

### Screen

On rooted devices the capture daemon runs as a privileged `app_process` helper
and uses a secure virtual display. It prefers an H.264 `MediaCodec` encoder and
automatically falls back to `screencap` when a ROM does not mirror frames into
the virtual display. Because the daemon survives the app process and is
restarted by the boot script and service watchdog, screen access continues
after a screen lock or reboot. The foreground notification stays visible and
the `screen` capability can be revoked on the controlled device.

On non-root devices MediaProjection consent is mandatory on every Android
version that supports it. Android 14 requires a fresh consent at service start
and requires the MediaProjection foreground-service type before capture. The
service uses the token for one virtual display and does not re-prompt while it
is alive.

### Camera and microphone

Root can grant the runtime permissions, but the app still declares and uses the
`camera` and `microphone` foreground-service types. Android shows privacy
indicators, and OEM battery policies may stop capture when the screen is off.
Starting capture requires the app to be in a valid foreground state.

### Notifications

Reading notifications requires the user to enable notification access, either
through Settings or the root command. Some apps use sensitive notification
content that Android hides. Only posted notification title/text is captured;
the listener keeps the last 100 entries in memory.

### Clipboard

Android 10+ restricts background clipboard reads. The app tries the direct
clipboard API, then a root `cmd clipboard set/get` fallback. This is
best-effort and OEM-dependent. Clipboard content is only returned to a paired,
authenticated host.

### Files

The controlled app intentionally does not expose arbitrary storage. It lists
and reads under `/sdcard`, `/storage/emulated`, `/data/media` and
`/data/local/tmp`. A file is downloaded through one JSON event capped at 6 MB.
Binary data is base64-encoded.

### System actions

Supported names: `reboot`, `shutdown`, `wifi_on`, `wifi_off`, `bt_on`, `bt_off`,
`volume_up`, `volume_down`. They map to fixed `svc`, `cmd` and `input`
commands. Success depends on root, Android version and OEM policy. Reboot and
shutdown are best-effort and return after the command is accepted.

### Input

Taps and swipes use `input tap` and `input swipe` with integer coordinates.
Text uses `input text`; only printable ASCII is reliable, spaces are encoded as
`%s`, and other characters become `?`. Key events use numeric Android key
codes. This requires a persistent local `su` shell; it is not a network shell.

### Audio

Microphone audio is 16 kHz mono 16-bit PCM and is sent only when the host
starts the microphone. System/playback audio is captured separately with
`AudioPlaybackCaptureConfiguration` while screen streaming is active, so the
screen viewer hears media audio rather than the microphone. Playback capture is
best effort: apps that opt out stay silent, and some OEMs route audio
differently. Both streams use the same encrypted TCP channel as screen/camera
data.

### Terminal

The remote terminal is a separate opt-in capability and is disabled by default.
The host can only open it while the session is connected and the controlled user
has enabled **Remote terminal** on the dashboard. By default the shell runs as
the Veradesk app user (`/system/bin/sh`); **Allow root shell** switches to
`su -c` and is only honored when root access is already authorized. There is no
PTY, so prompts and line editing depend on the shell; the host provides Enter,
Tab, Esc, Ctrl-C, Ctrl-D and arrow-key buttons, and renders output in a
monospace panel. Closing the session or the terminal kills the shell process.

## Not implemented

- Silent/automatic MediaProjection approval without root.
- Input method/text injection for arbitrary Unicode.
- Screen rotation-aware virtual display recreation.
- Camera JPEG orientation correction; some devices produce rotated or mirrored frames.
- Multi-touch or fling/gesture recognition; only tap and single swipe are sent.
- NAT traversal without a relay.
- Multi-session support.
- File write/upload/delete.
