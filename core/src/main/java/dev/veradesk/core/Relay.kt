package dev.veradesk.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Rendezvous relay client. The relay only matches a host and a controlled
 * device in the same room and then pipes bytes. All Veradesk traffic remains
 * end-to-end encrypted by [SecureChannel]; the relay cannot read it.
 */
object Relay {

    fun connect(
        relayHost: String,
        relayPort: Int,
        room: String,
        role: Role,
        pairingCode: String,
        timeoutMs: Int = 20_000,
        onSocket: ((Socket) -> Unit)? = null
    ): Socket {
        require(room.isNotBlank()) { "Relay room is required" }
        val socket = Socket()
        onSocket?.invoke(socket)
        socket.connect(InetSocketAddress(relayHost, relayPort), timeoutMs)
        socket.soTimeout = timeoutMs
        val token = PairingStore.relayToken(room.uppercase(), pairingCode)
        val roleName = if (role == Role.HOST) "host" else "controlled"
        val line = "VDRELAY/1 ${room.uppercase()} $roleName $token\n"

        val out: OutputStream = socket.getOutputStream()
        out.write(line.toByteArray(Charsets.UTF_8))
        out.flush()

        val response = readLine(socket.getInputStream(), 128)
            ?: throw IOException("Relay closed the connection")
        if (response != "OK") throw IOException("Relay rejected the room: $response")
        socket.soTimeout = 0
        return socket
    }

    private fun readLine(input: InputStream, max: Int): String? {
        val buffer = ByteArrayOutputStreamLite(max)
        while (true) {
            val b = input.read()
            if (b == -1) return if (buffer.size == 0) null else buffer.toString()
            if (b == '\n'.code) return buffer.toString().trim()
            if (buffer.size >= max) throw IOException("Relay handshake too large")
            buffer.append(b.toByte())
        }
    }

    private class ByteArrayOutputStreamLite(private val max: Int) {
        private val bytes = ArrayList<Byte>(32)
        val size: Int get() = bytes.size
        fun append(value: Byte) {
            if (bytes.size >= max) throw IOException("Relay handshake too large")
            bytes.add(value)
        }
        override fun toString(): String = ByteArray(bytes.size) { bytes[it] }.toString(Charsets.UTF_8)
    }
}
