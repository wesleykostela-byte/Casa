import com.wesley.jarvisagente.Dictation
import com.wesley.jarvisagente.LiveText
import com.wesley.jarvisagente.VoiceMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Voz em tempo real (Gemini): frase cortada no meio, fala que ninguém pediu e pedido repetido (v1.0.18, log de 22/12). */
class LiveTextTest {

    private fun espera(f: String) { val c = LiveText.cut(f); assertNotNull("deveria esperar o resto: $f", c); assertNull("não deveria agir já: $f", c!!.now) }
    private fun inteira(f: String) = assertNull("é uma frase inteira: $f", LiveText.cut(f))

    @Test
    fun fraseQueParouNoMeio() {
        for (f in listOf("colocar o log para", "abre o", "liga a", "manda para", "manda mensagem para o Pedro dizendo que", "pesquisa sobre",
            "digita vou chegar às", "coloca um alarme para as", "coloca um alarme para as sete e", "coloca o volume em vinte e", "abre o WhatsApp e manda para",
            "eu quero que você", "eu queria", "agora vamos", "manda um", "abre a minha", "vai até", "manda mensagem para o Pedro e",
            "digita bom dia e", "clica no", "Colocar o log para…")) espera(f)
    }

    @Test
    fun fraseInteira() {
        for (f in listOf("para", "para tudo", "jarvis para", "não", "sim", "eu quero", "abre o WhatsApp", "volta", "aumenta mais", "aumenta o volume em 20",
            "clica na letra a", "clica na opção e", "clica no um", "número um", "coloca o volume em vinte e um", "clica em Sobre", "abre o To Do", "por quê",
            "me diz por quê", "clica em Inscrever-se", "liga o Wi-Fi", "compartilhar logar", "digita isso é um teste", "abre essa", "que horas são",
            "manda beleza para o Pedro", "tchau", "não é para", "canal e",
            "abre youtube.com", "esse e-mail aí, o que que é?", "o que que é", "vê se dá", "reserva uma mesa para nós", "coloca o volume em 20")) inteira(f)
    }

    /** O fim solto não diz nada: o começo já é um comando inteiro e roda na hora. */
    @Test
    fun fazJaOQueEstaInteiro() {
        assertEquals("Abre o app do Jarvis", LiveText.cut("Abre o app do Jarvis e vamos")?.now)
        assertEquals("abre o WhatsApp", LiveText.cut("abre o WhatsApp e")?.now)
        assertEquals("liga o Wi-Fi", LiveText.cut("liga o Wi-Fi e aí")?.now)
        assertEquals("vai pra tela inicial", LiveText.cut("vai pra tela inicial, e depois")?.now)
        // estes mudam com o que vier depois, ou não dão para desfazer
        assertNull(LiveText.cut("apaga essa mensagem e")!!.now)
        assertNull(LiveText.cut("aumenta o volume e")!!.now)
    }

    @Test
    fun emendaOsPedacos() {
        // o caso do log: "colocar o log para" + "Compartilhar logar"
        assertEquals("Compartilhar logar", LiveText.join("colocar o log para", "Compartilhar logar"))
        assertEquals("abre o WhatsApp", LiveText.join("abre o", "WhatsApp"))
        assertEquals("manda para o Pedro", LiveText.join("manda para", "o Pedro"))
        assertEquals("pesquisa sobre fita de LED", LiveText.join("pesquisa sobre", "fita de LED"))
        assertEquals("coloca um alarme para as sete e meia", LiveText.join("coloca um alarme para as sete e", "meia"))
        assertEquals("digita vou chegar às oito horas", LiveText.join("digita vou chegar às", "oito horas"))
        assertEquals("digita: Levo o bolo e chego às oito", LiveText.join("digita: Levo o bolo e", "acrescenta: Chego às oito"))
        assertEquals("digita: Levo o bolo e chego às oito", LiveText.join("digita: Levo o bolo e", "digita: chego às oito"))
        assertEquals("digita: Vou chegar às oito horas", LiveText.join("digita: Vou chegar às", "Oito horas"))
        assertEquals("digita: Vou chegar às oito horas", LiveText.join("digita: Vou chegar às", "acrescenta: às oito horas"))
        assertEquals("digita: Vou com o Pedro", LiveText.join("digita: Vou com o", "digita: Pedro"))
        assertEquals("digita bom dia e envia", LiveText.join("digita bom dia e", "envia"))
        assertEquals("digita bom dia e abre o WhatsApp", LiveText.join("digita bom dia e", "abre o WhatsApp"))
        // a palavra da emenda veio nas duas partes
        assertEquals("manda para o Pedro que eu chego", LiveText.join("manda para o", "para o Pedro que eu chego"))
        // o Gemini mandou a frase inteira
        assertEquals("colocar o log para compartilhar no Claude", LiveText.join("colocar o log para", "colocar o log para compartilhar no Claude"))
        // o começo já foi feito e a frase veio inteira de novo: só o que falta
        assertEquals("manda oi para o Pedro", LiveText.without("abre o WhatsApp", "Abre o WhatsApp e manda oi para o Pedro"))
        assertEquals("abre o YouTube", LiveText.without("abre o WhatsApp", "abre o YouTube"))
        assertEquals("abre o WhatsApp", LiveText.without("abre o WhatsApp", "abre o WhatsApp"))
        // desistiu do começo e pediu outra coisa
        assertEquals("abre o YouTube", LiveText.join("manda para", "abre o YouTube"))
    }

    /** O texto que o usuário vai ditando em pedaços, como fica no campo. */
    @Test
    fun textoDitadoEmPedacos() {
        fun campo(antes: String, pedaco: String): String {
            val p = LiveText.glue(antes, pedaco)
            val a = if (p.startsWith(".")) antes.trimEnd(' ') else antes
            return Dictation.insert(a, a.length, a.length, p).first
        }
        // o caso do log
        assertEquals("Isso é um teste. Está sendo digitado pelo Jarvis do tablet", campo("Isso é um teste", "Está sendo digitado pelo Jarvis do tablet"))
        assertEquals("Isso é um teste. Está sendo digitado pelo Jarvis", campo("Isso é um teste ", "Está sendo digitado pelo Jarvis"))
        assertEquals("Isso é um teste digitado pelo Jarvis", campo("Isso é um teste", "digitado pelo Jarvis"))
        assertEquals("Vou chegar às oito", campo("Vou chegar às", "Oito"))
        assertEquals("Vou falar com Pedro", campo("Vou falar com", "Pedro"))
        assertEquals("Bom dia, eu chego às oito", campo("Bom dia,", "Eu chego às oito"))
        assertEquals("Bom dia. Eu chego às oito", campo("Bom dia.", "Eu chego às oito"))
        assertEquals("Bom dia. Eu chego às oito", campo("Bom dia", "Eu chego às oito"))
        assertEquals("Chego às oito obrigado", campo("Chego às oito", "Obrigado"))
        assertEquals("Está sendo digitado", campo("", "está sendo digitado"))
    }

    /** Depois de uma ação calada e sem ninguém ter falado, só passa o que é para o usuário. */
    @Test
    fun falaQueNaoEParaOUsuario() {
        assertTrue(LiveText.stray("I need to wait for the user to make a new request as the previous action has already been completed. No further tool calls are required at this stage."))
        assertTrue(LiveText.stray("I need to wait"))
        assertTrue(LiveText.stray("---"))
        assertTrue(LiveText.stray(""))
        assertTrue(LiveText.stray("Okay, the task is done."))
        assertTrue(LiveText.stray("Aguardando o próximo comando."))
        assertTrue(LiveText.stray("O usuário pediu para abrir o Claude, então vou esperar."))
        assertFalse(LiveText.stray("Por que o livro de matemática ficou triste?"))
        assertFalse(LiveText.stray("A capital da Austrália é Camberra."))
        assertFalse(LiveText.stray("O Outlook está pedindo o PIN."))
        assertFalse(LiveText.stray("Timer iniciado."))
        assertFalse(LiveText.enough("I need"))
        assertTrue(LiveText.enough("I need to wait"))
    }

    @Test
    fun oMesmoPedidoComOutrasPalavras() {
        assertTrue(LiveText.sameAsk("abrir e mail", "abra meu e mail"))
        assertTrue(LiveText.sameAsk("fechar o whatsapp", "fecha o whatsapp"))
        assertTrue(LiveText.sameAsk("mandar a mensagem beleza para pedro", "manda mensagem beleza pro pedro"))
        assertTrue(LiveText.sameAsk("enviar mensagem para pedro dizendo beleza", "manda mensagem beleza pro pedro"))
        assertTrue(LiveText.sameAsk("digita esta sendo digitado pelo jarvis", "acrescenta esta sendo digitado pelo jarvis"))
        assertTrue(LiveText.sameAsk("abre para mim o claude", "abrir claude"))
        assertTrue(LiveText.sameAsk("pesquisa fita de led", "procurar por fita led"))
        // a mesma ordem sobre outra coisa: são dois pedidos (o modelo às vezes separa "leite e pão" em duas chamadas)
        assertFalse(LiveText.sameAsk("acrescenta leite na lista de compras", "acrescenta pao na lista de compras"))
        assertFalse(LiveText.sameAsk("coloca um alarme para as sete", "coloca um alarme para as oito"))
        assertFalse(LiveText.sameAsk("aumenta o volume em 20", "abaixa o volume em 20"))
        assertFalse(LiveText.sameAsk("liga o wi fi", "liga o bluetooth"))
        assertFalse(LiveText.sameAsk("manda beleza para pedro", "manda beleza para maria"))
        // parecidos nas palavras, contrários no sentido
        assertFalse(LiveText.sameAsk("fecha o whatsapp", "abre o whatsapp"))
        assertFalse(LiveText.sameAsk("para a musica", "toca a musica"))
        assertFalse(LiveText.sameAsk("desliga o bluetooth", "liga o bluetooth"))
        assertFalse(LiveText.sameAsk("compartilha o log", "abre o app do jarvis"))
    }

    // ---- medidor de voz

    /** "O que você quer que eu escreva?" e a resposta, que o modelo às vezes não usa (log de 22/12 12:16:26). */
    @Test
    fun respostaAoQueEscrever() {
        for (p in listOf("O que você quer que eu escreva?", "O que devo digitar?", "Qual texto você quer que eu digite?", "O que mais você quer que eu acrescente?",
            "Certo. O que você gostaria que eu escrevesse no campo?")) assertTrue(p, LiveText.asksText(p))
        for (p in listOf("O que você quer que eu escreva para a Maria?", "O que você digitou foi enviado.", "O que você quer abrir?", "Escrevi o texto.",
            "Quer que eu escreva de novo?")) assertFalse(p, LiveText.asksText(p))
        assertEquals("acrescenta: Está sendo digitado pelo Jarvis do tablet.", LiveText.asText("Está sendo digitado pelo Jarvis do tablet."))
        assertEquals("acrescenta: Obrigado", LiveText.asText("Obrigado"))
        assertEquals("escreve que eu chego às oito", LiveText.asText("Que eu chego às oito"))
        assertEquals("escreve um texto sobre férias", LiveText.asText("Um texto sobre férias"))
        assertEquals("escreve que eu chego tarde", LiveText.asText("escreve que eu chego tarde"))
        for (f in listOf("nada", "Deixa pra lá", "não", "esquece", "para", "tchau", "volta", "abre o WhatsApp", "espera aí")) assertNull(f, LiveText.asText(f))
    }

    private fun som(volume: Int, ms: Int = 40): ByteArray {
        val n = 16 * ms
        val b = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (Math.sin(i * 0.35) * volume).toInt()
            b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte()
        }
        return b
    }

    @Test
    fun ouveVozENaoRuidoDeFundo() {
        val m = VoiceMeter()
        var t = 1000L
        fun toca(volume: Int, vezes: Int) = repeat(vezes) { val b = som(volume); m.feed(b, b.size, t); t += 40 }
        toca(60, 50)                                    // 2 s de sala quieta
        assertEquals(0L, m.lastAt)
        toca(4000, 2)                                   // um estalo não é voz
        toca(60, 5)
        assertEquals(0L, m.lastAt)
        val fala = t
        toca(3000, 25)                                  // 1 s de fala
        assertTrue(m.lastAt >= fala)
        val fim = m.lastAt
        toca(60, 50)
        assertEquals("o silêncio não conta como voz", fim, m.lastAt)
    }

    /** Frase longa, com as pausas normais entre as palavras: continua sendo voz até o fim. */
    @Test
    fun falaCompridaContinuaSendoVoz() {
        val m = VoiceMeter()
        var t = 1000L
        fun toca(volume: Int, vezes: Int) = repeat(vezes) { val b = som(volume); m.feed(b, b.size, t); t += 40 }
        toca(80, 25)
        repeat(30) { toca(2500, 10); toca(120, 3) }     // 15 s: palavras de 0,4 s com pausas de 0,12 s
        assertTrue("perdeu a voz ${t - m.lastAt} ms antes do fim", t - m.lastAt < 400)
    }

    /** Ventilador ou TV baixa o tempo todo: depois de se acostumar, não conta como alguém falando. */
    @Test
    fun ruidoConstanteViraFundo() {
        val m = VoiceMeter()
        var t = 1000L
        fun toca(volume: Int, vezes: Int) = repeat(vezes) { val b = som(volume); m.feed(b, b.size, t); t += 40 }
        toca(300, 1500)                                 // 60 s de ruído constante
        val antes = m.lastAt
        toca(300, 100)
        assertEquals(antes, m.lastAt)
    }

    /** Falando baixo ou de longe, com o redutor de ruído do tablet (fundo perto de zero). */
    @Test
    fun vozBaixaTambemConta() {
        val m = VoiceMeter()
        var t = 1000L
        fun toca(volume: Int, vezes: Int) = repeat(vezes) { val b = som(volume); m.feed(b, b.size, t); t += 40 }
        toca(10, 50)
        assertEquals(0L, m.lastAt)
        toca(400, 25)
        assertTrue(m.lastAt > 0)
    }
}
