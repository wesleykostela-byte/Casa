package com.wesley.carhome

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 85 (auditoria de 13/12, 23h): as respostas às perguntas do app, a despedida, o cancelamento que não pegava,
 * a chave da inicialização automática sem leitura do carro, a hora da Tuya e o registro sem endereço nem coordenadas.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V85Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun reply(text: String, close: Boolean, about: Set<String> = Brain.GATE_WORDS) = Brain.classifyReply(text, close, about)

    /** Só uma resposta curta conta como sim; a primeira palavra não basta mais. */
    @Test
    fun respostaCurtaEhSim() {
        for (t in listOf("sim", "Sim!", "pode", "pode sim", "pode abrir", "abre", "abre aí", "Abre o portão, por favor", "claro que sim",
            "ok", "beleza", "tá bom", "com certeza", "isso mesmo", "Jarvis, pode abrir o portão de casa", "aham", "manda ver")) {
            assertEquals(t, Brain.Reply.YES, reply(t, close = false))
        }
        for (t in listOf("pode fechar", "fecha", "fecha o portão", "pode fechar sim", "fechar")) {
            assertEquals(t, Brain.Reply.YES, reply(t, close = true))
        }
    }

    /** "abre o Spotify" com a pergunta do portão no ar não aciona o portão (antes acionava). */
    @Test
    fun outroPedidoNaoEhSim() {
        for (t in listOf("abre o Spotify", "abre o Waze", "pode tocar uma música", "manda uma mensagem pra Ana",
            "vai pra casa da minha mãe", "abre o portão e liga a luz da garagem", "como está o tempo", "obrigado", "hum")) {
            assertEquals(t, Brain.Reply.OTHER, reply(t, close = false))
        }
        // na pergunta de fechar o portão, "fecha a janela" é outro pedido (a janela do carro)
        assertEquals(Brain.Reply.OTHER, reply("fecha a janela", close = true))
        // o verbo contrário segue o caminho normal
        assertEquals(Brain.Reply.OTHER, reply("não, abre", close = true))
        assertEquals(Brain.Reply.OTHER, reply("fecha", close = false))
        // dá para entender dos dois jeitos: fica com o caminho normal
        assertEquals(Brain.Reply.OTHER, reply("não, pode abrir", close = false))
    }

    @Test
    fun respostaCurtaEhNao() {
        for (t in listOf("não", "Não.", "agora não", "melhor não", "não precisa", "pode deixar", "deixa", "deixa aberto",
            "não fecha", "isso não", "nada", "cancela", "não, obrigado", "claro que não", "de jeito nenhum", "deixa que eu fecho")) {
            assertEquals(t, Brain.Reply.NO, reply(t, close = true))
        }
        assertEquals(Brain.Reply.NO, reply("não abre", close = false))
        assertEquals(Brain.Reply.NO, reply("deixa fechado", close = false))
    }

    /** O assunto vem da pergunta: janela do carro e rota têm as palavras delas. */
    @Test
    fun assuntoDaPergunta() {
        val janela = Brain.objectsFor("Atenção: ficou aberta a janela do motorista. Quer que eu feche a janela?")
        assertEquals(Brain.WINDOW_WORDS, janela)
        assertEquals(Brain.Reply.YES, reply("fecha a janela", close = true, about = janela))
        assertEquals(Brain.Reply.YES, reply("pode fechar as janelas", close = true, about = janela))
        val rota = Brain.objectsFor(SaidaDeCasa.QUESTION)
        assertEquals(Brain.ROUTE_WORDS, rota)
        assertEquals(Brain.Reply.YES, reply("abre o Waze", close = false, about = rota))
        assertEquals(Brain.Reply.OTHER, reply("abre o portão", close = false, about = rota))
        assertEquals(Brain.GATE_WORDS, Brain.objectsFor(GateAuto.ASK_OPEN))
    }

    /** A pergunta pela voz: "pode fechar" responde; uma fala qualquer gasta a voz, mas o sinal de luz segue valendo. */
    @Test
    fun perguntaPelaVoz() {
        Brain.reload(app)
        Brain.cfg.gateFlashYes = false
        var ran = 0
        Brain.askConfirm("Quer que eu feche o portão?", close = true, flash = true) { ran++; "Fechando." }
        assertTrue(Brain.voicePending())
        assertTrue(Brain.repliesToQuestion("pode fechar"))
        assertTrue(Brain.repliesToQuestion("deixa"))
        assertFalse(Brain.repliesToQuestion("tchau"))
        assertEquals("Fechando.", Brain.answer("pode fechar").text)
        assertEquals(1, ran)
        assertFalse(Brain.voicePending())

        Brain.askConfirm("Quer que eu abra o portão?", close = false, flash = true) { ran++; "Abrindo." }
        Brain.answer("abre o Spotify")
        assertEquals(1, ran) // não abriu o portão
        assertFalse(Brain.voicePending()) // a voz gastou a pergunta
        assertTrue(Brain.hasQuestion()) // o sinal de luz ainda vale
        assertFalse(Brain.repliesToQuestion("sim"))

        // despedida com a pergunta no ar: nem a voz nem o sinal de luz acionam depois
        Brain.askConfirm("Quer que eu abra o portão?", close = false, flash = true) { ran++; "Abrindo." }
        val id = Brain.questionId()
        Brain.cancelPending("despedida")
        assertFalse(Brain.hasQuestion())
        Brain.confirmByFlash(app, id)
        Brain.answer("sim")
        assertEquals(1, ran)
        Brain.cfg.gateFlashYes = true
    }

    /** O registro não leva coordenadas nem o endereço do trabalho. */
    @Test
    fun registroSemEnderecoNemCoordenadas() {
        val work = listOf("Avenida das Torres, 1234, Centro, Cidade Teste")
        assertEquals("o carro está em <coordenadas> agora", Brain.forLog("o carro está em -1.50123, -2.50456 agora", work))
        assertEquals("latitude <coordenada>", Brain.forLog("latitude -1.50123", work))
        assertEquals("Salvei o trabalho em <trabalho>.", Brain.forLog("Salvei o trabalho em Avenida das Torres, 1234, Centro, Cidade Teste.", work))
        assertTrue(Brain.askedForLog("o endereço do trabalho é rua das flores 120", work).contains("não vai para o registro"))
        assertEquals("me leva pro trabalho", Brain.askedForLog("me leva pro trabalho", work))
        assertEquals("abre o portão", Brain.askedForLog("abre o portão", work))
    }

    private fun reading(speed: Double?, gear: String?, power: Int? = 3): CarState {
        val o = JSONObject()
        speed?.let { o.put("velocidade", it) }
        gear?.let { o.put("marcha", it) }
        power?.let { o.put("energia", it) }
        return CarState(o)
    }

    /** A chave da BYD só é mexida sozinha com uma leitura de agora dizendo parado em P (antes, sem leitura, ia em frente). */
    @Test
    fun chaveDaBydSoParadoEmP() {
        val p = reading(0.0, "P")
        val now = p.gotAt + 1_000L
        assertNull(InicioAutomatico.blockedBy(listOf(p), now, manual = false))
        assertNotNull(InicioAutomatico.blockedBy(emptyList(), now, manual = false))
        // leitura velha não vale
        assertNotNull(InicioAutomatico.blockedBy(listOf(p), p.gotAt + 60_000L, manual = false))
        // sem velocidade ou sem marcha, não vai
        assertNotNull(InicioAutomatico.blockedBy(listOf(reading(null, "P")), now, manual = false))
        assertNotNull(InicioAutomatico.blockedBy(listOf(reading(0.0, null)), now, manual = false))
        // andando ou fora de P, nunca
        assertNotNull(InicioAutomatico.blockedBy(listOf(reading(40.0, "D")), now, manual = false))
        assertNotNull(InicioAutomatico.blockedBy(listOf(reading(0.0, "D")), now, manual = false))
        assertNotNull(InicioAutomatico.blockedBy(listOf(reading(40.0, "D")), now, manual = true))
        // carro desligado (acessórios): pode
        assertNull(InicioAutomatico.blockedBy(listOf(reading(null, null, power = 0)), now, manual = false))
        // pelo botão, sem leitura nenhuma, pode
        assertNull(InicioAutomatico.blockedBy(emptyList(), now, manual = true))
        // relógio da central voltando (a atualização "no futuro"): a conferência pode tentar
        assertTrue(InicioAutomatico.checkAllowed(-3_600_000L))
        assertFalse(InicioAutomatico.checkAllowed(5_000L))
    }

    /** A Tuya recusa a hora errada: o app aprende a diferença pela hora das respostas (só a partir de 1 minuto). */
    @Test
    fun horaDaTuya() {
        val t = TuyaClient("https://example.invalid", "id", "segredo")
        assertFalse(t.learnClock(0L))
        assertFalse(t.learnClock(1_000_000L + 5_000L, localNow = 1_000_000L))
        assertEquals(0L, t.clockOffsetMs())
        assertTrue(t.learnClock(1_000_000L + 3_600_000L, localNow = 1_000_000L))
        assertEquals(3_600_000L, t.clockOffsetMs())
        assertFalse(t.learnClock(5_000_000L + 3_601_000L, localNow = 5_000_000L))
        assertTrue(t.learnClock(9_000_000L, localNow = 9_000_000L))
        assertEquals(0L, t.clockOffsetMs())
    }

    /** A ré logo depois de ligar a central pergunta (o relógio novo começa perto de zero). */
    @Test
    fun reNaPartidaPergunta() {
        var m = GateAuto.Mem()
        val (m1, a1) = GateAuto.decide(m, 30_000L, "P", 10f, 100f, askOpen = true, askClose = true)
        m = m1
        assertEquals(GateAuto.Act.NONE, a1)
        val (_, a2) = GateAuto.decide(m, 31_000L, "R", 10f, 100f, askOpen = true, askClose = true)
        assertEquals(GateAuto.Act.ASK_OPEN, a2)
    }

    /** Cancelado antes de começar: nenhuma chamada à API e nenhuma ferramenta. */
    @Test
    fun conversaCanceladaNemComeca() {
        val c = ClaudeClient("chave-de-teste", "modelo")
        var tools = 0
        try {
            c.chat("abre o portão", JSONArray(), ClaudeClient.Prompt("", ""), false, null, stop = { true }) { _, _ -> tools++; "" }
            fail("devia ter cancelado")
        } catch (e: java.io.IOException) {
            assertEquals("Canceled", e.message)
        }
        assertEquals(0, tools)
        c.reset() // não trava esperando nada
    }
}
