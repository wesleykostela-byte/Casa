package com.wesley.casanatv

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Um servidor de página bem pequeno, só na rede de casa e só enquanto a tela Configurar está aberta: o celular abre a
 * página, preenche e manda. Todo envio precisa do código de 6 números que aparece na TV.
 */
class Servidor(
    private val porta: Int,
    private val trata: (metodo: String, caminho: String, corpo: String) -> Pair<Int, String>,
) {
    @Volatile private var sock: ServerSocket? = null

    fun iniciar() {
        if (sock != null) return
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(porta))
        sock = s
        thread(name = "servidor-configurar", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) { atender(c) }
            }
        }
    }

    fun parar() {
        try { sock?.close() } catch (e: Exception) { }
        sock = null
    }

    private fun linha(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
            if (out.size() > 8192) return null
        }
        return out.toString("UTF-8")
    }

    private fun atender(c: Socket) {
        try {
            c.use { sk ->
                sk.soTimeout = 20_000
                val input = sk.getInputStream().buffered()
                val primeira = linha(input) ?: return
                val partes = primeira.split(' ')
                if (partes.size < 2) return
                val metodo = partes[0].uppercase()
                val caminho = partes[1]
                var tamanho = 0
                var cabecalhos = 0
                while (true) {
                    val h = linha(input) ?: break
                    if (h.isEmpty()) break
                    if (++cabecalhos > 60) return
                    if (h.startsWith("content-length:", true)) tamanho = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                if (tamanho > MAX_CORPO) {
                    responder(sk, 413, "<p>Grande demais.</p>")
                    return
                }
                val corpo = ByteArray(tamanho)
                var lidos = 0
                while (lidos < tamanho) {
                    val n = input.read(corpo, lidos, tamanho - lidos)
                    if (n < 0) break
                    lidos += n
                }
                val (codigo, html) = try {
                    trata(metodo, caminho, String(corpo, 0, lidos, Charsets.UTF_8))
                } catch (e: Exception) {
                    Log.w("servidor", "erro: ${e.javaClass.simpleName}")
                    500 to Pagina.mensagem("Deu erro", "A TV não conseguiu tratar o pedido: ${e.javaClass.simpleName}.")
                }
                responder(sk, codigo, html)
            }
        } catch (e: Exception) {
            Log.w("servidor", "conexão: ${e.javaClass.simpleName}")
        }
    }

    private fun responder(sk: Socket, codigo: Int, html: String) {
        val corpo = html.toByteArray(Charsets.UTF_8)
        val texto = when (codigo) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; 413 -> "Payload Too Large"; else -> "Error" }
        val cab = "HTTP/1.1 $codigo $texto\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${corpo.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        val out = sk.getOutputStream()
        out.write(cab.toByteArray(Charsets.US_ASCII))
        out.write(corpo)
        out.flush()
    }

    companion object {
        const val PORTA = 8080
        private const val MAX_CORPO = 32 * 1024

        /** O IP da TV na rede de casa (192.168.x.x), ou null se ela não estiver conectada. */
        fun ipLocal(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}
