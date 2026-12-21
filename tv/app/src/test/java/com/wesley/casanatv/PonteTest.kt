package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/** v124: a ponte da câmera (no computador, com uma "câmera" de mentira no próprio aparelho). */
class PonteTest {
    private fun ip(s: String): InetAddress = InetAddress.getByName(s)

    /** Só o Tailscale, a rede de casa e o próprio aparelho usam a ponte. */
    @Test
    fun quemPodeUsar() {
        assertTrue(Ponte.allowed(ip("100.107.146.200")))
        assertTrue(Ponte.allowed(ip("100.64.0.1")))
        assertTrue(Ponte.allowed(ip("100.127.255.254")))
        assertFalse(Ponte.allowed(ip("100.63.0.1")))
        assertFalse(Ponte.allowed(ip("100.128.0.1")))
        assertTrue(Ponte.allowed(ip("192.168.1.50")))
        assertTrue(Ponte.allowed(ip("10.0.0.7")))
        assertTrue(Ponte.allowed(ip("127.0.0.1")))
        assertFalse(Ponte.allowed(ip("8.8.8.8")))
        assertFalse(Ponte.allowed(ip("143.0.0.1")))
        assertTrue(Ponte.allowed(ip("fd7a:115c:a1e0::1")))
        assertFalse(Ponte.allowed(ip("2001:db8::1")))
    }

    @Test
    fun enderecoDaCamera() {
        assertEquals("192.168.1.2" to 554, Ponte.parseTarget("192.168.1.2"))
        assertEquals("192.168.1.2" to 8554, Ponte.parseTarget(" 192.168.1.2:8554 "))
        assertNull(Ponte.parseTarget(""))
        assertNull(Ponte.parseTarget("192.168.1.2:porta"))
        assertNull(Ponte.parseTarget("rtsp://192.168.1.2"))
        assertNull(Ponte.parseTarget("192.168.1.2:70000"))
    }

    /** O que o carro manda chega na câmera, e o que a câmera manda chega no carro; ao fechar, a ponte fica livre. */
    @Test
    fun repassaOsDoisLados() {
        val camera = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            camera.accept().use { s ->
                val pedido = s.getInputStream().bufferedReader().readLine()
                s.getOutputStream().write("RTSP/1.0 200 OK ($pedido)\n".toByteArray())
                s.getOutputStream().flush()
                // fica mandando "vídeo" até o carro fechar
                try {
                    repeat(1000) {
                        s.getOutputStream().write(ByteArray(1024) { 7 })
                        Thread.sleep(2)
                    }
                } catch (e: Exception) { }
            }
        }
        val eventos = Collections.synchronizedList(mutableListOf<String>())
        val ponte = Ponte(0, target = { "127.0.0.1" to camera.localPort }, events = { eventos.add(it) })
        ponte.start()
        try {
            Socket().use { carro ->
                carro.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), ponte.localPort), 3_000)
                carro.soTimeout = 3_000
                carro.getOutputStream().write("OPTIONS rtsp://camera RTSP/1.0\n".toByteArray())
                carro.getOutputStream().flush()
                val resposta = carro.getInputStream().bufferedReader().readLine()
                assertEquals("RTSP/1.0 200 OK (OPTIONS rtsp://camera RTSP/1.0)", resposta)
                assertEquals(1, ponte.activeCount)
            }
            // o carro fechou: a conexão da ponte termina logo
            val ate = System.currentTimeMillis() + 5_000
            while (ponte.activeCount > 0 && System.currentTimeMillis() < ate) Thread.sleep(20)
            assertEquals(0, ponte.activeCount)
            assertTrue(eventos.toString(), eventos.any { it.contains("ligado à câmera") })
        } finally {
            ponte.stop()
            camera.close()
        }
        assertFalse(ponte.running)
    }

    /** Câmera desligada: a ponte fecha a conexão do carro (o app do carro tenta de novo e avisa) e diz o motivo. */
    @Test
    fun cameraForaDoAr() {
        val livre = ServerSocket(0).use { it.localPort }
        val eventos = Collections.synchronizedList(mutableListOf<String>())
        val ponte = Ponte(0, target = { "127.0.0.1" to livre }, events = { eventos.add(it) })
        ponte.start()
        try {
            Socket().use { carro ->
                carro.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), ponte.localPort), 3_000)
                carro.soTimeout = 8_000
                assertEquals(-1, carro.getInputStream().read())
            }
            assertTrue(eventos.toString(), eventos.any { it.contains("não atendeu") })
        } finally {
            ponte.stop()
        }
    }
}
