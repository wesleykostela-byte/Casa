package com.wesley.jarvisagente

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Cliente WebSocket mínimo (RFC 6455) sobre TLS, sem bibliotecas externas.
 * Usado pela voz em tempo real (Gemini Live).
 */
class MiniWebSocket(private val url: String, private val listener: Listener) {

    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onClosed(code: Int, reason: String)
        fun onFailure(e: Exception)
    }

    private var socket: SSLSocket? = null
    private var out: OutputStream? = null
    @Volatile private var closed = false
    private val rnd = SecureRandom()
    private val writeLock = Any()

    fun connect() {
        Thread({ runLoop() }, "ws-reader").start()
    }

    private fun runLoop() {
        try {
            val uri = URI(url)
            val host = uri.host
            val port = if (uri.port > 0) uri.port else 443
            // Conecta TCP com timeout e depois sobe o TLS com o nome do host (SNI).
            val plain = java.net.Socket()
            plain.connect(InetSocketAddress(host, port), 15000)
            val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
            s.soTimeout = 0
            s.startHandshake()
            // SSLSocket não confere o nome do certificado sozinho: confere aqui.
            if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session)) {
                s.close(); throw Exception("Certificado não corresponde a $host")
            }
            socket = s
            val o = s.getOutputStream(); out = o
            val input = BufferedInputStream(s.getInputStream())

            val keyBytes = ByteArray(16).also { rnd.nextBytes(it) }
            val key = Base64.getEncoder().encodeToString(keyBytes)
            val path = (uri.rawPath ?: "/") + (if (uri.rawQuery != null) "?" + uri.rawQuery else "")
            val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "User-Agent: JarvisAgente\r\n\r\n"
            o.write(req.toByteArray()); o.flush()

            val status = readLine(input)
            val headers = StringBuilder()
            while (true) {
                val l = readLine(input)
                if (l.isEmpty()) break
                headers.append(l).append('\n')
            }
            if (!status.contains(" 101")) {
                // Lê um pouco do corpo do erro para o log.
                val body = ByteArray(2048)
                val n = try { s.soTimeout = 2000; input.read(body) } catch (_: Exception) { -1 }
                throw Exception("Handshake recusado: $status ${if (n > 0) String(body, 0, n) else ""}".take(600))
            }
            listener.onOpen()
            readFrames(input)
        } catch (e: Exception) {
            if (!closed) listener.onFailure(e)
        } finally {
            closeSocket()
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw Exception("Conexão encerrada no handshake")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw Exception("Conexão encerrada")
            off += r
        }
        return b
    }

    private fun readFrames(input: InputStream) {
        val msg = ByteArrayOutputStream()
        var msgOpcode = 0
        while (!closed) {
            val b0 = input.read(); if (b0 < 0) break
            val b1 = input.read(); if (b1 < 0) break
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val e = readFully(input, 2); len = ((e[0].toInt() and 0xFF) shl 8 or (e[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val e = readFully(input, 8); len = 0
                for (x in e) len = (len shl 8) or (x.toLong() and 0xFF)
            }
            val mask = if (masked) readFully(input, 4) else null
            if (len > 32L * 1024 * 1024) throw Exception("Frame grande demais: $len")
            val payload = readFully(input, len.toInt())
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()

            when (opcode) {
                0x0, 0x1, 0x2 -> {
                    if (opcode != 0) { msg.reset(); msgOpcode = opcode }
                    msg.write(payload)
                    if (fin) {
                        // O Gemini manda JSON tanto em frames de texto quanto binários.
                        listener.onText(String(msg.toByteArray(), Charsets.UTF_8))
                        msg.reset()
                    }
                }
                0x8 -> {
                    val code = if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else 1005
                    val reason = if (payload.size > 2) String(payload, 2, payload.size - 2, Charsets.UTF_8) else ""
                    try { sendFrame(0x8, payload) } catch (_: Exception) {}
                    closed = true
                    listener.onClosed(code, reason)
                    return
                }
                0x9 -> sendFrame(0xA, payload) // ping → pong
                0xA -> {}
            }
            @Suppress("UNUSED_VALUE") msgOpcode = msgOpcode
        }
        if (!closed) { closed = true; listener.onClosed(1006, "conexão caiu") }
    }

    fun sendText(text: String): Boolean = try { sendFrame(0x1, text.toByteArray(Charsets.UTF_8)); true } catch (_: Exception) { false }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val o = out ?: throw Exception("não conectado")
        val header = ByteArrayOutputStream()
        header.write(0x80 or opcode)
        val n = payload.size
        when {
            n < 126 -> header.write(0x80 or n)
            n < 65536 -> { header.write(0x80 or 126); header.write(n shr 8 and 0xFF); header.write(n and 0xFF) }
            else -> {
                header.write(0x80 or 127)
                for (i in 7 downTo 0) header.write(((n.toLong() shr (8 * i)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4).also { rnd.nextBytes(it) }
        header.write(mask)
        val masked = ByteArray(n)
        for (i in 0 until n) masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        synchronized(writeLock) {
            o.write(header.toByteArray())
            o.write(masked)
            o.flush()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { sendFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())) } catch (_: Exception) {}
        closeSocket()
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null; out = null
    }
}
