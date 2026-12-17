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

    /** Casa de mentira (coordenadas fictícias, como nos outros testes). */
    private val home = 1.5 to 2.5
    private fun fix(lat: Double, lon: Double, accuracy: Float = 8f) = CarLocation.Fix(lat, lon, accuracy, 2_000L, "gps")

    @Test
    fun portaoSoComACasaSalvaEPerto() {
        // sem a casa salva: travado (antes ficava liberado de qualquer distância)
        Brain.gateDecision(close = false, home = null, fix = fix(1.5, 2.5), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.startsWith("Não abri o portão: a casa não está salva"))
            assertTrue(it.warn)
        }
        // sem a casa salva, mas liberado de longe com o PIN: vale, e gasta um comando de longe
        Brain.gateDecision(close = false, home = null, fix = null, radius = 150, left = 2).let {
            assertTrue(it.allowed)
            assertTrue(it.remote)
        }
        // em casa, com GPS bom: vale, sem gastar comando de longe
        Brain.gateDecision(close = false, home = home, fix = fix(1.5002, 2.5), radius = 150, left = 0).let {
            assertTrue(it.log, it.allowed)
            assertFalse(it.remote)
            assertTrue(it.log, it.log.startsWith("distância de casa: 22 m (limite 150 m"))
        }
        // em casa e liberado de longe: vale pela distância (o comando de longe fica guardado)
        Brain.gateDecision(close = false, home = home, fix = fix(1.5002, 2.5), radius = 150, left = 1).let {
            assertTrue(it.allowed)
            assertFalse(it.remote)
        }
        // longe (uns 1,1 km): não vale
        Brain.gateDecision(close = true, home = home, fix = fix(1.51, 2.5), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.startsWith("Não fechei o portão: você está a "))
            assertTrue(it.log, it.log.endsWith(": não aciono"))
        }
        // longe, mas liberado de longe: vale
        Brain.gateDecision(close = true, home = home, fix = fix(1.51, 2.5), radius = 150, left = 1, until = " até 10:00").let {
            assertTrue(it.allowed)
            assertTrue(it.remote)
            assertEquals("longe de casa, mas liberado de longe: fechar (1 comando(s) até 10:00)", it.log)
        }
        // sem GPS: travado, a não ser liberado de longe
        Brain.gateDecision(close = false, home = home, fix = null, radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.contains("sem sinal de GPS"))
        }
        assertTrue(Brain.gateDecision(close = false, home = home, fix = null, radius = 150, left = 1).allowed)
        // posição imprecisa (rede de celular): não vale, mesmo com o centro dela em casa
        Brain.gateDecision(close = false, home = home, fix = fix(1.5, 2.5, accuracy = 400f), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.contains("imprecisa"))
            assertTrue(it.log, it.log.endsWith(": posição imprecisa, não aciono"))
        }
        // na borda do raio: vale até o limite, não depois
        assertTrue(Brain.gateDecision(close = false, home = home, fix = fix(1.5013, 2.5), radius = 150, left = 0).allowed)
        assertFalse(Brain.gateDecision(close = false, home = home, fix = fix(1.5014, 2.5), radius = 150, left = 0).allowed)
    }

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
