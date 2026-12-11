# Capabilities

## Host commands

| Command | Event / media | Permission or dependency |
| --- | --- | --- |
| `screen_start` | `SCREEN` JPEG frames | Controlled user MediaProjection consent |
| `screen_stop` | status | — |
| `camera_start` | `CAMERA` JPEG frames | Root grant for `CAMERA`; FGS camera type |
| `camera_stop` | status | — |
| `mic_start` | `AUDIO` PCM frames | Root grant for `RECORD_AUDIO`; FGS microphone type |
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
| `ping` | `pong` | — |
| `disconnect` | closes session | — |

## Controlled setup

- **Grant root permissions** runs `pm grant`, `appops set` and
  `cmd notification allow_listener`. It does not grant MediaProjection.
- **Authorize screen sharing** must be tapped by the controlled user. The
  resulting MediaProjection token lasts for the life of the foreground service.
- **Start service** starts the foreground service and LAN listener.
- **Stop service** removes the notification and releases capture.
- **New code** rotates the pairing code; existing identity pins remain.
- **Forget hosts** clears pins, code and relay room.
- **Relay** makes the controlled app dial out to the relay while idle.

## Android restrictions

### Screen

MediaProjection consent is mandatory on every Android version that supports it.
Android 14 requires a fresh consent at service start and requires the
MediaProjection foreground-service type before capture. Root cannot silently
approve this dialog. The service uses the token for one virtual display and
does not re-prompt while it is alive.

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

Microphone audio is 16 kHz mono 16-bit PCM. System/playback audio is not
implemented because Android capture restrictions and OEM routing make it
unreliable. Audio frames are carried over the same encrypted TCP channel as
screen/camera data.

## Not implemented

- Silent/automatic MediaProjection approval.
- System audio capture.
- Remote shell (arbitrary commands).
- Input method/text injection for arbitrary Unicode.
- Screen rotation-aware virtual display recreation.
- Camera JPEG orientation correction; some devices produce rotated or mirrored frames.
- Multi-touch or fling/gesture recognition; only tap and single swipe are sent.
- NAT traversal without a relay.
- Multi-session support.
- File write/upload/delete.
