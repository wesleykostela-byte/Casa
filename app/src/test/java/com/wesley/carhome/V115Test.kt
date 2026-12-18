package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * v115 (auditoria USO2-03): o recado pendente para o Jarvis do trabalho. Antes, depois de "O que você quer mandar?",
 * qualquer fala nos 60 s seguintes virava recado, mesmo depois de a conversa acabar, e saía sem confirmação.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V115Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private val ask = "O que você quer mandar para o Jarvis do trabalho?"

    @Before
    fun limpa() {
        Brain.reload(app)
        Brain.forgetWorkAsk()
        Brain.cancelPending("teste")
        Brain.cfg.jarvisNumber = ""   // sem número: mandar responde que falta o número (não abre nada)
    }

    private fun pedeRecado() = assertEquals(ask, Brain.answer("manda uma mensagem pro meu Jarvis da empresa").text)

    @Test
    fun recadoRepetidoAntesDeSair() {
        pedeRecado()
        val q = Brain.answer("a reunião de amanhã foi adiada")
        assertEquals("Vou mandar para o Jarvis do trabalho: A reunião de amanhã foi adiada. Pode mandar?", q.text)
        assertTrue(Brain.asksBack(q.text))   // a tela volta a ouvir
        assertTrue(Brain.voicePending())
        assertTrue(Brain.repliesToQuestion("pode mandar"))
        val sent = Brain.answer("pode mandar")
        assertEquals("O número do WhatsApp do Jarvis não está configurado.", sent.text)   // a ação rodou
        assertTrue(sent.leftApp)   // pode abrir o WhatsApp: a tela não volta a ouvir por cima dele
        assertFalse(Brain.voicePending())
    }

    @Test
    fun perguntaNoRecado() {
        pedeRecado()
        assertEquals(
            "Vou mandar para o Jarvis do trabalho: Quais obras estão atrasadas? Pode mandar?",
            Brain.answer("quais obras estão atrasadas?").text,
        )
    }

    @Test
    fun naoMandaNada() {
        pedeRecado()
        Brain.answer("a obra terminou")
        assertEquals("Tudo bem.", Brain.answer("não manda").text)
        assertFalse(Brain.voicePending())
        // cancelar na hora do recado também
        pedeRecado()
        assertEquals("Tudo bem, não mandei nada.", Brain.answer("cancela").text)
    }

    @Test
    fun recadoPendenteAcabaComAConversa() {
        pedeRecado()
        Brain.forgetWorkAsk()   // a janelinha fechou (tchau, toque, silêncio) ou outra conversa começou
        assertFalse(Brain.answer("a reunião foi adiada").text.startsWith(Brain.WORK_CONFIRM))

        // a pergunta "Pode mandar?" também cai quando a conversa acaba
        pedeRecado()
        Brain.answer("a obra terminou")
        assertTrue(Brain.voicePending())
        Brain.forgetWorkAsk()
        assertFalse(Brain.voicePending())
        assertFalse(Brain.answer("sim").text.startsWith("O número"))
    }

    @Test
    fun comandoNaoViraRecado() {
        pedeRecado()
        assertFalse(Brain.answer("Jarvis, abre o portão").text.startsWith(Brain.WORK_CONFIRM))
        assertFalse(Brain.voicePending())
        // e o pedido do recado acabou: a fala seguinte é normal
        assertFalse(Brain.answer("a reunião foi adiada").text.startsWith(Brain.WORK_CONFIRM))
    }

    @Test
    fun respostaDePodeMandar() {
        val opostos = setOf("abre", "abra", "abrir", "abrindo", "fecha", "feche", "fechar", "fechando")
        fun r(t: String) = Brain.classifyReply(t, false, Brain.MESSAGE_WORDS, Brain.SEND_VERBS, opostos)
        assertEquals(Brain.Reply.YES, r("sim"))
        assertEquals(Brain.Reply.YES, r("pode mandar"))
        assertEquals(Brain.Reply.YES, r("manda"))
        assertEquals(Brain.Reply.YES, r("isso, pode enviar"))
        assertEquals(Brain.Reply.NO, r("não"))
        assertEquals(Brain.Reply.NO, r("não manda"))
        assertEquals(Brain.Reply.OTHER, r("abre o portão"))
        assertEquals(Brain.Reply.OTHER, r("fecha a janela"))
        assertEquals(Brain.Reply.OTHER, r("a obra terminou ontem"))
    }

    @Test
    fun oQueEComando() {
        assertTrue(Brain.looksLikeCommand("Jarvis, abre o portão"))
        assertTrue(Brain.looksLikeCommand("fecha as janelas"))
        assertTrue(Brain.looksLikeCommand("liga o ar"))
        assertTrue(Brain.looksLikeCommand("acende a luz da sala"))
        assertTrue(Brain.looksLikeCommand("me leva pra casa"))
        assertTrue(Brain.looksLikeCommand("pausa a música"))
        // recados que começam com verbo ou falam de portão continuam sendo recados
        assertFalse(Brain.looksLikeCommand("abre uma OS para a equipe da rua nova"))
        assertFalse(Brain.looksLikeCommand("avisa que o portão da subestação quebrou"))
        assertFalse(Brain.looksLikeCommand("a reunião de amanhã foi adiada"))
        assertFalse(Brain.looksLikeCommand("liga pro fulano quando puder"))
    }
}
