package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v122 (pedido do Wesley em 20/12): a câmera da garagem numa janelinha. Login e senha aqui são de mentira. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V122Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** O mesmo endereço que o VLC abre, com a imagem leve (stream=1). */
    @Test
    fun enderecoDaCamera() {
        val t = CameraJanela.target("")!!
        assertEquals("192.168.1.2", t.host)
        assertEquals(554, t.port)
        assertEquals(
            "rtsp://192.168.1.2:554/user=fulano_password=s3nh4-falsa&channel=0&stream=1.sdp",
            CameraJanela.rtspUrl(t, "fulano", "s3nh4-falsa"),
        )
        assertEquals(8554, CameraJanela.target("192.168.1.20:8554")!!.port)
        assertNull(CameraJanela.target("192.168.1.2:porta"))
        assertNull(CameraJanela.target("rtsp://192.168.1.2"))
        assertNull(CameraJanela.target("192.168.1.2:70000"))
    }

    /** O registro nunca leva o login nem a senha, nem no endereço nem solto numa mensagem de erro. */
    @Test
    fun registroSemSenha() {
        val url = CameraJanela.rtspUrl(CameraJanela.target("192.168.1.2")!!, "fulano", "s3nh4-falsa")
        val r = CameraJanela.redact("falhou ao abrir $url (senha s3nh4-falsa recusada para fulano)", "fulano", "s3nh4-falsa")
        assertFalse(r, r.contains("s3nh4-falsa"))
        assertFalse(r, r.contains("fulano"))
        assertTrue(r, r.contains("user=***_password=***"))
    }

    /** O pedido por voz, e ele não vira recado para o Jarvis do trabalho. */
    @Test
    fun pedidoPorVoz() {
        assertTrue(CameraJanela.VOICE.containsMatchIn("Jarvis, câmera da garagem"))
        assertTrue(CameraJanela.VOICE.containsMatchIn("mostra a garagem"))
        assertTrue(CameraJanela.VOICE.containsMatchIn("quero ver a garagem"))
        assertFalse(CameraJanela.VOICE.containsMatchIn("abre o portão"))
        assertFalse(CameraJanela.VOICE.containsMatchIn("liga a câmera de ré"))
        assertTrue(Brain.looksLikeCommand("câmera da garagem"))
        Brain.reload(app)
        // sem o login e a senha: diz onde configurar, e não abre
        assertEquals(CameraJanela.SAY_NOT_SET, Brain.answer("câmera da garagem").text)
        val cfg = Config(app)
        cfg.cameraLogin = "fulano"
        cfg.cameraPassword = "s3nh4-falsa"
        assertEquals("Abrindo a câmera da garagem.", Brain.answer("câmera da garagem").text)
    }

    /** As configurações: o IP com o padrão de casa, o login e a senha só no aparelho. */
    @Test
    fun configuracoes() {
        val cfg = Config(app)
        assertEquals("192.168.1.2", cfg.cameraIp)
        cfg.cameraIp = " 192.168.1.30 "
        assertEquals("192.168.1.30", cfg.cameraIp)
        cfg.cameraLogin = " fulano "
        assertEquals("fulano", cfg.cameraLogin)
        cfg.cameraPassword = "s3nh4-falsa"
        assertEquals("s3nh4-falsa", Config(app).cameraPassword)
    }
}
