# Veradesk relay

Stateless rendezvous relay for Veradesk. It matches one host and one controlled
device in a room, sends `OK` to both, then copies bytes. It cannot decrypt the
Veradesk session.

## Run

```bash
node relay/server.js
```

Or from this directory:

```bash
VDRELAY_PORT=45870 node server.js
```

No npm dependencies are required. Node.js 18+ is enough (tested on Node 24).

### Environment

| Variable | Default | Meaning |
| --- | --- | --- |
| `VDRELAY_PORT` or `PORT` | `45870` | TCP listen port |
| `VDRELAY_BIND` | `0.0.0.0` | Listen address; use `127.0.0.1` behind a proxy |
| `VDRELAY_WAIT_MS` | `25000` | Time a room waits for the second peer |
| `VDRELAY_HANDSHAKE_MS` | `5000` | Time allowed to send the handshake line |
| `VDRELAY_MAX_CLIENTS` | `500` | Concurrent socket limit |

## Client protocol

The client sends one LF-terminated line:

```text
VDRELAY/1 <ROOM> <host|controlled> <token>\n
```

- `ROOM` is 4-16 uppercase letters/digits. For one-ID connections the
  controlled device uses its stable nine-digit `DEVICE_ID` as the room.
- `token` is 32 lowercase hex characters derived from the room and pairing code.
- The relay replies `OK\n` when both peers are present, or `ERR <reason>\n`.

After `OK`, the relay is a blind byte pipe. The Veradesk secure channel performs
its own handshake and encryption.

## One-ID connections

The device ID is the relay room, so no separate registry is needed. Build both
APKs with the same relay endpoint:

```bash
VERADESK_RELAY_HOST=relay.example.com VERADESK_RELAY_PORT=45870 \
  ./gradlew :host:assembleDebug :controlled:assembleDebug
```

The controlled device then keeps an outbound connection to the relay while its
agent runs. A host enters the ID plus password and reaches it from any network.

### Docker

```bash
docker build -t veradesk-relay .
docker run -d --name veradesk-relay -p 45870:45870 veradesk-relay
```

## Deploy notes

- The relay needs a public TCP port reachable by both devices, or a private
  network/VPN path.
- Put it behind a firewall or connection rate limiter if exposed to the open
  internet.
- The relay sees source IPs, room names, tokens and traffic timing. Do not log
  frame contents; it does not need them.
- Use a process supervisor. Example systemd unit:

```ini
[Unit]
Description=Veradesk relay
After=network-online.target

[Service]
ExecStart=/usr/bin/node /opt/veradesk/relay/server.js
Environment=VDRELAY_PORT=45870
Restart=on-failure
DynamicUser=yes
NoNewPrivileges=yes

[Install]
WantedBy=multi-user.target
```

## Limits

The relay is not a TURN server and does not provide media mixing. The relay
token stops peers that do not know the pairing code from joining a room, but it
is not the session authentication mechanism: the Veradesk pairing code and
secure channel authenticate the peers end-to-end.
