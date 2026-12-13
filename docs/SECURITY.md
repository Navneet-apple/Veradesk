# Security model

## Goals

- Only a peer that knows the pairing code can complete a session.
- The relay and any network observer cannot read or modify session traffic.
- A previously seen peer identity can be pinned and detected if it changes.
- A paired host cannot get an unrestricted root shell. It can only invoke the
  commands implemented by the controlled app.
- File access is narrow and size-limited.

## Cryptography

| Purpose | Construction |
| --- | --- |
| Long-term identity | EC P-256 key pair, generated on first launch |
| Key agreement | Ephemeral ECDH P-256 |
| Key derivation | HKDF-SHA256 |
| Session encryption | AES-256-GCM |
| Confirmation | HMAC-SHA256 |
| Pairing-code binding | SHA-256 transcript including both hellos and the code |
| Frame replay protection | 64-bit per-direction sequence number used as GCM AAD |
| Relay token | First 128 bits of SHA-256("veradesk-relay|room|code") |

The handshake is:

```text
hello = magic | role | deviceId | name | identityPub | ephemeralPub | nonce
transcript = SHA256("veradesk/v1" | hostHello | controlledHello | pairingCode)
shared = ECDH(hostEphemeral, controlledEphemeral)
h2c = HKDF(shared, transcript, "veradesk/h2c")
c2h = HKDF(shared, transcript, "veradesk/c2h")
confirmKey = HKDF(shared, transcript, "veradesk/confirm")
confirm = HMAC(confirmKey, transcript | roleLabel)
```

Both sides verify the peer confirmation before encrypting any command. The
long-term identity key is not used for encryption; it is used for pinning after
a successful session.

## Pairing code

The controlled app generates a 16-character code from a 32-character alphabet
without ambiguous characters. That is 80 bits of entropy. The code is displayed
on the controlled device and typed or copied to the host. A legacy 8-character
code is 40 bits; regenerate it if you have one.

An active man-in-the-middle that knows both hellos and its own ephemeral key can
test code guesses offline against the confirmation. With an 80-bit generated
code this is not practical. Do not replace the generated code with a short
human-chosen PIN. The controlled UI does not provide a way to set a custom code.

## Identity pinning

The first successful session pins the peer's identity public-key hash in the
host's app storage (and the host's hash on the controlled device). Future
sessions compare the pin.

- If the controlled app is reinstalled, its identity changes. Use **Forget
  pinned identity** on the host before reconnecting.
- Pinning is trust-on-first-use. If an attacker knows the code before the first
  connection and can actively intercept it, they can be pinned.
- Resetting the pairing code does not change the identity key. Resetting pins
  does not change the identity key either; only app data removal/reinstall
  rotates it.

## Relay

The relay sees:

- Source IP addresses and timing.
- Room names and random relay tokens.
- The size and timing of encrypted frames.

It cannot decrypt frames or derive the pairing code from the relay token. It
can perform traffic analysis and denial of service. Use a relay you control or
trust for metadata privacy, and expose it behind a firewall/rate limiter if it
is public.

The relay checks the room token with a constant-time comparison, matches one
host and one controlled device, then blindly copies bytes. It deletes a room
after pairing or after the wait timeout.

## Rate limiting

The controlled app allows 8 failed handshakes in 5 minutes. After that, new
sessions are rejected for 60 seconds. This is an online guessing limit; the
80-bit code makes offline guessing impractical.

## Root usage

`RootManager` runs `su` only for these tasks:

- Detecting Magisk/KernelSU/APatch.
- Granting camera, microphone, notification, media-read and clipboard app
  permissions.
- Enabling the notification listener.
- Reading restricted device/thermal/service information.
- Listing installed packages.
- Reading files inside the allowed roots.
- Sending allowlisted key events and system actions.
- Launching the privileged `app_process` capture daemon as UID 0, with an
  automatic `screencap` fallback when a ROM blocks virtual-display mirroring.
- Installing `/data/adb/service.d/veradesk_boot.sh` so the agent restarts after
  a reboot.

The network command handler never passes raw peer text to a shell. File paths
are quoted, input text is sanitized, coordinates/key codes are integers, and
system action names map to fixed commands.

Root does not hide the ongoing foreground notification, the enabled-capability
state, or camera/microphone privacy indicators. MediaProjection consent is only
skipped by the dedicated root capture daemon; non-root builds still show the
system dialog. Android 14 foreground-service type restrictions and per-app
clipboard restrictions still apply.

## File limits

Readable roots:

- `/sdcard`
- `/storage/emulated`
- `/data/media`
- `/data/local/tmp`

Each transfer is capped at 6 MB. Directory traversal outside these roots is
rejected after canonicalization.

## Non-goals and residual risk

- A compromised host or controlled device is outside the threat model.
- A malicious root manager or a compromised `su` binary can do anything.
- Screen content and captured system/playback audio are visible to the person
  holding the host device. Apps may opt out of playback capture.
- A connection invite contains the pairing code. Send it only through a
  channel you trust, just like the code itself.
- The relay can log connection metadata and block service.
- Clipboard, notification and system-control behavior varies by OEM/Android
  version and may fail silently.
- Screen rotation during a session can desynchronize input coordinates on some
  devices. Restart screen streaming after rotating.
- Camera JPEG capture and raw PCM audio are not low-latency media protocols.

## Reporting

This is a support tool, not a hardened commercial RAT. Review the code before
deploying it, use release signing, keep the relay patched, and limit who can
reach the relay port.
