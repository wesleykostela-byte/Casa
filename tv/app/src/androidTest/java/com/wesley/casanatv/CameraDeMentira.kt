package com.wesley.casanatv

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v18: uma câmera de mentira para o teste do vídeo em dia: fala RTSP como a de verdade (vídeo H.264 por dentro da ligação
 * TCP) e manda sempre o mesmo filme de 20 s, em que uma barra branca anda da esquerda para a direita: a posição da barra diz
 * de que instante é a imagem. [pressa] é o defeito que se quer imitar: 1,10 = as imagens saem 10% mais depressa do que as
 * marcas de tempo delas dizem (a câmera "adiantada"), que é o que faz um player comum ficar para trás.
 */
class CameraDeMentira(video: ByteArray, private val fps: Int = 15, @Volatile var pressa: Double = 1.0) {
    private class Cliente(val soquete: Socket, val saida: OutputStream) {
        @Volatile var tocando = false
        var comecou = false
        var seq = 0
    }

    private val quadros: List<List<ByteArray>> = quadrosDe(video)
    private val sps: ByteArray = quadros.first().first { it[0].toInt() and 31 == 7 }
    private val pps: ByteArray = quadros.first().first { it[0].toInt() and 31 == 8 }
    private val servidor = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val clientes = CopyOnWriteArrayList<Cliente>()
    @Volatile private var ligada = false
    @Volatile private var indice = 0L

    val porta: Int get() = servidor.localPort
    /** A duração do filme, em segundos (a barra dá uma volta nesse tempo). */
    val volta: Double get() = quadros.size.toDouble() / fps

    /** De que instante do filme (0 a [volta]) é a última imagem que saiu daqui. */
    fun instanteMandado(): Double = ((indice - 1).coerceAtLeast(0) % quadros.size).toDouble() / fps

    fun ligar() {
        ligada = true
        Thread({ aceitar() }, "camera-de-mentira").apply { isDaemon = true }.start()
        Thread({ mandar() }, "camera-de-mentira-video").apply { isDaemon = true }.start()
    }

    fun desligar() {
        ligada = false
        try { servidor.close() } catch (e: Exception) { }
        for (c in clientes) try { c.soquete.close() } catch (e: Exception) { }
    }

    private fun aceitar() {
        while (ligada) {
            val s = try { servidor.accept() } catch (e: Exception) { break }
            s.tcpNoDelay = true
            Thread({ conversar(s) }, "camera-de-mentira-rtsp").apply { isDaemon = true }.start()
        }
    }

    // ---------- a conversa RTSP ----------

    private fun conversar(s: Socket) {
        val c = Cliente(s, s.getOutputStream())
        try {
            val entrada = s.getInputStream().buffered()
            while (ligada) {
                val primeiro = entrada.read()
                if (primeiro < 0) break
                if (primeiro == '$'.code) {
                    // o player manda relatórios (RTCP) pelo mesmo fio: pula
                    entrada.read()
                    val n = (entrada.read() shl 8) or entrada.read()
                    pular(entrada, n)
                    continue
                }
                val linhas = ArrayList<String>()
                val sb = StringBuilder().append(primeiro.toChar())
                while (true) {
                    val b = entrada.read()
                    if (b < 0) return
                    if (b == '\n'.code) {
                        val l = sb.toString().trimEnd('\r')
                        sb.setLength(0)
                        if (l.isEmpty()) break
                        linhas += l
                    } else sb.append(b.toChar())
                }
                if (linhas.isEmpty()) continue
                val partes = linhas[0].split(' ')
                val metodo = partes[0]
                val url = partes.getOrElse(1) { "" }.trimEnd('/')
                val cabecalhos = linhas.drop(1).associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                cabecalhos["content-length"]?.toIntOrNull()?.let { pular(entrada, it) }
                val cseq = cabecalhos["cseq"] ?: "0"
                when (metodo) {
                    "OPTIONS", "GET_PARAMETER", "SET_PARAMETER" ->
                        responder(c, cseq, "200 OK", listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN", "Session: 12345678"))
                    "DESCRIBE" -> {
                        val b64 = Base64.getEncoder()
                        val sdp = listOf(
                            "v=0", "o=- 1 1 IN IP4 127.0.0.1", "s=camera de mentira", "c=IN IP4 0.0.0.0", "t=0 0", "a=range:npt=now-",
                            "m=video 0 RTP/AVP 96", "a=rtpmap:96 H264/90000",
                            "a=fmtp:96 packetization-mode=1;profile-level-id=" + String.format("%02X%02X%02X", sps[1], sps[2], sps[3]) +
                                ";sprop-parameter-sets=" + b64.encodeToString(sps) + "," + b64.encodeToString(pps),
                            "a=control:trackID=0",
                        ).joinToString("\r\n") + "\r\n"
                        responder(c, cseq, "200 OK", listOf("Content-Base: $url/", "Content-Type: application/sdp"), sdp)
                    }
                    "SETUP" -> {
                        val transporte = cabecalhos["transport"].orEmpty()
                        // como por dentro de um emulador ou de uma VPN: só por TCP
                        if (!transporte.contains("TCP")) responder(c, cseq, "461 Unsupported Transport", emptyList())
                        else responder(c, cseq, "200 OK", listOf("Transport: RTP/AVP/TCP;unicast;interleaved=0-1", "Session: 12345678;timeout=60"))
                    }
                    "PLAY" -> {
                        val base = url.substringBefore("/trackID=")
                        synchronized(c) {
                            escrever(c, resposta(cseq, "200 OK", listOf("Session: 12345678", "Range: npt=0.000-",
                                "RTP-Info: url=$base/trackID=0;seq=0;rtptime=${marca(proximoInicio())}"), ""))
                            c.tocando = true
                        }
                        clientes += c
                    }
                    "TEARDOWN" -> {
                        responder(c, cseq, "200 OK", listOf("Session: 12345678"))
                        return
                    }
                    else -> responder(c, cseq, "405 Method Not Allowed", emptyList())
                }
            }
        } catch (e: Exception) {
        } finally {
            clientes -= c
            try { s.close() } catch (e: Exception) { }
        }
    }

    private fun pular(e: InputStream, n: Int) {
        var falta = n
        while (falta > 0) {
            if (e.read() < 0) return
            falta--
        }
    }

    private fun resposta(cseq: String, estado: String, cabecalhos: List<String>, corpo: String): ByteArray {
        val b = corpo.toByteArray()
        val t = StringBuilder("RTSP/1.0 $estado\r\nCSeq: $cseq\r\n")
        for (l in cabecalhos) t.append(l).append("\r\n")
        if (b.isNotEmpty()) t.append("Content-Length: ${b.size}\r\n")
        t.append("\r\n")
        return t.toString().toByteArray() + b
    }

    private fun responder(c: Cliente, cseq: String, estado: String, cabecalhos: List<String>, corpo: String = "") {
        synchronized(c) { escrever(c, resposta(cseq, estado, cabecalhos, corpo)) }
    }

    private fun escrever(c: Cliente, b: ByteArray) {
        c.saida.write(b)
        c.saida.flush()
    }

    // ---------- o vídeo ----------

    /** O próximo quadro inteiro (o cliente novo começa nele). */
    private fun proximoInicio(): Long {
        var i = indice
        while (!inteiro(i)) i++
        return i
    }

    private fun inteiro(i: Long): Boolean = quadros[(i % quadros.size).toInt()].any { it[0].toInt() and 31 == 5 }
    private fun marca(i: Long): Long = (i * 90_000L / fps) and 0xFFFFFFFFL

    private fun mandar() {
        var proximo = System.nanoTime()
        while (ligada) {
            val agora = System.nanoTime()
            if (agora < proximo) {
                try { Thread.sleep(((proximo - agora) / 1_000_000L).coerceAtLeast(1L)) } catch (e: InterruptedException) { }
                continue
            }
            val i = indice
            val quadro = quadros[(i % quadros.size).toInt()]
            for (c in clientes) {
                if (!c.tocando) continue
                if (!c.comecou) {
                    if (!inteiro(i)) continue
                    c.comecou = true
                }
                try {
                    synchronized(c) { for ((n, nal) in quadro.withIndex()) mandarNal(c, nal, marca(i), ultimo = n == quadro.lastIndex) }
                } catch (e: Exception) {
                    clientes -= c
                }
            }
            indice = i + 1
            proximo += (1_000_000_000.0 / fps / pressa).toLong()
        }
    }

    private fun mandarNal(c: Cliente, nal: ByteArray, marca: Long, ultimo: Boolean) {
        if (nal.size <= MAIOR_PACOTE) {
            pacote(c, marca, ultimo, nal, 0, nal.size, null)
            return
        }
        // FU-A: o NAL em pedaços
        val tipo = nal[0].toInt() and 31
        val nri = nal[0].toInt() and 0x60
        var p = 1
        while (p < nal.size) {
            val n = minOf(MAIOR_PACOTE - 2, nal.size - p)
            val fim = p + n == nal.size
            val cabeca = byteArrayOf((nri or 28).toByte(), ((if (p == 1) 0x80 else 0) or (if (fim) 0x40 else 0) or tipo).toByte())
            pacote(c, marca, ultimo && fim, nal, p, n, cabeca)
            p += n
        }
    }

    private fun pacote(c: Cliente, marca: Long, marcador: Boolean, dados: ByteArray, de: Int, n: Int, cabeca: ByteArray?) {
        val extra = cabeca?.size ?: 0
        val tamanho = 12 + extra + n
        val b = ByteArray(4 + tamanho)
        b[0] = '$'.code.toByte(); b[1] = 0
        b[2] = (tamanho shr 8).toByte(); b[3] = tamanho.toByte()
        b[4] = 0x80.toByte()
        b[5] = ((if (marcador) 0x80 else 0) or 96).toByte()
        b[6] = (c.seq shr 8).toByte(); b[7] = c.seq.toByte()
        c.seq = (c.seq + 1) and 0xFFFF
        b[8] = (marca shr 24).toByte(); b[9] = (marca shr 16).toByte(); b[10] = (marca shr 8).toByte(); b[11] = marca.toByte()
        b[12] = 0x12; b[13] = 0x34; b[14] = 0x56; b[15] = 0x78
        if (cabeca != null) System.arraycopy(cabeca, 0, b, 16, extra)
        System.arraycopy(dados, de, b, 16 + extra, n)
        c.saida.write(b)
        if (marcador) c.saida.flush()
    }

    companion object {
        private const val MAIOR_PACOTE = 1400

        /** O filme (H.264 "Annex B") em quadros: cada quadro com os seus pedaços (os de configuração vão junto com o quadro inteiro). */
        fun quadrosDe(video: ByteArray): List<List<ByteArray>> {
            val inicios = ArrayList<Int>()
            var i = 0
            while (i + 3 <= video.size) {
                if (video[i].toInt() == 0 && video[i + 1].toInt() == 0 && video[i + 2].toInt() == 1) {
                    inicios += i + 3
                    i += 3
                } else i++
            }
            val quadros = ArrayList<List<ByteArray>>()
            var atual = ArrayList<ByteArray>()
            for ((n, s) in inicios.withIndex()) {
                var e = if (n + 1 < inicios.size) inicios[n + 1] - 3 else video.size
                while (e > s && video[e - 1].toInt() == 0) e--
                val nal = video.copyOfRange(s, e)
                when (nal[0].toInt() and 31) {
                    6, 9 -> {}
                    1, 5 -> {
                        atual += nal
                        quadros += atual
                        atual = ArrayList()
                    }
                    else -> atual += nal
                }
            }
            return quadros
        }
    }
}
