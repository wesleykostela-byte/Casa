package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v107 (auditoria de 17/12, COD-03): a trava do portão caso a caso e a assinatura da Tuya com um valor conhecido. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V107Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun assinaturaDaTuyaComValorConhecido() {
        // valores calculados fora do app (Python, hmac + hashlib), pela regra da Tuya:
        // HMAC-SHA256(segredo, client_id + token + t + "MÉTODO\nsha256(corpo)\n\ncaminho"), em maiúsculas
        val t = TuyaClient("https://openapi.tuyaus.com", "idDeTeste123", "segredoDeTeste456")
        assertEquals(
            "C7DA1ABD63FF76EA7FF9F406AF753024666DCC2574898FD2F9FF6B34C0E357C1",
            t.signature(
                "POST",
                "/v1.0/iot-03/devices/dispositivo-teste/commands",
                """{"commands":[{"code":"switch_1","value":true}]}""",
                "tokenDeTeste789",
                "1700000000000",
            ),
        )
        // o pedido do token (sem token, corpo vazio)
        assertEquals(
            "18DF4EE9E7D54CA9C98E2BE09A0831547897B81280149AFAACB9E94FFBA066E0",
            t.signature("GET", "/v1.0/token?grant_type=1", "", "", "1700000000000"),
        )
    }

    @Test
    fun aberturaFalaAFraseGravadaSemCarregarAVoz() {
        // EST-09: a frase da abertura entra nas gravadas; gravada, toca sem carregar a voz
        assertTrue(Abertura.LINE in LocalTts.FIXED)
        assertFalse(LocalTts.recorded(app, "Uma frase que não é fixa."))
        LocalTts.save(app, Abertura.LINE, LocalTts.Clip(22050, floatArrayOf(0.1f, -0.1f)))
        assertTrue(LocalTts.recorded(app, Abertura.LINE))
    }

    @Test
    fun comONumeroDoJarvisSoValeONumero() {
        // SEG-07: outra conversa com o mesmo nome do Jarvis não recebe os recados do trabalho
        assertFalse(JarvisListener.matchesJarvis("Jarvis", listOf("0|5500987654321@s.whatsapp.net"), "Jarvis", "5500912345678"))
        assertFalse(JarvisListener.matchesJarvis("Jarvis", emptyList(), "Jarvis", "+55 00 91234-5678"))
        // o número certo vale, com qualquer nome
        assertTrue(JarvisListener.matchesJarvis("Assistente", listOf("0|5500912345678@s.whatsapp.net"), "Jarvis", "5500912345678"))
        // sem o número preenchido, vale o nome exato (como antes)
        assertTrue(JarvisListener.matchesJarvis("Jarvis", emptyList(), "Jarvis", ""))
    }
}
