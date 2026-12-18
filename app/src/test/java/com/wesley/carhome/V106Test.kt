package com.wesley.carhome

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v106 (auditoria de 17/12): o portão pelo sinal de luz, a câmera de ré livre, o painel só em P e o resto do lote 1. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V106Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun portaoPeloSinalSoNoMomentoCerto() {
        // chegando devagar: vale
        assertNull(GateFlash.context(20.0, "D", 120f, approaching = true, stillAtHome = false))
        // saindo de ré: vale
        assertNull(GateFlash.context(4.0, "R", 30f, approaching = false, stillAtHome = true))
        // logo depois de sair de casa (parado em casa há pouco, ainda em D devagar): vale
        assertNull(GateFlash.context(12.0, "D", 170f, approaching = false, stillAtHome = true))
        // passando rápido pela rua de casa, piscando para alguém: não vale
        assertEquals("a 50 km/h", GateFlash.context(50.0, "D", 150f, approaching = true, stillAtHome = false))
        // passando devagar sem estar chegando nem saindo: não vale
        assertNotNull(GateFlash.context(20.0, "D", 150f, approaching = false, stillAtHome = false))
        // sem a velocidade: não vale (v116: nem bem na frente do portão; de ré, sim)
        assertNotNull(GateFlash.context(null, null, 120f, approaching = true, stillAtHome = false))
        assertNotNull(GateFlash.context(null, null, 40f, approaching = false, stillAtHome = false))
        assertNull(GateFlash.context(null, "R", 40f, approaching = false, stillAtHome = false))
    }

    @Test
    fun umComandoPorVezESemRepetirLogoDepois() {
        assertFalse(GateFlash.quiet(busy = true, doneAt = 0L, now = 100_000L))
        assertFalse(GateFlash.quiet(busy = false, doneAt = 90_000L, now = 100_000L))
        assertTrue(GateFlash.quiet(busy = false, doneAt = 60_000L, now = 100_000L))
        assertTrue(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L))
    }

    @Test
    fun chegandoPelaDistancia() {
        val now = 1_000_000L
        // v116: a distância caindo agora (de 4 a 12 s antes, mais longe): chegando
        assertTrue(HomeWatch.approachingIn(listOf(now - 11_000L to 160f, now - 6_000L to 140f, now - 1_000L to 120f), now))
        // parado no mesmo lugar: não
        assertFalse(HomeWatch.approachingIn(listOf(now - 11_000L to 125f, now - 6_000L to 122f, now - 1_000L to 120f), now))
        // indo embora: não
        assertFalse(HomeWatch.approachingIn(listOf(now - 11_000L to 50f, now - 1_000L to 120f), now))
        // a posição mais nova é velha (mais de 15 s): não sabe
        assertFalse(HomeWatch.approachingIn(listOf(now - 30_000L to 300f, now - 20_000L to 120f), now))
        assertFalse(HomeWatch.approachingIn(emptyList(), now))
    }

    @Test
    fun simPelaLuzAltaSoComSinalCurto() {
        // acesa por 0,4 s e apagou: é um sinal
        assertTrue(FlashYes.shortFlashEnded(1, 0, riseAt = 10_000L, at = 10_400L))
        // ligou a luz alta e deixou (5 s): não é resposta
        assertFalse(FlashYes.shortFlashEnded(1, 0, riseAt = 10_000L, at = 15_000L))
        // não viu acender (já estava acesa antes da pergunta): não conta
        assertFalse(FlashYes.shortFlashEnded(1, 0, riseAt = 0L, at = 15_000L))
        assertFalse(FlashYes.shortFlashEnded(0, 1, riseAt = 10_000L, at = 10_100L))
        assertEquals(20_000L, FlashYes.WINDOW_MS)
    }

    @Test
    fun painelSoParadoEmP() {
        assertTrue(Painel.parkedForPanel("P", 0.0, true))
        assertFalse(Painel.parkedForPanel("D", 0.0, true))
        assertFalse(Painel.parkedForPanel("R", 0.0, true))
        assertFalse(Painel.parkedForPanel("P", 8.0, true))
        assertFalse(Painel.parkedForPanel("P", 0.0, false))
        assertFalse(Painel.parkedForPanel(null, null, null))
    }

    @Test
    fun calibragemRecomecaAContaDoPneu() {
        // os quatro esquentando juntos (+20 kPa, uns 3 psi): não é calibragem
        assertFalse(PneusLog.calibrated(listOf(230, 230, 228, 229), listOf(250, 250, 248, 249)))
        // um pneu esvaziado à mão (-14 kPa, uns 2 psi) e os outros iguais: calibragem
        assertTrue(PneusLog.calibrated(listOf(250, 250, 248, 249), listOf(250, 250, 248, 235)))
        // um pneu calibrado para cima
        assertTrue(PneusLog.calibrated(listOf(230, 230, 228, 212), listOf(230, 230, 228, 229)))
        // variação pequena de leitura: não
        assertFalse(PneusLog.calibrated(listOf(230, 230, 228, 229), listOf(231, 229, 228, 226)))
        // sem leituras suficientes: não
        assertFalse(PneusLog.calibrated(listOf(null, null, 228, 229), listOf(null, null, 210, 229)))
    }

    @Test
    fun aConversaQueCaiContaOQueJaFoiFeito() {
        assertEquals("Abrindo o portão. Depois disso, perdi a conexão.", Brain.actionsSummary(listOf("Abrindo o portão."), cancelled = false))
        assertEquals("Portão acionado. Luz da sala ligada. Depois disso, parei.", Brain.actionsSummary(listOf("Portão acionado.", "Luz da sala ligada"), cancelled = true))
    }

    @Test
    fun depoisDeUmaPesquisaNadaQueMexeNoMundo() {
        assertTrue(ClaudeClient.actsOnWorld("abrir_portao", JSONObject()))
        assertTrue(ClaudeClient.actsOnWorld("janelas_do_carro", JSONObject().put("acao", "abrir")))
        assertTrue(ClaudeClient.actsOnWorld("enviar_ao_jarvis", JSONObject().put("mensagem", "oi")))
        assertTrue(ClaudeClient.actsOnWorld("trabalho_e_saida", JSONObject().put("acao", "apagar")))
        assertFalse(ClaudeClient.actsOnWorld("trabalho_e_saida", JSONObject().put("acao", "consultar")))
        assertFalse(ClaudeClient.actsOnWorld("previsao_do_tempo", JSONObject()))
        assertFalse(ClaudeClient.actsOnWorld("estado_do_portao", JSONObject()))
    }

    @Test
    fun comPinOTextoColadoNaoMudaACasa() {
        val cfg = Config(app)
        cfg.setHome(1.5, 2.5)
        cfg.homeRadius = 300
        cfg.setGatePin("4321")   // v116: com PIN, a proteção vale sozinha
        val keys = cfg.importFields("casa_coordenadas=1.6, 2.6\nportao_raio=900\nmodelo=claude-haiku-5-5")
        assertEquals(listOf("casa_coordenadas", "portao_raio"), cfg.gateAreaSkipped.toList())
        assertTrue("modelo" in keys)
        assertEquals("1.500000, 2.500000", cfg.homeText)
        assertEquals(300, cfg.homeRadius)
        // a mesma casa (só formatada diferente) não conta como mudança
        cfg.importFields("casa_coordenadas=1.5000001, 2.5000001")
        assertTrue(cfg.gateAreaSkipped.isEmpty())
        // com o PIN digitado na tela (ou sem PIN): muda como antes, e o raio tem teto de 1 km
        cfg.gatePinOk = true
        cfg.importFields("portao_raio=50000")
        assertEquals(1_000, cfg.homeRadius)
        cfg.gatePinOk = false
        cfg.put("gate_pin_hash", "")
        cfg.clearHome()
    }

    @Test
    fun registroMaisLimpo() {
        // par de coordenadas com 3 casas, telefone fixo com DDD, rodovia: saem; o milhar (1.230 km) e datas ficam
        val out = Registro.scrub("perto de 1.234, -2.345; fixo (00) 3222-1234; Rodovia Exemplo, km 3; 1.230 km; 20261216")
        assertTrue(out, out.contains("(posição), (posição)"))
        assertTrue(out, out.contains("(telefone)"))
        assertTrue(out, out.contains("(endereço)"))
        assertTrue(out, out.contains("1.230 km"))
        assertTrue(out, out.contains("20261216"))
        assertEquals("senha=***", Registro.redact("senha=abc12345"))
        assertEquals("a senha errada", Registro.redact("a senha errada"))
    }

    @Test
    fun soOAppAbreJaOuvindo() {
        val i = android.content.Intent().putExtra(MainActivity.EXTRA_LISTEN, true)
        assertFalse(MainActivity.listenAllowed(i))
        assertFalse(MainActivity.listenAllowed(android.content.Intent(i).putExtra(MainActivity.EXTRA_LISTEN_TOKEN, "chute")))
        assertTrue(MainActivity.listenAllowed(android.content.Intent(i).putExtra(MainActivity.EXTRA_LISTEN_TOKEN, MainActivity.LISTEN_TOKEN)))
    }

    @Test
    fun tuyaSoDataCentersConhecidos() {
        assertEquals("https://openapi.tuyaeu.com", Config.regionUrl("https://openapi.tuyaeu.com/"))
        assertEquals(Config.REGIONS[0].second, Config.regionUrl("https://site-de-outra-pessoa.com"))
    }

    @Test
    fun tanqueBaixoDizQueAAutonomiaEDaByd() {
        assertEquals(
            "Atenção: o tanque está com 12%, cerca de 6 litros. Pela BYD, dá uns 70 km com o combustível.",
            CarWatch.fuelWarning(12, 70),
        )
    }

    @Test
    fun prazoDoPedidoSaiAntesDeExecutar() {
        val (parts, prazo) = CarHelper.splitDeadline(listOf("tk", "ar", "temp", "22", "${CarHelper.DEADLINE}1734451200000"))
        assertEquals(listOf("tk", "ar", "temp", "22"), parts)
        assertEquals(1734451200000L, prazo)
        // sem prazo (app antigo): o pedido fica igual
        assertEquals(listOf("tk", "ler") to 0L, CarHelper.splitDeadline(listOf("tk", "ler")))
        assertEquals(emptyList<String>() to 0L, CarHelper.splitDeadline(emptyList()))
        // prazo ilegível: sai do pedido, mas não vale como prazo
        assertEquals(listOf("tk", "ler") to 0L, CarHelper.splitDeadline(listOf("tk", "ler", "${CarHelper.DEADLINE}xyz")))
    }

    @Test
    fun falhaFicaNoRegistroSemLotar() {
        Falhas.reset()
        parte("teste-falha") { throw IllegalStateException("quebrou de propósito") }
        val first = Falhas.lastLine.orEmpty()
        assertTrue(first, first.startsWith("teste-falha: IllegalStateException: quebrou de propósito ("))
        // a segunda, logo depois, não entra (no máximo uma vez a cada 10 minutos por parte)
        parte("teste-falha") { throw IllegalStateException("de novo") }
        assertEquals(first, Falhas.lastLine)
        // o erro não sai da parte
        var depois = false
        parte("outra") { error("x") }
        depois = true
        assertTrue(depois)
    }
}
