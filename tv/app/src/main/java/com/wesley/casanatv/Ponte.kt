package com.wesley.casanatv

// Vindo do app "Casa na TV" (com.wesley.casatv, v124/v125 do main), que o Wesley vai apagar: a ponte agora mora no Casa.

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * v124: a ponte da câmera da garagem. Escuta numa porta do Fire Stick e repassa cada conexão, byte a byte, para a câmera
 * na rede de casa. O carro chega aqui pelo Tailscale (o endereço 100.x do Fire Stick): esse endereço nunca coincide com a
 * rede onde o carro está (a Starlink usa a mesma faixa de casa, 192.168.1.x, e por ela a câmera não era alcançada).
 *
 * - Só aceita quem vem pelo Tailscale (100.64.0.0/10 e fd7a:115c:a1e0::/48), da rede de casa ou do próprio aparelho.
 * - Só leva para a câmera configurada: não é uma passagem para qualquer lugar.
 * - O vídeo vai por TCP (o app do carro pede o RTSP com o vídeo dentro da mesma conexão), então basta repassar os bytes.
 * - Conexão parada (nada passa em nenhum sentido por [IDLE_MS]) é fechada: o carro sumiu sem avisar, e a câmera não fica
 *   mandando vídeo para ninguém.
 *
 * Não usa nada do Android (é testada no computador).
 */
class Ponte(
    private val port: Int,
    /** A câmera de agora (lida a cada conexão: trocar o IP nas configurações vale na próxima). */
    private val target: () -> Pair<String, Int>,
    /** Os acontecimentos, em português, para a tela e o registro. */
    private val events: (String) -> Unit,
    /** Quantas conexões estão abertas agora (para segurar o Wi-Fi acordado só enquanto há vídeo passando). */
    private val onActive: (Int) -> Unit = {},
) {
    @Volatile private var server: ServerSocket? = null
    private val active = AtomicInteger(0)

    val running: Boolean get() = server?.isClosed == false
    val activeCount: Int get() = active.get()

    /** A porta em que está escutando (a pedida, ou a escolhida pelo sistema quando a pedida é 0, nos testes). */
    val localPort: Int get() = server?.localPort ?: port

    @Synchronized
    fun start() {
        if (running) return
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port), 8)
        server = s
        events("ponte ligada na porta ${s.localPort}")
        thread(name = "ponte-escuta", isDaemon = true) { acceptLoop(s) }
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        try { s.close() } catch (e: IOException) { }
        events("ponte desligada")
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try {
                s.accept()
            } catch (e: IOException) {
                if (s.isClosed) break else continue
            }
            val from = c.inetAddress
            if (!allowed(from)) {
                events("recusei ${from.hostAddress}: não vem do Tailscale nem da rede de casa")
                closeQuietly(c)
                continue
            }
            if (active.get() >= MAX_CONNECTIONS) {
                events("recusei ${from.hostAddress}: já há $MAX_CONNECTIONS conexões abertas")
                closeQuietly(c)
                continue
            }
            thread(name = "ponte-conexao", isDaemon = true) { serve(c) }
        }
    }

    private fun serve(client: Socket) {
        val from = client.inetAddress.hostAddress ?: "?"
        val (host, camPort) = target()
        onActive(active.incrementAndGet())
        val started = System.currentTimeMillis()
        val camera = Socket()
        val up = AtomicLong(0)
        val down = AtomicLong(0)
        try {
            try {
                camera.connect(InetSocketAddress(host, camPort), CONNECT_MS)
            } catch (e: IOException) {
                events("$from pediu a câmera, mas ela não atendeu em $host:$camPort (${e.message ?: e.javaClass.simpleName})")
                return
            }
            for (sock in listOf(client, camera)) {
                sock.tcpNoDelay = true
                sock.keepAlive = true
            }
            events("$from ligado à câmera ($host:$camPort)")
            val lastMove = AtomicLong(System.currentTimeMillis())
            val upThread = thread(name = "ponte-subida", isDaemon = true) { pipe(client, camera, up, lastMove) }
            // o vigia: nada passando por um tempo, fecha os dois lados (o carro sumiu sem fechar)
            val watch = thread(name = "ponte-vigia", isDaemon = true) {
                try {
                    while (!client.isClosed && !camera.isClosed) {
                        Thread.sleep(WATCH_MS)
                        if (System.currentTimeMillis() - lastMove.get() > IDLE_MS) {
                            events("$from parado por ${IDLE_MS / 1000} s: fechei")
                            closeQuietly(client)
                            closeQuietly(camera)
                        }
                    }
                } catch (e: InterruptedException) { }
            }
            pipe(camera, client, down, lastMove)
            // um lado terminou: fecha os dois (o outro sai do read na hora)
            closeQuietly(client)
            closeQuietly(camera)
            upThread.join(2_000L)
            watch.interrupt()
        } finally {
            closeQuietly(client)
            closeQuietly(camera)
            val left = active.decrementAndGet()
            onActive(left)
            val secs = (System.currentTimeMillis() - started) / 1000
            if (up.get() + down.get() > 0) {
                events("$from fechou depois de $secs s (${kb(down.get())} da câmera, ${kb(up.get())} do carro)")
            }
        }
    }

    private fun pipe(from: Socket, to: Socket, count: AtomicLong, lastMove: AtomicLong) {
        val buf = ByteArray(BUFFER)
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                count.addAndGet(n.toLong())
                lastMove.set(System.currentTimeMillis())
            }
        } catch (e: IOException) {
            // um dos lados fechou
        }
    }

    companion object {
        /** A porta padrão da ponte (a da câmera é a 554; esta não precisa de permissão especial). */
        const val DEFAULT_PORT = 8554
        const val MAX_CONNECTIONS = 4
        const val CONNECT_MS = 5_000
        const val IDLE_MS = 20_000L
        private const val WATCH_MS = 2_000L
        private const val BUFFER = 16 * 1024

        /** Quem pode usar a ponte: o Tailscale, a rede de casa (endereços privados) e o próprio aparelho. */
        fun allowed(a: InetAddress): Boolean {
            if (a.isLoopbackAddress) return true
            val b = a.address
            if (b.size == 4) {
                val o0 = b[0].toInt() and 0xff
                val o1 = b[1].toInt() and 0xff
                // Tailscale: 100.64.0.0/10
                if (o0 == 100 && o1 in 64..127) return true
                // a rede de casa: 10/8, 172.16/12, 192.168/16
                return a.isSiteLocalAddress
            }
            if (b.size == 16) {
                // Tailscale: fd7a:115c:a1e0::/48
                val prefix = byteArrayOf(0xfd.toByte(), 0x7a, 0x11, 0x5c, 0xa1.toByte(), 0xe0.toByte())
                return prefix.indices.all { b[it] == prefix[it] }
            }
            return false
        }

        /** O endereço da câmera digitado: "192.168.1.2" ou "192.168.1.2:554". Null = não é um endereço. */
        fun parseTarget(text: String, defaultPort: Int = 554): Pair<String, Int>? {
            val t = text.trim()
            if (t.isEmpty()) return null
            val host = t.substringBefore(':').trim()
            val port = if (t.contains(':')) t.substringAfter(':').trim().toIntOrNull() ?: return null else defaultPort
            if (host.isEmpty() || port !in 1..65535 || !host.matches(Regex("[A-Za-z0-9.\\-]+"))) return null
            return host to port
        }

        private fun kb(bytes: Long): String = if (bytes >= 1_048_576) "%.1f MB".format(bytes / 1_048_576.0) else "${bytes / 1024} KB"

        private fun closeQuietly(s: Socket) {
            try { s.close() } catch (e: IOException) { }
        }
    }
}
