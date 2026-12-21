package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.InetAddress
import java.net.ServerSocket
import org.robolectric.annotation.Config as RoboConfig

/** v124: a ponte da câmera no Fire Stick (Casa na TV), para quando a rede do carro tem a mesma faixa da de casa. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V124Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** O endereço da ponte: o do Tailscale, com a porta 8554 se não vier outra. */
    @Test
    fun enderecoDaPonte() {
        val t = CameraJanela.target("100.101.102.103", CameraJanela.BRIDGE_PORT)!!
        assertEquals("100.101.102.103", t.host)
        assertEquals(8554, t.port)
        assertEquals(9000, CameraJanela.target("100.101.102.103:9000", CameraJanela.BRIDGE_PORT)!!.port)
        // a câmera continua na 554
        assertEquals(554, CameraJanela.target("192.168.1.2")!!.port)
        assertEquals(
            "rtsp://100.101.102.103:8554/user=fulano_password=s3nh4-falsa&channel=0&stream=1.sdp",
            CameraJanela.rtspUrl(t, "fulano", "s3nh4-falsa"),
        )
    }

    /** O direto tem a preferência; a ponte entra quando ele não responde (a Starlink). */
    @Test
    fun porOndeAbrir() {
        val ok = CameraJanela.Probe(true, 40, "ok")
        val semRota = CameraJanela.Probe(false, 1500, "EHOSTUNREACH (No route to host)")
        assertEquals(CameraJanela.Via.DIRECT, CameraJanela.via(ok, ok))
        assertEquals(CameraJanela.Via.DIRECT, CameraJanela.via(ok, null))
        assertEquals(CameraJanela.Via.BRIDGE, CameraJanela.via(semRota, ok))
        assertEquals(CameraJanela.Via.BRIDGE, CameraJanela.via(null, ok))
        assertEquals(CameraJanela.Via.NONE, CameraJanela.via(semRota, semRota))
        assertEquals(CameraJanela.Via.NONE, CameraJanela.via(semRota, null))
    }

    /** A conferência diz se respondeu e, quando não, o motivo (vai para o registro). */
    @Test
    fun conferencia() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { s ->
            val p = CameraJanela.probe(CameraJanela.Target("127.0.0.1", s.localPort), 2_000)
            assertTrue(p.why, p.ok)
        }
        val livre = ServerSocket(0).use { it.localPort }
        val p = CameraJanela.probe(CameraJanela.Target("127.0.0.1", livre), 2_000)
        assertFalse(p.ok)
        assertTrue(p.why, p.why.isNotBlank())
    }

    /** A ponte fica só no aparelho, como o resto da câmera. */
    @Test
    fun configuracao() {
        val cfg = Config(app)
        assertEquals("", cfg.cameraBridge)
        cfg.cameraBridge = " 100.101.102.103 "
        assertEquals("100.101.102.103", Config(app).cameraBridge)
    }
}
