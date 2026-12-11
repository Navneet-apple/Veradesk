package dev.veradesk.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.util.concurrent.atomic.AtomicBoolean

data class Frame(val type: Byte, val payload: ByteArray)

class PeerInfo(
    val deviceId: String,
    val name: String,
    val identityFingerprint: ByteArray
) {
    val fingerprintHex: String get() = identityFingerprint.joinToString("") { "%02x".format(it) }
}

/**
 * Authenticated, encrypted, length-framed channel over a plain socket.
 *
 * Handshake:
 *   hello  = magic | role | deviceId | name | identityPub | ephemeralPub | nonce
 *   both sides exchange hellos in the clear
 *   transcript = SHA256("veradesk/v1" | hostHello | controlledHello | pairingCode)
 *   shared     = ECDH(ephemeral keys)
 *   keys       = HKDF(shared, transcriptHash, direction)
 *   confirmation is an HMAC over the transcript using the pairing code bound key
 *
 * Frames:
 *   int32 length | 12-byte IV | AES-256-GCM(type | payload)
 *   AAD = monotonically increasing 64-bit sequence number (per direction)
 */
class SecureChannel(
    private val socket: Socket,
    private val role: Role,
    private val identity: Identity,
    private val deviceName: String,
    private val pairingCode: String,
    private val pinStore: PinStore
) : Closeable {

    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private val closed = AtomicBoolean(false)
    private val sendLock = Any()

    private lateinit var sendKey: ByteArray
    private lateinit var receiveKey: ByteArray
    private var sendSequence = 0L
    private var receiveSequence = 0L

    lateinit var peer: PeerInfo
        private set

    var established: Boolean = false
        private set

    fun handshake() {
        val ephemeral = Crypto.generateEcKeyPair()
        val nonce = Crypto.randomBytes(32)
        val ownHello = buildHello(ephemeral, nonce)

        output.writeInt(ownHello.size)
        output.write(ownHello)
        output.flush()

        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        val peerLength = try {
            input.readInt()
        } catch (timeout: SocketTimeoutException) {
            throw SecurityException("Timed out waiting for peer handshake")
        }
        if (peerLength !in 1..MAX_HELLO_BYTES) throw SecurityException("Invalid handshake size")
        val peerHello = ByteArray(peerLength)
        input.readFully(peerHello)

        val parsed = parseHello(peerHello)
        if (parsed.role == role) throw SecurityException("Both peers have the same role")

        val hostHello = if (role == Role.HOST) ownHello else peerHello
        val controlledHello = if (role == Role.HOST) peerHello else ownHello

        val transcript = Crypto.sha256(
            TRANSCRIPT_LABEL.toByteArray(Charsets.UTF_8),
            hostHello,
            controlledHello,
            pairingCode.filterNot { it.isWhitespace() }.uppercase().toByteArray(Charsets.UTF_8)
        )

        val shared = Crypto.ecdh(ephemeral.private, parsed.ephemeralPublic)
        val h2c = Crypto.hkdf(shared, transcript, "veradesk/h2c".toByteArray(), 32)
        val c2h = Crypto.hkdf(shared, transcript, "veradesk/c2h".toByteArray(), 32)
        val confirmKey = Crypto.hkdf(shared, transcript, "veradesk/confirm".toByteArray(), 32)

        val myLabel = if (role == Role.HOST) "host" else "controlled"
        val peerLabel = if (role == Role.HOST) "controlled" else "host"
        val myConfirm = Crypto.hmacSha256(confirmKey, transcript, myLabel.toByteArray())

        output.write(myConfirm)
        output.flush()

        val peerConfirm = ByteArray(32)
        input.readFully(peerConfirm)
        val expectedConfirm = Crypto.hmacSha256(confirmKey, transcript, peerLabel.toByteArray())
        if (!Crypto.constantTimeEquals(peerConfirm, expectedConfirm)) {
            throw SecurityException("Pairing code rejected by peer")
        }

        val peerFingerprint = Crypto.sha256(parsed.identityPublic)
        pinStore.rememberPin(peerFingerprint)

        sendKey = if (role == Role.HOST) h2c else c2h
        receiveKey = if (role == Role.HOST) c2h else h2c
        peer = PeerInfo(parsed.deviceId, parsed.name, peerFingerprint)
        socket.soTimeout = 0
        established = true
    }

    fun send(type: Byte, payload: ByteArray) {
        check(established) { "Channel is not established" }
        if (payload.size > Frames.MAX_FRAME_BYTES) throw IllegalArgumentException("Frame too large")
        val plaintext = ByteArray(payload.size + 1)
        plaintext[0] = type
        System.arraycopy(payload, 0, plaintext, 1, payload.size)

        synchronized(sendLock) {
            val iv = Crypto.randomBytes(IV_BYTES)
            val aad = sequenceAad(sendSequence)
            val ciphertext = Crypto.aesGcmEncrypt(sendKey, iv, plaintext, aad)
            output.writeInt(iv.size + ciphertext.size)
            output.write(iv)
            output.write(ciphertext)
            output.flush()
            sendSequence++
        }
    }

    fun sendJson(payload: ByteArray) = send(WireType.JSON, payload)

    fun receive(): Frame {
        check(established) { "Channel is not established" }
        val total = try {
            input.readInt()
        } catch (eof: EOFException) {
            throw eof
        }
        if (total < IV_BYTES + 16 || total > Frames.MAX_FRAME_BYTES) {
            throw SecurityException("Invalid frame length: $total")
        }
        val body = ByteArray(total)
        input.readFully(body)
        val iv = body.copyOfRange(0, IV_BYTES)
        val ciphertext = body.copyOfRange(IV_BYTES, body.size)
        val aad = sequenceAad(receiveSequence)
        val plaintext = try {
            Crypto.aesGcmDecrypt(receiveKey, iv, ciphertext, aad)
        } catch (e: Exception) {
            throw SecurityException("Frame authentication failed")
        }
        receiveSequence++
        if (plaintext.isEmpty()) throw SecurityException("Empty frame")
        return Frame(plaintext[0], plaintext.copyOfRange(1, plaintext.size))
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
    }

    val isClosed: Boolean get() = closed.get() || socket.isClosed

    private data class ParsedHello(
        val role: Role,
        val deviceId: String,
        val name: String,
        val identityPublic: ByteArray,
        val ephemeralPublic: java.security.PublicKey,
        val nonce: ByteArray
    )

    private fun buildHello(ephemeral: KeyPair, nonce: ByteArray): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.write(MAGIC)
            out.writeByte(if (role == Role.HOST) 0 else 1)
            writeSized(out, identity.deviceId.toByteArray(Charsets.UTF_8))
            writeSized(out, deviceName.toByteArray(Charsets.UTF_8))
            writeSized(out, identity.publicBytes)
            writeSized(out, ephemeral.public.encoded)
            out.write(nonce)
        }
        return buffer.toByteArray()
    }

    private fun parseHello(bytes: ByteArray): ParsedHello {
        val input = DataInputStream(bytes.inputStream())
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) throw SecurityException("Not a Veradesk peer")
        val role = when (input.readUnsignedByte()) {
            0 -> Role.HOST
            1 -> Role.CONTROLLED
            else -> throw SecurityException("Invalid role")
        }
        val deviceId = String(readSized(input), Charsets.UTF_8)
        val name = String(readSized(input), Charsets.UTF_8)
        val identityPub = readSized(input)
        val ephemeralPub = readSized(input)
        val nonce = ByteArray(32)
        input.readFully(nonce)
        if (deviceId.length > 128 || name.length > 128) throw SecurityException("Peer metadata too large")
        return ParsedHello(
            role = role,
            deviceId = deviceId,
            name = name,
            identityPublic = identityPub,
            ephemeralPublic = Crypto.publicKey(ephemeralPub),
            nonce = nonce
        )
    }

    private fun writeSized(out: DataOutputStream, bytes: ByteArray) {
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readSized(input: DataInputStream): ByteArray {
        val size = input.readInt()
        if (size !in 0..MAX_HELLO_BYTES) throw SecurityException("Invalid handshake field size")
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return bytes
    }

    private fun sequenceAad(sequence: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(sequence).array()

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 20_000
        private const val MAX_HELLO_BYTES = 8192
        private const val IV_BYTES = 12
        private const val TRANSCRIPT_LABEL = "veradesk/v1"
        private val MAGIC = byteArrayOf('V'.code.toByte(), 'D'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
    }
}
