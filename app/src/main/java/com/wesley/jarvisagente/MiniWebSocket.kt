package com.wesley.jarvisagente

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Cliente WebSocket mínimo (RFC 6455), sem bibliotecas externas. Usado pela voz em tempo real (Gemini Live).
 *
 * Garantias (cada uma tem um cenário no banco de testes audit/a4b-voz/wstest):
 *  - conexão + TLS + resposta HTTP têm prazo total ([connectTimeoutMs]): nunca fica "conectando" para sempre;
 *  - o Host leva a porta quando ela não é a padrão; o Sec-WebSocket-Accept é conferido; extensão/subprotocolo
 *    não pedidos, quadro mascarado, bit RSV, opcode desconhecido, tamanho inválido e quadro de controle
 *    fragmentado derrubam a conexão (código 1002);
 *  - conexão morta é percebida: sem nada recebido por [pingIntervalMs] manda ping; sem nenhum byte de volta em
 *    [pongTimeoutMs] = onFailure. Escrita parada por mais de [writeStallMs] (rede travada) = onFailure;
 *  - um quadro = uma escrita, sob trava com prazo: várias threads podem chamar [sendText] ao mesmo tempo;
 *  - [close] nunca prende quem chamou (no app é a thread principal), mesmo com a escrita bloqueada:
 *    o "tchau" (quadro de close) sai numa thread própria e o TCP é derrubado por baixo do TLS;
 *  - exatamente UM aviso final (onClosed OU onFailure) e nenhum aviso (nem onOpen) depois de [close].
 */
class MiniWebSocket(
    private val url: String,
    private val listener: Listener,
    private val connectTimeoutMs: Int = 10_000,
    private val pingIntervalMs: Long = 5_000,
    private val pongTimeoutMs: Long = 6_000,
    private val writeStallMs: Long = 6_000
) {

    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onClosed(code: Int, reason: String)
        fun onFailure(e: Exception)
    }

    private val rnd = SecureRandom()
    private val writeLock = ReentrantLock()
    /** Já houve close() ou o aviso final: daqui em diante nenhum aviso sai. */
    private val finished = AtomicBoolean(false)
    @Volatile private var plain: Socket? = null
    @Volatile private var tls: SSLSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var opened = false
    @Volatile private var startedAt = 0L
    @Volatile private var lastRxAt = 0L
    @Volatile private var pingSentAt = 0L          // != 0: ping enviado e nada recebido desde então
    @Volatile private var writeStartedAt = 0L      // != 0: uma escrita está em curso desde esse instante
    private var pingSeq = 0

    val isOpen: Boolean get() = opened && !finished.get()

    private fun now() = System.nanoTime() / 1_000_000

    fun connect() {
        startedAt = now()
        Thread({ runLoop() }, "ws-reader").apply { isDaemon = true }.start()
        Thread({ watchdog() }, "ws-watchdog").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- conexão e handshake

    private fun runLoop() {
        try {
            val uri = URI(url)
            val secure = when (uri.scheme?.lowercase()) {
                "wss" -> true
                "ws" -> false
                else -> throw IOException("Esquema não suportado: ${uri.scheme}")
            }
            val host = uri.host ?: throw IOException("URL sem host")
            val defaultPort = if (secure) 443 else 80
            val port = if (uri.port > 0) uri.port else defaultPort
            val addr = InetAddress.getByName(host)              // DNS (o prazo total é vigiado pelo watchdog)
            if (finished.get()) return
            val p = Socket()
            plain = p
            if (finished.get()) return
            p.tcpNoDelay = true                                 // quadros pequenos de áudio: sem espera do Nagle
            p.connect(InetSocketAddress(addr, port), remaining())
            p.soTimeout = remaining()                           // vale para o TLS e para a resposta HTTP
            val s: Socket = if (secure) {
                val t = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(p, host, port, true) as SSLSocket
                tls = t
                if (finished.get()) return
                // Confere o nome do certificado já no handshake…
                try { t.sslParameters = t.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" } } catch (_: Exception) {}
                t.startHandshake()
                // …e de novo como a documentação do Android manda para SSLSocket usado diretamente.
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, t.session))
                    throw SSLException("Certificado não corresponde a $host")
                t
            } else p
            val o = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream(), 32 * 1024)

            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { rnd.nextBytes(it) })
            val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (if (uri.rawQuery != null) "?" + uri.rawQuery else "")
            val hostHeader = (if (host.contains(':')) "[$host]" else host) + (if (port != defaultPort) ":$port" else "")
            val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $hostHeader\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "User-Agent: JarvisAgente\r\n\r\n"
            o.write(req.toByteArray(Charsets.ISO_8859_1)); o.flush()
            p.soTimeout = remaining()

            val status = readLine(input)
            val headers = HashMap<String, String>()
            var count = 0
            while (true) {
                val l = readLine(input)
                if (l.isEmpty()) break
                if (++count > 100) throw ProtocolException("Cabeçalhos demais no handshake")
                val i = l.indexOf(':')
                if (i > 0) {
                    val k = l.substring(0, i).trim().lowercase()
                    val v = l.substring(i + 1).trim()
                    headers[k] = headers[k]?.let { "$it, $v" } ?: v
                }
            }
            if (!STATUS_101.matches(status)) {
                // Lê um pouco do corpo do erro para o log (ex.: chave inválida, cota).
                val body = ByteArray(2048)
                val n = try { p.soTimeout = 2000; input.read(body) } catch (_: Exception) { -1 }
                throw IOException("Handshake recusado: $status ${if (n > 0) String(body, 0, n) else ""}".take(600))
            }
            if (!headers["upgrade"].equals("websocket", ignoreCase = true) ||
                headers["connection"]?.split(',')?.any { it.trim().equals("upgrade", true) } != true)
                throw ProtocolException("Resposta 101 sem Upgrade: websocket")
            val expected = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.ISO_8859_1)))
            if (headers["sec-websocket-accept"] != expected) throw ProtocolException("Sec-WebSocket-Accept inválido")
            if (!headers["sec-websocket-extensions"].isNullOrBlank()) throw ProtocolException("Servidor ativou extensão que não foi pedida")
            if (!headers["sec-websocket-protocol"].isNullOrBlank()) throw ProtocolException("Servidor escolheu subprotocolo que não foi pedido")

            p.soTimeout = 0                                     // daqui em diante quem vigia é o ping/pong
            lastRxAt = now()
            out = o
            if (finished.get()) return
            opened = true
            listener.onOpen()
            readFrames(input)
        } catch (e: Exception) {
            fail(e)
        } catch (e: Throwable) {   // StackOverflow/OOM etc.: avisa em vez de matar a thread calada
            fail(IOException(e.toString()))
        } finally {
            closeSocket()
        }
    }

    /** Tempo que ainda resta do prazo de conexão (mínimo 1 ms: 0 significaria "sem prazo"). */
    private fun remaining(): Int = (connectTimeoutMs - (now() - startedAt)).coerceIn(1, connectTimeoutMs.toLong()).toInt()

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("Conexão encerrada no handshake")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) throw ProtocolException("Linha grande demais no handshake")
        }
        return sb.toString()
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("Conexão encerrada")
            off += r
            if (opened) { lastRxAt = now(); pingSentAt = 0L }   // quadro grande chegando devagar ainda é sinal de vida
        }
        return b
    }

    // ---------------------------------------------------------------- leitura de quadros

    private fun readFrames(input: InputStream) {
        val msg = ByteArrayOutputStream()
        var msgOpcode = 0                                   // 0 = nenhuma mensagem fragmentada em curso
        // Lê até o fim mesmo depois de close(): quem derruba o socket é a thread do close, DEPOIS de mandar o
        // quadro de close (se o leitor fechasse o socket ao ver "finished", o close nunca chegaria ao servidor).
        while (true) {
            val b0 = input.read(); if (b0 < 0) break
            val b1 = input.read(); if (b1 < 0) break
            lastRxAt = now(); pingSentAt = 0L
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            if ((b0 and 0x70) != 0) protocolError("Quadro com bit RSV sem extensão negociada")
            if ((b1 and 0x80) != 0) protocolError("Quadro mascarado vindo do servidor")
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val e = readFully(input, 2); len = ((e[0].toInt() and 0xFF) shl 8 or (e[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val e = readFully(input, 8); len = 0
                for (x in e) len = (len shl 8) or (x.toLong() and 0xFF)
                if (len < 0) protocolError("Tamanho de quadro inválido (bit mais alto ligado)")
            }
            val control = opcode >= 0x8
            if (control && (!fin || len > 125)) protocolError("Quadro de controle fragmentado ou grande")
            if (opcode in 0x3..0x7 || opcode > 0xA) protocolError("Opcode desconhecido: $opcode")
            if (len > MAX_FRAME) throw IOException("Frame grande demais: $len")
            val payload = readFully(input, len.toInt())
            lastRxAt = now()

            when (opcode) {
                0x1, 0x2 -> {
                    if (msgOpcode != 0) protocolError("Nova mensagem no meio de outra fragmentada")
                    if (fin) deliver(opcode, payload)
                    else { msg.reset(); msg.write(payload); msgOpcode = opcode }
                }
                0x0 -> {
                    if (msgOpcode == 0) protocolError("Continuação sem início")
                    if (msg.size().toLong() + payload.size > MAX_MESSAGE) throw IOException("Mensagem grande demais")
                    msg.write(payload)
                    if (fin) { val op = msgOpcode; msgOpcode = 0; deliver(op, msg.toByteArray()); msg.reset() }
                }
                0x8 -> {
                    if (finished.get()) return                       // eco do close que nós mandamos
                    if (payload.size == 1) protocolError("Close com 1 byte")
                    val code = if (payload.size >= 2) ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF) else 1005
                    val reason = if (payload.size > 2) String(payload, 2, payload.size - 2, Charsets.UTF_8) else ""
                    // Devolve o close (com o mesmo código) sem esperar muito pela vez de escrever.
                    try { sendFrame(0x8, if (payload.size >= 2) payload.copyOf(2) else ByteArray(0), 300, false) } catch (_: Exception) {}
                    end { listener.onClosed(code, reason) }
                    return
                }
                0x9 -> if (!finished.get()) sendFrame(0xA, payload, writeStallMs, true)   // ping → pong com o mesmo conteúdo
                0xA -> {}                                            // pong: o lastRxAt acima já registrou
            }
        }
        end { listener.onClosed(1006, "conexão caiu") }
    }

    /** Texto: UTF-8 estrito (RFC: 1007 se inválido). Binário: o Gemini manda JSON também em quadros binários. */
    private fun deliver(opcode: Int, data: ByteArray) {
        val text = if (opcode == 0x1) {
            try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
            } catch (e: CharacterCodingException) {
                trySendClose(1007); throw ProtocolException("Texto com UTF-8 inválido")
            }
        } else String(data, Charsets.UTF_8)
        if (!finished.get()) listener.onText(text)
    }

    private fun protocolError(msg: String): Nothing {
        trySendClose(1002)
        throw ProtocolException(msg)
    }

    private fun trySendClose(code: Int) {
        try { sendFrame(0x8, byteArrayOf((code shr 8).toByte(), code.toByte()), 100, false) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- escrita

    fun sendText(text: String): Boolean {
        if (finished.get() || out == null) return false
        return try { sendFrame(0x1, text.toByteArray(Charsets.UTF_8), writeStallMs, true); true } catch (_: Exception) { false }
    }

    /**
     * Um quadro = uma escrita (cabeçalho + conteúdo mascarado no mesmo vetor), sob trava.
     * Quem espera a vez por mais de [lockWaitMs] desiste; se [failOnStall], isso derruba a conexão (rede travada).
     */
    private fun sendFrame(opcode: Int, payload: ByteArray, lockWaitMs: Long, failOnStall: Boolean) {
        val o = out ?: throw IOException("não conectado")
        if (finished.get() && opcode != 0x8) throw IOException("conexão fechada")
        val n = payload.size
        val hl = 2 + (if (n < 126) 0 else if (n < 65536) 2 else 8) + 4
        val buf = ByteArray(hl + n)
        buf[0] = (0x80 or opcode).toByte()
        var p = 2
        when {
            n < 126 -> buf[1] = (0x80 or n).toByte()
            n < 65536 -> { buf[1] = (0x80 or 126).toByte(); buf[2] = (n shr 8).toByte(); buf[3] = n.toByte(); p = 4 }
            else -> {
                buf[1] = (0x80 or 127).toByte()
                for (i in 0 until 8) buf[2 + i] = ((n.toLong() shr (8 * (7 - i))) and 0xFF).toByte()
                p = 10
            }
        }
        val mask = ByteArray(4).also { rnd.nextBytes(it) }
        System.arraycopy(mask, 0, buf, p, 4)
        for (i in 0 until n) buf[hl + i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()

        val got = try { writeLock.tryLock(lockWaitMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); throw IOException("interrompido")
        }
        if (!got) {
            val e = IOException("Rede travada: envio parado há mais de $lockWaitMs ms")
            if (failOnStall) fail(e)
            throw e
        }
        try {
            writeStartedAt = now()
            o.write(buf)
            o.flush()
        } finally {
            writeStartedAt = 0L
            writeLock.unlock()
        }
    }

    // ---------------------------------------------------------------- vigia

    /** Prazo da conexão, ping quando a linha está quieta, conexão morta e escrita travada. Nunca espera escrita. */
    private fun watchdog() {
        val tick = minOf(500L, maxOf(50L, pingIntervalMs / 4))
        try {
            while (!finished.get()) {
                Thread.sleep(tick)
                if (finished.get()) return
                val t = now()
                if (!opened) {
                    if (t - startedAt > connectTimeoutMs) {
                        fail(SocketTimeoutException("Tempo esgotado ao conectar (${connectTimeoutMs / 1000} s)")); return
                    }
                    continue
                }
                val w = writeStartedAt
                if (w != 0L && t - w > writeStallMs) { fail(IOException("Rede travada: envio parado há ${(t - w) / 1000} s")); return }
                val ps = pingSentAt
                if (ps != 0L && t - ps > pongTimeoutMs) { fail(IOException("Conexão sem resposta há ${(t - lastRxAt) / 1000} s")); return }
                if (ps == 0L && t - lastRxAt >= pingIntervalMs) {
                    val seq = ++pingSeq
                    try {
                        sendFrame(0x9, byteArrayOf((seq shr 8).toByte(), seq.toByte()), 50, false)
                        if (pingSentAt == 0L && lastRxAt < t) pingSentAt = t
                    } catch (_: Exception) { /* outra thread escrevendo: a vigia de escrita resolve se travar */ }
                }
            }
        } catch (_: InterruptedException) {
        }
    }

    // ---------------------------------------------------------------- fim

    private fun fail(e: Exception) {
        if (finished.compareAndSet(false, true)) {
            closeSocket()
            try { listener.onFailure(e) } catch (_: Exception) {}
        }
    }

    private inline fun end(notify: () -> Unit) {
        if (finished.compareAndSet(false, true)) {
            closeSocket()
            try { notify() } catch (_: Exception) {}
        }
    }

    /**
     * Fecha sem nunca prender quem chamou. O quadro de close (1000) sai numa thread própria, que espera a vez de
     * escrever no máximo 200 ms; depois disso (ou se a escrita estiver travada) o TCP é derrubado por baixo do TLS,
     * o que solta qualquer leitura ou escrita presa. Nenhum aviso é dado ao listener depois daqui.
     */
    fun close() {
        if (!finished.compareAndSet(false, true)) { closeSocket(); return }
        if (out == null || writeStartedAt != 0L) { closeSocket(); return }
        Thread({
            try { sendFrame(0x8, byteArrayOf(0x03, 0xE8.toByte()), 200, false) } catch (_: Exception) {}
            // Dá ao servidor um instante para ler o close antes do TCP cair (o leitor sai sozinho ao receber o eco).
            try { Thread.sleep(150) } catch (_: InterruptedException) {}
            closeSocket()
        }, "ws-close").apply { isDaemon = true }.start()
    }

    /** Derruba primeiro o TCP (solta leitura/escrita presas) e só depois, em outra thread, o TLS. */
    private fun closeSocket() {
        out = null
        try { plain?.close() } catch (_: Exception) {}
        val t = tls ?: return
        tls = null
        Thread({ try { t.close() } catch (_: Exception) {} }, "ws-tls-close").apply { isDaemon = true }.start()
    }

    private companion object {
        const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_FRAME = 16L * 1024 * 1024
        const val MAX_MESSAGE = 32L * 1024 * 1024
        val STATUS_101 = Regex("""^HTTP/1\.1 101(?: .*)?$""")
    }
}
