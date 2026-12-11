#!/usr/bin/env node
'use strict';

/**
 * Veradesk rendezvous relay.
 *
 * Two peers that know the same room and token connect here. The relay checks
 * the token, sends "OK\n" to both peers, then copies bytes in both directions.
 * Veradesk's encrypted channel runs end-to-end through this pipe; the relay
 * never sees plaintext.
 *
 * Client handshake (one line, UTF-8, LF terminated):
 *   VDRELAY/1 <ROOM> <host|controlled> <32 lowercase hex token>\n
 */

const net = require('node:net');
const crypto = require('node:crypto');

const PORT = Number(process.env.VDRELAY_PORT || process.env.PORT || 45870);
const BIND = process.env.VDRELAY_BIND || '0.0.0.0';
const WAIT_MS = Number(process.env.VDRELAY_WAIT_MS || 25_000);
const HANDSHAKE_MS = Number(process.env.VDRELAY_HANDSHAKE_MS || 5_000);
const MAX_CLIENTS = Number(process.env.VDRELAY_MAX_CLIENTS || 500);
const MAX_HANDSHAKE_BYTES = 512;
const ROOM_RE = /^[A-Z0-9]{4,16}$/;
const TOKEN_RE = /^[a-f0-9]{32}$/;

/** @type {Map<string, {token: string, host: object|null, controlled: object|null, timer: NodeJS.Timeout|null}>} */
const rooms = new Map();
let clientCount = 0;

function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

function reject(socket, message) {
  if (!socket.destroyed) socket.end(`ERR ${message}\n`);
}

function sameToken(leftHex, rightHex) {
  const left = Buffer.from(leftHex, 'hex');
  const right = Buffer.from(rightHex, 'hex');
  return left.length === right.length &&
    left.length > 0 &&
    crypto.timingSafeEqual(left, right);
}

function parseHandshake(line) {
  const parts = line.trim().split(/\s+/);
  if (parts.length !== 4 || parts[0] !== 'VDRELAY/1') return null;
  const [, room, role, token] = parts;
  if (!ROOM_RE.test(room)) return null;
  if (role !== 'host' && role !== 'controlled') return null;
  if (!TOKEN_RE.test(token)) return null;
  return { room, role, token };
}

function removeWaiter(waiter) {
  const room = rooms.get(waiter.room);
  if (!room) return;
  if (room.host === waiter) room.host = null;
  if (room.controlled === waiter) room.controlled = null;
  if (!room.host && !room.controlled) {
    if (room.timer) clearTimeout(room.timer);
    rooms.delete(waiter.room);
  }
}

function makeWaiter(socket, room) {
  const waiter = {
    socket,
    room,
    onError: null,
    onClose: null,
    cleanup() {
      socket.off('error', waiter.onError);
      socket.off('close', waiter.onClose);
    }
  };
  waiter.onError = (error) => {
    log('socket error', room, error.message);
    socket.destroy();
  };
  waiter.onClose = () => {
    waiter.cleanup();
    removeWaiter(waiter);
  };
  socket.on('error', waiter.onError);
  socket.on('close', waiter.onClose);
  return waiter;
}

function pair(roomName, room) {
  if (room.timer) clearTimeout(room.timer);
  rooms.delete(roomName);

  const host = room.host;
  const controlled = room.controlled;
  host.cleanup();
  controlled.cleanup();
  host.socket.pause();
  controlled.socket.pause();

  log('paired', roomName);
  host.socket.write('OK\n');
  controlled.socket.write('OK\n');

  host.socket.on('error', () => {});
  controlled.socket.on('error', () => {});
  host.socket.on('close', () => controlled.socket.destroy());
  controlled.socket.on('close', () => host.socket.destroy());

  host.socket.pipe(controlled.socket);
  controlled.socket.pipe(host.socket);
  host.socket.resume();
  controlled.socket.resume();
}

function register(socket, roomName, role, token, pendingBytes) {
  let room = rooms.get(roomName);
  if (room) {
    if (!sameToken(room.token, token)) {
      reject(socket, 'token');
      return;
    }
    if (room[role]) {
      reject(socket, 'role-in-use');
      return;
    }
  } else {
    room = { token, host: null, controlled: null, timer: null };
    rooms.set(roomName, room);
  }

  const waiter = makeWaiter(socket, roomName);
  room[role] = waiter;
  socket.pause();
  if (pendingBytes && pendingBytes.length > 0) socket.unshift(pendingBytes);

  if (!room.timer) {
    room.timer = setTimeout(() => {
      const current = rooms.get(roomName);
      if (!current) return;
      rooms.delete(roomName);
      log('timeout', roomName);
      for (const peer of [current.host, current.controlled]) {
        if (!peer) continue;
        peer.cleanup();
        reject(peer.socket, 'timeout');
      }
    }, WAIT_MS);
  }

  if (room.host && room.controlled) pair(roomName, room);
}

function onConnection(socket) {
  clientCount += 1;
  if (clientCount > MAX_CLIENTS) {
    clientCount -= 1;
    reject(socket, 'busy');
    return;
  }

  socket.setNoDelay(true);
  socket.setKeepAlive(true, 30_000);
  socket.setTimeout(HANDSHAKE_MS, () => {
    log('handshake timeout', socket.remoteAddress);
    socket.destroy();
  });
  socket.on('close', () => {
    clientCount = Math.max(0, clientCount - 1);
  });

  let buffer = Buffer.alloc(0);
  let completed = false;

  const onData = (chunk) => {
    if (completed) return;
    buffer = Buffer.concat([buffer, chunk]);
    if (buffer.length > MAX_HANDSHAKE_BYTES) {
      completed = true;
      socket.destroy();
      return;
    }
    const newline = buffer.indexOf(0x0a);
    if (newline < 0) return;

    completed = true;
    socket.off('data', onData);
    socket.setTimeout(0);

    const line = buffer.subarray(0, newline).toString('utf8');
    const pendingBytes = buffer.subarray(newline + 1);
    const parsed = parseHandshake(line);
    if (!parsed) {
      log('bad handshake', socket.remoteAddress);
      reject(socket, 'bad-handshake');
      return;
    }
    log('join', parsed.role, parsed.room, socket.remoteAddress);
    register(socket, parsed.room, parsed.role, parsed.token, pendingBytes);
  };

  socket.on('data', onData);
  socket.on('error', (error) => {
    log('connection error', error.message);
  });
}

const server = net.createServer(onConnection);
server.on('error', (error) => {
  console.error(new Date().toISOString(), 'server error', error);
  process.exitCode = 1;
});
server.listen(PORT, BIND, () => {
  log(`veradesk relay listening on ${BIND}:${PORT}`);
});

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    log(`received ${signal}, shutting down`);
    server.close(() => process.exit(0));
    setTimeout(() => process.exit(0), 3_000).unref();
  });
}
