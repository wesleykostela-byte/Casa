package com.wesley.carhome

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.wesley.nuvem.PortaoFio
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * O "cérebro" do app, compartilhado pela tela principal e pela janelinha de voz:
 * configurações, portão, luzes, rota, Jarvis e a conversa com o Claude.
 * As funções "do..." e `answer` bloqueiam: chame fora da thread da tela.
 */
object Brain {
    private lateinit var ctx: Context
    lateinit var cfg: Config
        private set
    var tuya: TuyaClient? = null
        private set
    var claude: ClaudeClient? = null
        private set
    var lights: List<Light> = emptyList()
        private set

    /** true quando o pedido veio da janelinha por cima de outro app (não voltar para a tela do app). */
    @Volatile var overlayMode = false

    /** `text` é o que é falado; `screen` é o que aparece na tela (pode ter lista, uma opção por linha). */
    /**
     * [acted]: v118 (auditoria USO-10, que ficou pela metade): nesta fala algo foi feito no mundo (portão, janelas, luzes).
     * Se a conversa for cancelada (toque ou fala por cima), a tela ainda mostra o que foi feito.
     */
    class Answer(val text: String, val leftApp: Boolean, val screen: String = text, val acted: Boolean = false)

    /** Separa a resposta do modelo em FALA (curta, para ouvir) e TELA (detalhes, para ler). */
    fun splitAnswer(raw: String, leftApp: Boolean): Answer {
        val m = Regex("(?is)FALA:\\s*(.*?)\\s*TELA:\\s*(.*)").find(raw)
        if (m != null) {
            val fala = m.groupValues[1].trim()
            val tela = m.groupValues[2].trim()
            if (fala.isNotEmpty()) return Answer(fala, leftApp, tela.ifEmpty { fala })
        }
        val clean = raw.replace(Regex("(?i)^\\s*FALA:\\s*"), "").trim()
        return Answer(clean, leftApp, clean)
    }

    @Synchronized
    /** v122: carrega na primeira vez (a janelinha da câmera usa o comando do portão sem a tela principal aberta). */
    fun ensure(context: Context) {
        if (!::ctx.isInitialized) reload(context)
    }

    fun reload(context: Context) {
        ctx = context.applicationContext
        cfg = Config(ctx)
        lights = cfg.lights()
        tuya = if (cfg.tuyaClientId.isBlank() || cfg.tuyaSecret.isBlank()) null
        else tuya?.takeIf { it.sameConfig(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret) }
            ?: TuyaClient(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret, cfg.tuyaKeep())
        val key = cfg.anthropicKey
        claude = if (key.isBlank()) null
        else claude?.takeIf { it.sameConfig(key, cfg.model) } ?: ClaudeClient(key, cfg.model)
        // v128: o portão pela TV de casa (liga a conversa, se já não estiver ligada)
        try { PortaoCasa.ensure(ctx, cfg) } catch (e: Exception) { Registro.w("portão", "TV de casa: ${e.message}") }
    }

    fun statusLine(): String = when {
        tuya == null && claude == null -> "Toque em Configurações para colocar as chaves."
        claude == null -> "Chave da API do Claude não configurada."
        tuya == null -> "Pronto. (Portão e luzes ainda não configurados.)"
        else -> "Pronto."
    }

    /**
     * Entende uma fala e devolve a resposta a ser dita. [stop] diz se quem pediu desistiu (janelinha fechada, outra fala):
     * aí nenhuma ferramenta roda mais nesta vez (v85: antes um toque para cancelar durante a espera do GPS se perdia, e o
     * portão e a luz eram acionados com a conversa já fechada).
     */
    fun answer(text: String, stop: () -> Boolean = { false }, onText: ((String) -> Unit)? = null): Answer {
        Registro.i("pedido", "\"${askedForLog(text)}\"")
        val work = java.util.concurrent.atomic.AtomicBoolean(false)
        val a = answerInner(text, onText, stop, work)
        // v85: a resposta que fala do trabalho (endereço) fica só na tela, como a da ferramenta já ficava (v78)
        val said = if (work.get()) "(resposta sobre o trabalho, guardada só na tela)"
        else "\"${forLog(a.text)}\"" + (if (a.screen != a.text) " · tela: \"${forLog(a.screen)}\"" else "")
        Registro.i("resposta", said + (if (a.leftApp) " · saiu do app" else ""))
        return a
    }

    /**
     * v85: o que vai para o registro: sem coordenadas e sem o nome salvo do trabalho (o endereço). Antes só a linha
     * da ferramenta trabalho_e_saida escondia o endereço; o pedido e a resposta iam inteiros.
     */
    internal fun forLog(s: String, work: List<String> = workNamesForLog()): String {
        var t = s.replace(COORD_PAIR, "<coordenadas>").replace(COORD_ONE, "$1 <coordenada>")
        for (w in work) {
            val name = w.trim()
            if (name.length >= 4) t = t.replace(name, "<trabalho>", ignoreCase = true)
        }
        return t
    }

    /** O pedido para o registro: um endereço do trabalho falado ("o trabalho fica na rua tal, 123") não vai. */
    internal fun askedForLog(text: String, work: List<String> = workNamesForLog()): String {
        if (WORK_WORD.containsMatchIn(text) && ADDRESS_HINT.containsMatchIn(text)) return "(pedido com o endereço do trabalho; não vai para o registro)"
        return forLog(text, work)
    }

    private fun workNamesForLog(): List<String> = try {
        val c = cfg
        listOf(c.workName).filter { it.isNotBlank() } + c.workName.split(',').map { it.trim() }.filter { it.length >= 6 && it.any { ch -> ch.isDigit() } }
    } catch (e: Throwable) {
        emptyList()
    }

    private val COORD_PAIR = Regex("-?\\d{1,3}[.,]\\d{3,}\\s*[,;/]?\\s+-?\\d{1,3}[.,]\\d{3,}|-?\\d{1,3}\\.\\d{3,}\\s*,\\s*-?\\d{1,3}\\.\\d{3,}")
    private val COORD_ONE = Regex("(?i)\\b(lat(?:itude)?|lon(?:gitude)?|lng)\\s*[:=]?\\s*-?\\d{1,3}[.,]\\d{3,}")
    private val WORK_WORD = Regex("(?i)\\btrabalho\\b|\\bservi[çc]o\\b|\\bempresa\\b")
    private val ADDRESS_HINT = Regex("(?i)endere[çc]o|\\brua\\b|\\bavenida\\b|\\bav\\b|\\btravessa\\b|\\brodovia\\b|\\bestrada\\b|\\bquadra\\b|\\blote\\b|\\bn[úu]mero\\b|\\d{2,}")

    private fun answerInner(text: String, onText: ((String) -> Unit)?, stop: () -> Boolean, work: java.util.concurrent.atomic.AtomicBoolean): Answer {
        // v114: depois de "manda uma mensagem pro Jarvis do trabalho" sem o recado, a fala seguinte é o recado.
        // v115 (auditoria USO2-03): lido e zerado antes de tudo (antes, a resposta a uma pergunta do portão o deixava armado)
        val askedAt = workAskedAt
        workAskedAt = 0L
        // resposta a uma pergunta do próprio app ("quer que eu abra o portão?"): sim ou não resolvemos aqui
        confirmAnswer(text)?.let { return it }
        if (askedAt > 0L && android.os.SystemClock.elapsedRealtime() - askedAt < WORK_ASK_MS) {
            val m = text.trim()
            if (CANCEL_WORK.containsMatchIn(m) || Conversa.goodbye(m)) return Answer("Tudo bem, não mandei nada.", false)
            // v115: um comando ("abre o portão", "liga o ar", "pausa a música") não vira recado: segue como comando. E o
            // recado é repetido antes de sair ("Vou mandar ...: ... Pode mandar?"): só vai com um sim (o microfone pode
            // ter pegado o rádio ou o passageiro)
            if (m.length >= 2 && !looksLikeCommand(m)) return confirmWork(m.replaceFirstChar { it.uppercase() })
            Registro.i("whatsapp", "recado para o Jarvis do trabalho: a resposta parece um comando; segue como pedido normal")
        }
        // v122: "câmera da garagem": a janelinha com a imagem ao vivo, sem o Claude
        if (CameraJanela.VOICE.containsMatchIn(text)) {
            CameraJanela.whyNot(ctx)?.let { return Answer(it, false) }
            CameraJanela.open(ctx, "voz")
            return Answer("Abrindo a câmera da garagem.", false)
        }
        // v127: "abre o portão" e "fecha o portão", a frase inteira: direto, sem esperar (nem depender) do Claude
        gateOrder(text)?.let { close ->
            if (stop()) return Answer("Tudo bem, parei.", false)
            Registro.i("portão", "pedido direto por voz, sem passar pelo Claude")
            var acted = true
            val r = try { doGate(close) } catch (e: Exception) {
                Registro.e("portão", "o pedido direto por voz falhou", e)
                acted = false
                "Não consegui acionar o portão agora."
            }
            claude?.note(text, if (close) "fechar_portao" else "abrir_portao", r)
            return Answer(r, false, acted = acted)
        }
        // "próxima música", "volta a música", "pausa a música": direto, sem esperar o Claude
        Musica.parse(text)?.let { action -> return Answer(Musica.run(ctx, action), false) }
        // v87: "marca carro na frente" com a captura do ACC rodando: uma linha no arquivo dela, sem o Claude
        AccCaptura.mark(ctx, text)?.let { return Answer(it, false) }
        // v91: "abasteci 32,54 litros": os litros da bomba ajustam a conta do tanque, sem o Claude
        Tanque.answer(ctx, text)?.let { return Answer(it, false) }
        // v130: com a rota aberta aqui: "quanto falta", "encerra a rota", "repete", "abre no Waze"... direto, sem o Claude
        Navegador.comando(ctx, text)?.let { r ->
            claude?.note(text, "rota_aberta", r)
            return Answer(r, r.startsWith("Abri a rota no Waze"))
        }
        // v130: "me leva pra casa" e "rota pro trabalho", a frase inteira: direto (com o navegador do Jarvis escolhido)
        if (cfg.navApp == "jarvis") rotaDireta(text)?.let { casa ->
            if (casa && cfg.home() != null) return Answer(doNavigate("casa", null, false), true)
            if (!casa && cfg.work() != null) {
                work.set(true)
                return Answer(SaidaDeCasa.openRoute(ctx, "pedido por voz"), true)
            }
        }
        // v100: "Jarvis, protocolo viagem": direto, sem o Claude (o da cidade não sai do lugar; os outros abrem o Waze)
        Protocolo.parse(text)?.let { p -> return Answer(Protocolo.run(ctx, p.tipo, p.destino), p.tipo != Protocolo.Tipo.CIDADE) }
        // "manda / pergunta / avisa pro Jarvis ..." vai direto para o WhatsApp, sem passar pelo Claude.
        // ("Jarvis, abre o portão" é com o próprio carro: o app também se chama Jarvis.)
        // v114: também "pro meu Jarvis", "Jarvis da empresa" e "do serviço" (antes só "pro Jarvis (do trabalho)": em 17/12 o
        // "manda mensagem para o meu Jarvis da empresa" foi para o Claude e não saiu)
        when (val message = workMessage(text)) {
            null -> {}
            "" -> {
                workAskedAt = android.os.SystemClock.elapsedRealtime()
                return Answer("O que você quer mandar para o Jarvis do trabalho?", false)
            }
            else -> {
                val result = try { doSendJarvis(message) } catch (e: Exception) { "Erro: ${e.message}" }
                return Answer(result, true)
            }
        }
        val c = claude ?: return Answer("Configure a chave da API do Claude em Configurações.", false)
        // a posição já costuma estar pronta (o app acompanha o GPS); se não, espera no máximo 2,5 s
        val here = try { CarLocation.get(ctx, 2500) } catch (e: Throwable) { null }
        // v85: desistiram enquanto a posição chegava (toque na janelinha): não começa a conversa
        if (stop()) return Answer("Tudo bem, parei.", false)
        // v80: sem posição nova (estacionamento coberto), a última conhecida, com a hora: a cidade ajuda a busca
        val before = if (here == null) try { CarLocation.lastKnown(ctx) } catch (e: Throwable) { null } else null
        c.city = here?.city ?: before?.first?.city
        c.region = here?.region ?: before?.first?.region
        var leftApp = false
        // v106: o que já foi feito nesta fala (portão, janelas, luzes): se a conversa cair depois, a resposta conta
        val acted = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reply = try {
            c.chat(text, buildTools(), systemPrompt(here, before), cfg.webSearch, onText, stop) { name, args ->
                if (name == "navegar" || name == "escolher_no_mapa" || name == "enviar_ao_jarvis") leftApp = true
                if (name == "trabalho_e_saida" && args.optString("acao") == "rota") leftApp = true
                if (name == "resumo_da_semana" && args.optBoolean("enviar", false)) leftApp = true
                if (name == "protocolo" && args.optString("tipo") != "cidade") leftApp = true
                if (name == "rota_aberta" && args.optString("acao") == "abrir_no_waze") leftApp = true
                // v78/v85: "abre o Jarvis" leva para a tela do app: a janelinha não fica ouvindo por cima dela
                if (name == "abrir_app" && Regex("(?i)j[aá]rvis").containsMatchIn(args.optString("nome"))) leftApp = true
                if (name == "trabalho_e_saida") work.set(true)
                execTool(name, args).also { r -> if (name in ACTIONS && !r.startsWith("Erro")) acted.add(r) }
            }
        } catch (e: Exception) {
            val cancelled = stop() || e.message.orEmpty().contains("Canceled", true)
            if (cancelled) {
                Registro.i("claude", "conversa cancelada")
            } else {
                Registro.e("claude", "a conversa falhou", e)
            }
            if (acted.isNotEmpty()) {
                // v106 (auditoria): sem isso a voz dizia só "estou sem internet", e o portão já tinha sido acionado
                Registro.i("claude", "a conversa parou depois de ${acted.size} ação(ões): conto o que foi feito")
                actionsSummary(acted.toList(), cancelled)
            } else {
                friendlyError(e)
            }
        }
        val a = splitAnswer(reply, leftApp)
        return if (acted.isEmpty()) a else Answer(a.text, a.leftApp, a.screen, acted = true)
    }

    /**
     * v127: a fala inteira é uma ordem para o portão ("abre o portão", "Jarvis, fecha o portão por favor")? true = fechar,
     * false = abrir, null = outra coisa, que segue para o Claude ("não abre o portão", "o portão fechou?", "abre o portão e
     * a janela"). "Abrindo" e "fechando" ficam de fora: são as palavras do próprio Jarvis, que o microfone pode pegar.
     */
    internal fun gateOrder(text: String): Boolean? {
        val w = plainWords(text).filter { it !in ORDER_FILLER }
        if (w.size != 2 || "portao" !in w) return null
        return when ((w - "portao").singleOrNull()) {
            "abre", "abra", "abrir" -> false
            "fecha", "feche", "fechar" -> true
            else -> null
        }
    }

    /** v130: a frase inteira pede a rota para casa (true) ou para o trabalho (false)? null = outra coisa. */
    internal fun rotaDireta(text: String): Boolean? {
        val m = ROTA_DIRETA.matchEntire(plainWords(text).joinToString(" ")) ?: return null
        return m.groupValues[1].contains("casa")
    }

    private val ROTA_DIRETA = Regex(
        "(?:(?:pode |por favor )?(?:me leva|me leve|leva me|vamos|bora|navega|navegar|abre a rota|abre rota|abrir a rota|traca a rota|traca rota|" +
            "calcula a rota|faz a rota|coloca a rota|inicia a rota|quero ir|rota|caminho) (?:para|pra|pro|ate|de volta para|de volta pra) )" +
            "(casa|minha casa|a minha casa|o trabalho|trabalho|o servico|servico)(?: por favor| agora)?",
    )

    private val ORDER_FILLER = setOf("por", "favor", "o", "a", "de", "da", "casa", "garagem", "ai", "la", "agora", "logo", "pra", "para", "mim", "pode")

    /** v106: sem notificação do Jarvis para responder, e o WhatsApp não pode abrir agora (carro andando). */
    const val NO_REPLY_YET = "Sem notificação do Jarvis para responder agora."

    /** v106: as ferramentas que fazem algo (para contar o que foi feito se a conversa cair no meio). */
    private val ACTIONS = setOf(
        "abrir_portao", "fechar_portao", "controlar_luz", "janelas_do_carro", "ar_do_carro", "porta_malas", "enviar_ao_jarvis",
        "navegar", "painel_de_instrumentos", "protocolo", "camera_da_garagem",
    )

    /** "Abrindo o portão. Depois disso, perdi a conexão." */
    internal fun actionsSummary(done: List<String>, cancelled: Boolean): String {
        val feito = done.joinToString(" ") { it.trim().let { s -> if (s.endsWith(".") || s.endsWith("!") || s.endsWith("?")) s else "$s." } }
        return "$feito " + if (cancelled) "Depois disso, parei." else "Depois disso, perdi a conexão."
    }

    /**
     * A resposta termina com uma pergunta para ele ("Qual você quer?")? Aí a janelinha e a tela voltam a ouvir, mesmo
     * com o modo live e o modo conversa desligados (v80: em 13/12 a janelinha perguntou qual shopping e fechou).
     */
    fun asksBack(text: String): Boolean = text.trim().trimEnd('"', '\'', '”', '’', ')', ']', '*', ' ').endsWith("?")

    /** O recado como o Jarvis do trabalho deve receber: sem "dizendo"/"que" e, se for pergunta, com "?". */
    /**
     * v114: o recado para o Jarvis do trabalho que está na fala: null (não é um pedido para ele), "" (é, mas sem o recado:
     * "manda uma mensagem pro meu Jarvis da empresa") ou o recado.
     */
    internal fun workMessage(text: String): String? {
        val fwd = FORWARD.find(text) ?: return null
        val message = forwardText(fwd.groupValues[1], text.substring(fwd.range.last + 1))
        return if (message.length >= 2) message else ""
    }

    /** v114: quando o app perguntou "o que você quer mandar?" (0 = não perguntou). */
    @Volatile private var workAskedAt = 0L

    /**
     * v115 (auditoria USO2-03): o recado pendente vale só para a resposta da mesma conversa (as telas chamam
     * [forgetWorkAsk] quando ela acaba); o tempo é só uma segunda trava (eram 60 s, e valia até para a conversa seguinte).
     */
    private const val WORK_ASK_MS = 45_000L

    /** v115: o começo da pergunta que repete o recado antes de mandar (a resposta a ela é sim ou não, como no portão). */
    const val WORK_CONFIRM = "Vou mandar para o Jarvis do trabalho:"

    /**
     * v115: a conversa acabou (despedida, toque, silêncio, outra conversa começou): a próxima fala volta a ser um pedido
     * normal, e a pergunta "Pode mandar?" de um recado ainda não confirmado cai junto.
     */
    fun forgetWorkAsk() {
        if (workAskedAt != 0L) Registro.i("whatsapp", "recado para o Jarvis do trabalho: a conversa acabou sem o recado")
        workAskedAt = 0L
        val p = pending
        if (p != null && !p.done.get() && p.question.startsWith(WORK_CONFIRM)) cancelPending("conversa encerrada")
    }

    /** v115: repete o recado e espera o sim: "Vou mandar para o Jarvis do trabalho: A reunião mudou. Pode mandar?" */
    private fun confirmWork(message: String): Answer {
        val shown = message.trimEnd(' ', '.', '!').let { if (it.endsWith("?")) it else "$it." }
        val question = "$WORK_CONFIRM $shown Pode mandar?"
        Registro.i("whatsapp", "recado para o Jarvis do trabalho: perguntei se pode mandar")
        askConfirm(question, close = false, leftApp = true) {
            try { doSendJarvis(message) } catch (e: Exception) { "Erro: ${e.message}" }
        }
        return Answer(question, false)
    }

    /**
     * v115: a fala é um comando do próprio carro ou da casa (portão, luz, janela, ar, porta-malas, música, rota,
     * protocolo)? Aí não é o recado. Só verbo + aparelho: "abre uma OS para a equipe" e "avisa que o portão da
     * subestação quebrou" continuam sendo recados.
     */
    internal fun looksLikeCommand(text: String): Boolean =
        LOCAL_COMMAND.containsMatchIn(text) || Musica.parse(text) != null || Protocolo.parse(text) != null ||
            CameraJanela.VOICE.containsMatchIn(text)

    private val LOCAL_COMMAND = Regex(
        "(?i)^\\W*(?:j[aá]rvis[\\s,]*)?(?:por favor[\\s,]+)?(?:" +
            "(?:abr[ae]|abrir|fech[ae]|fechar|aciona|acionar|liga|ligar|desliga|desligar|acende|acender|apaga|apagar|sobe|subir|" +
            "desce|descer|abaixa|abaixar|levanta|levantar|para|pausa|pausar|toca|tocar)\\s+" +
            "(?:(?:o|a|os|as|meu|minha|todas as|todos os|tudo)\\s+)?" +
            "(?:port[aã]o|garagem|luz|luzes|l[aâ]mpadas?|ar\\b|ar.condicionado|janelas?|vidros?|porta.?malas|teto|som|r[aá]dio|m[uú]sica|spotify)" +
            "|(?:me leva|leva.me|navega|navegar|tra[çc]a a rota|rota)\\s+(?:para|pra|pro|at[eé])\\b)",
    )
    private val CANCEL_WORK = Regex("(?i)^\\W*(?:j[aá]rvis[\\s,]+)?(?:cancela|cancelar|deixa|deixa pra l[aá]|esquece|esquecer|nada|n[aã]o|n[aã]o precisa)\\W*$")

    private fun forwardText(verb: String, rest: String): String {
        var m = rest.trim().trimStart(',', ':', '-').trim()
        // v114: "dizendo que ..." sai inteiro (antes ficava "Que ...")
        m = m.replace(Regex("^(?:(?:dizendo|falando)(?:\\s+que)?|que)\\s+", RegexOption.IGNORE_CASE), "")
        if (verb.lowercase().startsWith("pergunt")) {
            m = m.replace(Regex("^se\\s+", RegexOption.IGNORE_CASE), "")
            if (m.isNotEmpty() && !m.endsWith("?")) m = m.trimEnd('.', '!') + "?"
        }
        return m.replaceFirstChar { it.uppercase() }
    }

    /** Erro em frase que dá para ouvir (em vez de "API 529: Overloaded"). */
    fun friendlyError(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.NoRouteToHostException ->
                "Estou sem internet agora. Tente de novo daqui a pouco."
            e is java.net.SocketTimeoutException || e is java.io.InterruptedIOException && m.contains("timeout", true) ->
                "A resposta demorou demais. Tente de novo."
            m.contains("Canceled", true) || m.contains("Socket closed", true) -> "Tudo bem, parei."
            m.contains("credit balance", true) -> "Acabaram os créditos da API do Claude. Dá para colocar mais no console da Anthropic."
            m.startsWith("API 401") -> "A chave da API do Claude foi recusada. Confira em Configurações."
            m.startsWith("API 403") -> "A API do Claude recusou o pedido. Confira a chave e o modelo em Configurações."
            m.startsWith("API 404") -> "O modelo configurado não existe na API. Confira o nome do modelo em Configurações."
            m.startsWith("API 429") -> "Foram muitos pedidos seguidos. Espere um pouquinho e tente de novo."
            m.startsWith("API 5") || m.contains("overloaded", true) -> "O serviço do Claude está sobrecarregado agora. Tente de novo em instantes."
            else -> "Desculpe, deu um erro: $m"
        }
    }

    // ---------- ações ----------

    /**
     * Aciona o portão pela Tuya (módulo do portão no Smart Life, ou um relé Wi-Fi).
     * Com a casa salva em Configurações, só aciona com o carro perto dela.
     */
    fun doGate(close: Boolean, origin: String = "voz"): String = synchronized(gateLock) { doGateLocked(close, origin) }

    /**
     * v85: um comando de portão por vez (voz, tela, sinal de luz e a pergunta da ré podiam chegar juntos e apertar o
     * botão duas vezes, ou gastar um comando de longe a mais). Trava própria: a do objeto é a do [reload], chamado
     * na thread da tela.
     */
    private val gateLock = Any()

    /** O comando já foi mandado à Tuya nesta vez (uma falha de rede depois disso pode ter acionado o portão). */
    @Volatile private var commandSent = false

    /**
     * v103: o portão no sinal de luz ([GateFlash]): aperta o botão do portão como o controle de verdade, sem perguntar e
     * sem recusar pelo sensor (o sensor erra quando o portão é mexido pelo controle, e quem vê o portão é você). O mesmo
     * toque abre ou fecha. A direção vai só para o histórico, pelo que o sensor acha.
     */
    fun doGateRemote(origin: String = "sinal de luz", known: CarLocation.Fix? = null): String =
        synchronized(gateLock) { doGateRemoteLocked(origin, known) }

    /** [known] (v127): a posição que quem chamou acabou de conferir (não procura outra). */
    private fun doGateRemoteLocked(origin: String, known: CarLocation.Fix?): String {
        farCommand = false
        commandSent = false
        cmdOrigin = origin
        homeCheck(false, known)?.let { why ->
            PortaoLog.refused(false, origin, if (why.contains("localização")) "sem a localização do carro" else "longe de casa")
            return why
        }
        val t = tuya ?: return "O portão não está configurado: preencha a Tuya em Configurações."
        val id = cfg.gateDeviceId
        if (id.isBlank()) return "O ID do portão não está configurado."
        var close = false
        // o toque, por onde for ([via]): a direção vai só para o histórico
        fun touch(via: GateVia, trigger: String, state: Map<String, Any?>): String {
            val fca = state["${trigger}_fca"] as? Boolean
            val fcf = state["${trigger}_fcf"] as? Boolean
            val pos = manualPos(fca) ?: gatePos(fca, fcf)
            // aberto ou no meio: o toque deve fechar; fechado ou sem saber: abrir (só para o histórico)
            close = pos == Pos.OPEN || pos == Pos.MIDDLE
            Registro.i("portão", "controle no sinal de luz: aperto o botão $trigger (fca=$fca fcf=$fcf)")
            press(via, trigger, state)
            markCommand(close)
            watchGate(via, trigger, null, close)
            return "Portão acionado."
        }
        try {
            t.userCommand()
            byHouse(::touch)?.let { return it }
            val p = t.profile(id)
            val trigger = garenTrigger(p)
            val state = readForPress(t, id, trigger)
            if (trigger == null) {
                // v128: a nuvem nem disse quais são os comandos do portão (falhou): se a TV de casa ficar de pé, vai por ela
                if (p.funcs.isEmpty()) lateHouse(java.io.IOException("sem a lista de comandos do portão"), { close }, ::touch)?.let { return it }
                // outro módulo (sem o botão único do Garen): o caminho da voz, na direção que o sensor indicar
                val sensor = state.entries.firstOrNull { (k, v) -> v is Boolean && k.lowercase() in SENSOR_CODES }
                val close = (sensor?.value as? Boolean) ?: (!lastCommandClose && System.currentTimeMillis() - lastCommandAt in 0 until 10 * 60_000L)
                return doGateLocked(close, origin)
            }
            return touch(CloudVia(t, id), trigger, state)
        } catch (e: Exception) {
            lateHouse(e, { close }, ::touch)?.let { return it }
            val msg = e.message.orEmpty()
            if (e is GateMoved) return GATE_MOVED
            if (planExpired(e)) return PLAN_EXPIRED
            if (msg.contains("offline", true) || msg.contains("2001")) return "O módulo do portão está desconectado da internet."
            if (maybeDone(e)) {
                Registro.w("portão", "mandei o comando do sinal de luz, mas não veio a confirmação (${e.message})")
                // v116 (auditoria USO2-02): pode ter acionado: conta como comando, como no doGate (as perguntas da chegada
                // e da saída, a voz e outro par de sinais sabem que o portão acabou de ser mexido)
                markCommand(close)
                return "Mandei o comando, mas não veio a confirmação. Confira o portão."
            }
            if (e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException) {
                return "Estou sem internet para falar com o portão agora."
            }
            Registro.w("portão", "o sinal de luz não acionou: ${e.javaClass.simpleName}: ${e.message}")
            return "Não consegui acionar o portão agora."
        }
    }

    // ---------- v128: por onde o portão é lido e acionado ----------

    /** A TV de casa ([PortaoCasa]) ou a nuvem da Tuya: o resto (os sensores, as recusas, o histórico) é igual para as duas. */
    private interface GateVia {
        /** O portão agora, para acompanhar o que houve depois de um comando. */
        fun follow(): Map<String, TuyaClient.Reading>
        /** Um pulso. Não volta se o comando não foi confirmado: lança o motivo. */
        fun send(code: String, value: Boolean)
        /** De quanto em quanto tempo dá para ler sem pesar. */
        val everyMs: Long
    }

    private class CloudVia(private val t: TuyaClient, private val id: String) : GateVia {
        override fun follow() = t.shadowTimed(id, log = false)
        override fun send(code: String, value: Boolean) {
            commandSent = true
            t.send(id, code, value)
        }
        override val everyMs = 2_500L
    }

    private class HouseVia(private val cloud: CloudVia) : GateVia {
        override fun follow() = PortaoCasa.timed() ?: cloud.follow()
        override fun send(code: String, value: Boolean) {
            val r = PortaoCasa.press(code, value)
            when (r.houve) {
                PortaoFio.Houve.CONFIRMOU -> commandSent = true
                PortaoFio.Houve.MUDOU -> throw GateMoved()
                PortaoFio.Houve.NAO_SAIU -> throw HouseDown(r.porque)
                PortaoFio.Houve.SEM_CONFIRMAR, PortaoFio.Houve.SUMIU -> {
                    commandSent = true
                    throw java.io.InterruptedIOException("pela TV de casa: ${r.porque}")
                }
            }
        }
        // a TV conta cada mudança: ler o que ela já contou não custa nada
        override val everyMs get() = if (PortaoCasa.ready) 400L else 2_500L
    }

    /** A TV de casa não acionou, com certeza: dá para ir pela nuvem. */
    private class HouseDown(why: String) : java.io.IOException(why)

    /** O portão foi acionado por outro (o controle, a TV) entre a leitura e o comando: não mandei. */
    private class GateMoved : java.io.IOException("o portão acabou de ser acionado por outro")
    private const val GATE_MOVED = "O portão foi acionado agora mesmo por outro controle. Olhe como ele está e peça de novo."

    /** O botão do portão pelo que a TV de casa mostra (sem a lista de comandos, que é da nuvem). */
    private fun houseTrigger(state: Map<String, Any?>): String? =
        listOf(cfg.gateCode, "gate1").firstOrNull { g -> Regex("^gate\\d+$").matches(g) && state[g] is Boolean && state["${g}_fca"] is Boolean }

    /**
     * Pela TV de casa, se ela está respondendo. Devolve null se não deu E o comando com certeza não saiu (segue pela nuvem); a
     * dúvida sobe como erro, e ninguém repete o comando.
     */
    private fun byHouse(block: (GateVia, String, Map<String, Any?>) -> String): String? {
        val t = tuya ?: return null
        if (!PortaoCasa.ready) return null
        val refusal = lastRefusal
        try {
            val state = PortaoCasa.ask() ?: throw HouseDown("ela não respondeu")
            val trigger = houseTrigger(state) ?: throw HouseDown("ela não disse o estado do portão")
            return block(HouseVia(CloudVia(t, cfg.gateDeviceId)), trigger, state)
        } catch (e: HouseDown) {
            lastRefusal = refusal
            Registro.w("portão", "a TV de casa não acionou (${e.message}): vou pela nuvem da Tuya")
            return null
        }
    }

    /**
     * A nuvem falhou ([e]) antes de o comando sair (sem internet até ela, o plano grátis vencido): se a TV de casa ficar de pé
     * em poucos segundos (o Tailscale ainda ligando), o portão obedece por ela. null = não deu: vale o erro da nuvem.
     * [close] = a direção do comando, para o histórico quando a confirmação não vem.
     */
    private fun lateHouse(e: Exception, close: () -> Boolean, block: (GateVia, String, Map<String, Any?>) -> String): String? {
        if (!PortaoCasa.configured || e is GateMoved) return null
        if (maybeDone(e)) return null        // nunca por outro caminho
        if (!PortaoCasa.waitReady(LATE_HOUSE_MS)) return null
        Registro.i("portão", "a nuvem da Tuya falhou (${e.message}): tento pela TV de casa")
        commandSent = false
        return try {
            byHouse(block)
        } catch (x: java.io.InterruptedIOException) {
            Registro.w("portão", "mandei o comando pela TV de casa, mas não veio a confirmação (${x.message})")
            markCommand(close())
            "Mandei o comando, mas não veio a confirmação. Confira o portão antes de pedir de novo."
        } catch (x: GateMoved) {
            GATE_MOVED
        }
    }

    private const val LATE_HOUSE_MS = 4_000L

    /**
     * O comando saiu e não dá para saber se valeu: sem resposta, ou com um erro que não é recusa ("system error"). Recusado pela
     * Tuya, ou sem conexão com ela, com certeza não acionou.
     */
    private fun maybeDone(e: Exception): Boolean = commandSent && (e as? TuyaClient.TuyaException)?.refused != true &&
        e !is java.net.UnknownHostException && e !is java.net.ConnectException

    private fun doGateLocked(close: Boolean, origin: String): String {
        farCommand = false
        commandSent = false
        cmdOrigin = origin
        homeCheck(close)?.let { why ->
            PortaoLog.refused(close, origin, if (why.contains("localização")) "sem a localização do carro" else "longe de casa")
            return why
        }
        val t = tuya ?: return "O portão não está configurado: preencha a Tuya em Configurações."
        val id = cfg.gateDeviceId
        if (id.isBlank()) return "O ID do portão não está configurado."
        val done = if (close) "Fechando o portão." else "Abrindo o portão."
        val viaHouse = { via: GateVia, trigger: String, state: Map<String, Any?> -> garenGate(via, trigger, state, close, done) }
        try {
            t.userCommand()
            // valores exatos configurados (portao_valor_abrir / portao_valor_fechar): manda e pronto
            val exact = if (close) cfg.gateCloseValue else cfg.gateOpenValue
            if (exact.isNotBlank()) {
                Registro.i("portão", "${if (close) "fechar" else "abrir"}: valor configurado ${cfg.gateCode}=$exact")
                commandSent = true
                t.send(id, cfg.gateCode, parseValue(exact))
                markCommand(close)
                return done
            }
            // v128: pela TV de casa, se ela está de pé
            byHouse(viaHouse)?.let { return it }
            // como falar com o módulo (modo padrão ou por DP), guardado por 10 minutos
            val p = t.profile(id)
            val state = readForPress(t, id, garenTrigger(p))
            Registro.i(
                "portão",
                "${if (close) "fechar" else "abrir"} · ${if (p.byDp) "por DP" else "modo padrão"} · categoria ${p.category} · " +
                    "estado antes: " + state.entries.joinToString(" ") { "${it.key}=${it.value}" },
            )

            // Módulo Garen: "gate1" é o botão do portão 1 (um pulso, igual ao controle: o mesmo toque
            // abre e fecha) e gate1_fca / gate1_fcf são os fins de curso.
            val trigger = garenTrigger(p)
            if (trigger != null) return garenGate(CloudVia(t, id), trigger, state, close, done)
            // v128: a nuvem nem disse quais são os comandos (falhou): a TV de casa, se ficar de pé, sabe
            if (p.funcs.isEmpty()) lateHouse(java.io.IOException("sem a lista de comandos do portão"), { close }, viaHouse)?.let { return it }

            // Se o módulo tem sensor de portão aberto/fechado, não aciona à toa
            // (o mesmo pulso abre e fecha: acionar "abrir" com o portão aberto fecharia).
            val sensor = state.entries.firstOrNull { (k, v) -> v is Boolean && k.lowercase() in SENSOR_CODES }
            if (sensor != null) {
                val isOpen = sensor.value as Boolean
                if (close && !isOpen) { PortaoLog.refused(close, origin, "o sensor dizia que já estava fechado"); return "O portão já está fechado." }
                if (!close && isOpen) { PortaoLog.refused(close, origin, "o sensor dizia que já estava aberto"); return "O portão já está aberto." }
            }
            // Módulo com comando próprio de abrir/fechar (ex.: "control" = open/close): usa ele.
            val control = p.funcs.firstOrNull {
                TuyaClient.isEnum(it.type) && it.values.contains("\"open\"") && it.values.contains("\"close\"")
            }
            if (control != null) {
                Registro.i("portão", "comando ${control.code}=${if (close) "close" else "open"}")
                commandSent = true
                t.send(id, control.code, if (close) "close" else "open")
                markCommand(close)
                return done
            }
            // Senão, o liga/desliga do módulo.
            val bools = p.funcs.filter { TuyaClient.isBool(it.type) }
            val code = when {
                bools.isEmpty() || bools.any { it.code == cfg.gateCode } -> cfg.gateCode
                else -> bools.firstOrNull { it.code.startsWith("switch") }?.code ?: bools.first().code
            }
            val garage = sensor != null || p.category == "ckmkzq" ||
                (p.props.map { it.code } + p.funcs.map { it.code }).any { it.lowercase() in SENSOR_CODES }
            val mode = cfg.gateMode.let { if (it == "auto") (if (garage) "abre_fecha" else "pulso") else it }
            Registro.i("portão", "comando $code no modo $mode")
            commandSent = true
            when (mode) {
                "abre_fecha" -> t.send(id, code, !close)
                "alternar" -> {
                    val cur = state[code]
                    val on = cur == true || cur.toString().equals("true", ignoreCase = true)
                    t.send(id, code, !on)
                }
                else -> t.pulse(id, code)
            }
            markCommand(close)
            return done
        } catch (e: Exception) {
            if (e is GateMoved) return GATE_MOVED
            lateHouse(e, { close }, viaHouse)?.let { return it }
            val msg = e.message.orEmpty()
            if (planExpired(e)) return PLAN_EXPIRED
            if (msg.contains("permission", true) || msg.contains("1106")) {
                return "A Tuya não deu permissão para comandar o portão. Na plataforma da Tuya, deixe o portão como Controllable."
            }
            if (msg.contains("offline", true) || msg.contains("2001")) {
                return "O módulo do portão está desconectado da internet."
            }
            // v85: o comando saiu e a resposta não veio (tempo esgotado no meio): pode ter acionado. Conta como comando,
            // para um "abre" repetido logo em seguida não apertar o botão de novo (o mesmo botão abre e fecha).
            if (maybeDone(e)) {
                Registro.w("portão", "mandei o comando, mas não veio a confirmação (${e.javaClass.simpleName}: ${e.message})")
                markCommand(close)
                return "Mandei o comando, mas não veio a confirmação. Confira o portão antes de pedir de novo."
            }
            if (e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException) {
                return "Estou sem internet para falar com o portão agora."
            }
            throw e
        }
    }

    private class Refusal(val close: Boolean, val fca: Boolean?, val fcf: Boolean?, val at: Long)

    /** A última vez que o app NÃO acionou porque os sensores diziam que já estava aberto/fechado. */
    @Volatile private var lastRefusal: Refusal? = null

    /** Tempo para o portão ir de um fim ao outro, com folga (no registro de 11/12 ele levou uns 15 s). */
    private const val TRAVEL_MS = 30_000L
    /** Minutos depois de um "fechar" não confirmado em que o sensor de fechado é conferido de novo. */
    private val RECHECK_MIN = listOf(2, 5, 15)

    /**
     * Módulo Garen: confere os fins de curso (se já souber lê-los) e aperta o "botão" do portão.
     * Se o app disser "já está aberto" e você pedir de novo em até 3 minutos, ele acredita em você:
     * corrige a leitura dos sensores (se ela estava ao contrário) e aciona.
     */
    private fun garenGate(via: GateVia, trigger: String, state: Map<String, Any?>, close: Boolean, done: String): String {
        val fca = state["${trigger}_fca"] as? Boolean
        val fcf = state["${trigger}_fcf"] as? Boolean
        // marcado à mão na tela vale mais que o sensor (o módulo nem sempre avisa o fim de curso)
        val manual = manualPos(fca)
        val pos = manual ?: gatePos(fca, fcf)
        val now = System.currentTimeMillis()
        // o mesmo pedido há pouco e o portão ainda indo: acionar de novo faria ele parar no meio
        // v85: com o relógio da central voltando uma hora, a diferença negativa não conta como "há pouco"
        val sameRecently = lastCommandClose == close && now - lastCommandAt in 0 until TRAVEL_MS
        val goingThatWay = (sameRecently && now - lastCommandAt < 6_000L) || (sameRecently && pos != null && pos != Pos.CLOSED)
        // "aberto" aqui vem dos dois sensores desligados (o de aberto deste módulo nunca avisou), e o módulo não avisa
        // quando o portão é fechado pelo controle (registro de 11/12, 19h19 a 20h19): só recusa "abrir" se o sensor de
        // aberto confirmar ou se o próprio Jarvis abriu há menos de 10 minutos.
        val looksOpen = pos == Pos.OPEN && (manual == Pos.OPEN || openSensorWorks(sensorMapping()) || openedByMeWithin(10 * 60_000L))
        val already = goingThatWay || (if (close) pos == Pos.CLOSED else looksOpen)
        if (already) {
            val r = lastRefusal
            if (r != null && r.close == close && r.fca == fca && r.fcf == fcf && now - r.at < 3 * 60_000L) {
                lastRefusal = null
                // pediu de novo: acredita em você. Se um fim de curso estava marcado, a leitura estava ao contrário
                // (mas não quando a recusa veio da marcação à mão: aí o sensor não tem culpa).
                val wrongReading = manual == null && fca != null && fcf != null && fca != fcf
                if (fca != null && fcf != null && wrongReading) {
                    learnMapping(fca, fcf, isClosed = !close, why = "você pediu de novo depois de eu dizer que já estava ${if (close) "fechado" else "aberto"}")
                } else {
                    Registro.i("portão", "você pediu de novo: aciono mesmo assim")
                }
                press(via, trigger, state)
                markCommand(close)
                watchGate(via, trigger, null, close)
                return if (wrongReading) "Entendi, eu estava lendo os sensores ao contrário. Já corrigi e estou ${if (close) "fechando" else "abrindo"} o portão."
                else done
            }
            lastRefusal = Refusal(close, fca, fcf, now)
            val answer = when {
                close && pos == Pos.CLOSED -> "O portão já está fechado. Se não estiver, peça de novo que eu fecho."
                close -> "O portão já está fechando. Se ele parou, peça de novo que eu aciono."
                goingThatWay -> "O portão já está abrindo. Se ele parou, peça de novo que eu aciono."
                else -> "O portão já está aberto. Se não estiver, peça de novo que eu abro."
            }
            Registro.i("portão", "não acionei (fca=$fca fcf=$fcf, ${sensorDescription()}): $answer")
            PortaoLog.refused(
                close, cmdOrigin,
                when {
                    goingThatWay || (close && pos != Pos.CLOSED) -> "ele já estava indo para lá"
                    manual != null -> "marcado à mão como já ${if (close) "fechado" else "aberto"}"
                    else -> "o sensor dizia que já estava ${if (close) "fechado" else "aberto"}"
                },
            )
            return answer
        }
        lastRefusal = null
        if (pos == null) Registro.i("portão", "ainda não sei ler os sensores (${sensorDescription()}): aciono como o controle")
        val learnFrom = if (pos == null && cfg.gateSensor == "auto" && fca != null && fcf != null) fca to fcf else null
        press(via, trigger, state)
        markCommand(close)
        watchGate(via, trigger, learnFrom, close)
        return done
    }

    /**
     * Trava de distância: com a casa salva, o portão só é acionado com o carro a até homeRadius metros dela.
     * Devolve null quando pode acionar; senão, a frase dizendo por que não acionou.
     */
    private fun homeCheck(close: Boolean, known: CarLocation.Fix? = null): String? {
        val home = cfg.home()
        // posição de até 10 s (perto de casa o GPS entrega uma por segundo); mais velha, pede uma nova. Sem sinal, só vale a
        // última posição se o carro não andou desde ela, pelo hodômetro (v77: num estacionamento coberto, longe de casa,
        // a tela liberou os botões sem posição nenhuma). Sem a casa salva, nem pede a posição.
        val fix = if (home == null) null else known ?: try { CarLocation.gateFix(ctx, 6000) } catch (e: Throwable) { null }
        val v = Portao.gateDecision(close, home, fix, cfg.homeRadius, remoteLeft(), " até ${Fmt.clock(cfg.gateRemoteUntil)}")
        if (v.warn) Registro.w("portão", v.log) else Registro.i("portão", v.log)
        if (v.remote) farCommand = true
        return v.say
    }

    // ---------- portão liberado de longe ----------

    /** O comando em andamento foi aceito por estar liberado de longe (gasta um quando for mandado). */
    @Volatile private var farCommand = false

    /** Comandos de longe que ainda restam (0 = não está liberado). v112: a regra fica em [Portao]. */
    fun remoteLeft(): Int = Portao.remoteLeft(cfg)

    /** Libera o portão de longe com o PIN (2 comandos em 5 minutos). v112: a regra fica em [Portao]. */
    fun unlockRemoteGate(pin: String): String = Portao.unlockRemoteGate(cfg, pin)

    /** O "botão" do portão no módulo Garen: o configurado (gate1, gate2...) ou o gate1. */
    private fun garenTrigger(p: TuyaClient.Profile): String? {
        val bools = p.funcs.filter { TuyaClient.isBool(it.type) }.map { it.code }
        if (cfg.gateCode in bools && Regex("^gate\\d+$").matches(cfg.gateCode)) return cfg.gateCode
        return if ("gate1" in bools) "gate1" else null
    }

    /**
     * v127: o valor atual do botão ([trigger]) é o que diz qual valor é um pulso. Sem ele (a leitura falhou), o app mandava
     * "ligado" às cegas: se já estava ligado, o portão não mexia e o Jarvis dizia "Portão acionado". Lê de novo uma vez; se
     * falhar outra vez, o erro sobe e a frase diz que não deu.
     */
    private fun readForPress(t: TuyaClient, id: String, trigger: String?): Map<String, Any?> {
        val first = try { t.readState(id) } catch (e: Exception) { emptyMap() }
        if (trigger == null || first[trigger] != null) return first
        return t.readState(id)
    }

    /** v127: o plano grátis da Tuya (IoT Core) vale 1 mês e precisa ser estendido no site; vencido, ela recusa tudo. */
    internal fun planExpired(e: Exception): Boolean =
        (e as? TuyaClient.TuyaException)?.code == 28841002 || e.message.orEmpty().contains("has expired", true)

    private const val PLAN_EXPIRED =
        "O plano grátis da Tuya venceu, e por isso o portão não obedece ao Jarvis. Estenda no site da Tuya, em IoT Core, Extend Trial Period."

    /**
     * Aciona o "botão" do módulo com UM comando só: manda o contrário do valor atual. No módulo da
     * Garen cada mudança no gate1 já é um pulso; ligar e depois desligar dava dois pulsos (o portão
     * começava a abrir e parava).
     */
    private fun press(via: GateVia, code: String, state: Map<String, Any?>) {
        val cur = state[code]
        val on = cur == true || cur?.toString().equals("true", ignoreCase = true)
        Registro.i("portão", "acionando $code: $cur -> ${!on} (um comando só)")
        via.send(code, !on)
    }

    private enum class Pos { OPEN, CLOSED, MIDDLE }

    /**
     * Como ler os fins de curso: "normal" (gate1_fca ligado = aberto), "invertido" (gate1_fca ligado =
     * fechado) ou "" (ainda não sabe, ou a leitura está desligada). Até a v43 o app tentava adivinhar
     * isso pelos dois sensores iguais com o portão andando, e errou; agora só aprende com o que você
     * pede ou ensina (e a v44 já veio com a leitura certa deste portão, tirada do registro).
     */
    private fun sensorMapping(): String = when (cfg.gateSensor) {
        "normal", "invertido" -> cfg.gateSensor
        "desligado" -> ""
        else -> cfg.gateSensorLearned.takeIf { it == "normal" || it == "invertido" } ?: ""
    }

    /** O sensor do fim de curso de ABERTO já avisou alguma vez? (Neste módulo, até agora, nunca.) */
    private fun openSensorWorks(map: String) = if (map == "invertido") cfg.gateFcfSeen else cfg.gateFcaSeen

    /** Anota se cada sensor já foi visto ligado (um módulo pode ter só o de fechado funcionando). */
    private fun noteSensors(fca: Boolean, fcf: Boolean) {
        if (fca && !cfg.gateFcaSeen) cfg.gateFcaSeen = true
        if (fcf && !cfg.gateFcfSeen) cfg.gateFcfSeen = true
    }

    /**
     * Onde o portão está pelos fins de curso. Sem o sensor de aberto (como neste módulo), os dois
     * desligados = não está fechado (aberto, ou andando). null = ainda não sabe ler os sensores.
     */
    private fun gatePos(fca: Boolean?, fcf: Boolean?): Pos? {
        if (fca == null || fcf == null) return null
        noteSensors(fca, fcf)
        val map = sensorMapping()
        if (map.isEmpty()) return null
        val atClosed = if (map == "invertido") fca else fcf
        val atOpen = if (map == "invertido") fcf else fca
        return when {
            atClosed && !atOpen -> Pos.CLOSED
            atOpen && !atClosed -> Pos.OPEN
            atOpen && atClosed -> Pos.MIDDLE
            openSensorWorks(map) -> Pos.MIDDLE
            else -> Pos.OPEN
        }
    }

    /** Guarda como ler os sensores, a partir de uma leitura em que se sabe a posição do portão. */
    private fun learnMapping(fca: Boolean, fcf: Boolean, isClosed: Boolean, why: String) {
        if (fca == fcf) return
        noteSensors(fca, fcf)
        val map = if (fca != isClosed) "normal" else "invertido"
        val before = sensorMapping()
        cfg.gateSensorLearned = map
        cfg.gateSensor = "auto"
        val what = when {
            before.isEmpty() -> "aprendida"
            before == map -> "confirmada"
            else -> "corrigida"
        }
        Registro.i(
            "portão",
            "leitura dos sensores $what ($why): fca=$fca e fcf=$fcf com o portão ${if (isClosed) "fechado" else "aberto"}; " +
                "daqui para a frente, fca ligado = ${if (map == "normal") "aberto" else "fechado"}",
        )
    }

    /** Configurações: você olha o portão parado e diz como ele está; o app guarda como ler os sensores. */
    fun teachGate(isClosed: Boolean): String {
        val t = tuya ?: return "O portão não está configurado na Tuya."
        val id = cfg.gateDeviceId
        if (id.isBlank()) return "O ID do portão não está configurado."
        val house = houseState()
        val trigger = house?.let(::houseTrigger) ?: garenTrigger(t.profile(id)) ?: return "Este módulo não tem os sensores de fim de curso que eu sei ler."
        val st = house ?: t.readState(id)
        val fca = st["${trigger}_fca"] as? Boolean
        val fcf = st["${trigger}_fcf"] as? Boolean
        if (fca == null || fcf == null) return "O módulo não informou os sensores do portão."
        if (fca == fcf) {
            return if (!isClosed && !fca) {
                "Com o portão aberto, os dois sensores ficam desligados: este módulo só avisa quando o portão está fechado. " +
                    "Com ele fechado, toque em \"O portão está fechado agora\"."
            } else {
                "Os dois sensores estão iguais agora (${trigger}_fca ${onOff(fca)} e ${trigger}_fcf ${onOff(fcf)}): " +
                    "o portão parece estar no meio do caminho. Espere ele parar no fim e toque de novo."
            }
        }
        learnMapping(fca, fcf, isClosed, "você ensinou em Configurações")
        lastRefusal = null
        return "Pronto. Com o portão ${if (isClosed) "fechado" else "aberto"}, os sensores marcam ${trigger}_fca ${onOff(fca)} " +
            "e ${trigger}_fcf ${onOff(fcf)}. É assim que eu vou ler daqui para a frente."
    }

    private fun onOff(b: Boolean) = if (b) "ligado" else "desligado"

    /** Como o app está lendo os sensores agora (para Configurações e para o registro). */
    fun sensorDescription(): String {
        val map = sensorMapping()
        val how = when (cfg.gateSensor) {
            "desligado" -> return "leitura desligada (aciona sem conferir os sensores)"
            "normal", "invertido" -> "fixado na configuração"
            else -> if (map.isEmpty()) return "ainda não aprendida" else "aprendido"
        }
        val open = if (openSensorWorks(map)) "" else "; o sensor de aberto nunca avisou, então os dois desligados = aberto ou andando"
        return "fca ligado = ${if (map == "normal") "aberto" else "fechado"} ($how)$open"
    }

    // ---------- portão na tela principal ----------

    /** A tela principal, para saber na hora quando o portão se mexe depois de um comando. */
    @Volatile var gateListener: ((GateInfo) -> Unit)? = null

    /** true enquanto o app acompanha o portão depois de um comando (a tela não precisa ler também). */
    @Volatile var watching = false
        private set
    @Volatile private var watchSeq = 0

    @Volatile var lastCommandAt = 0L
        private set
    @Volatile private var lastCommandClose = false
    /**
     * Hora de um "fechar" do Jarvis que o sensor de fechado não confirmou em 60 s (0 = nenhum). O módulo às vezes
     * não avisa o fim de curso (12/12, 05:11): a tela diz isso, em vez de só "Aberto". Como o comando é um pulso
     * (o mesmo botão abre e fecha), o app não pode supor que fechou.
     */
    @Volatile private var unconfirmedClose = 0L
    @Volatile private var unconfirmedFca: Boolean? = null
    @Volatile private var lastEnd: GateInfo.State? = null
    @Volatile private var onlineAt = 0L
    @Volatile private var online = true

    /** Há portão configurado (Tuya e o id do aparelho)? Não usa a internet. */
    fun gateConfigured(): Boolean = tuya != null && cfg.gateDeviceId.isNotBlank()

    /**
     * A marcação à mão ainda vale? (veja [GateManual]). Sem leitura do sensor na hora da marcação, a primeira
     * leitura depois vira a referência.
     */
    private fun manualPos(fca: Boolean?): Pos? {
        val state = cfg.gateManualState
        if (state.isEmpty()) return null
        if (fca != null && cfg.gateManualFca.isEmpty()) cfg.gateManualFca = fca.toString()
        return when (GateManual.check(state, cfg.gateManualFca, fca)) {
            GateManual.Result.CLOSED -> Pos.CLOSED
            GateManual.Result.OPEN -> Pos.OPEN
            GateManual.Result.CLEAR -> {
                clearManual("o sensor de fechado mudou (agora ${fca})")
                null
            }
            GateManual.Result.NONE -> null
        }
    }

    private fun clearManual(why: String) {
        if (cfg.gateManualState.isEmpty()) return
        cfg.gateManualState = ""
        cfg.gateManualFca = ""
        Registro.i("portão", "marcação à mão desfeita: $why")
    }

    /**
     * Você tocou no estado (ou no desenho) na tela: marca o portão como [closed] sem acionar nada. Lê o sensor de
     * fechado para saber quando ele mudar. Bloqueia (lê a Tuya): chame fora da thread da tela.
     */
    fun markGateByHand(closed: Boolean): GateInfo {
        var fca: Boolean? = null
        val t = tuya
        val id = cfg.gateDeviceId
        if (t != null && id.isNotBlank()) {
            try {
                val house = houseState()
                val trigger = house?.let(::houseTrigger) ?: garenTrigger(t.profile(id))
                if (trigger != null) fca = (house ?: t.readStateTimed(id, log = false).mapValues { it.value.value })["${trigger}_fca"] as? Boolean
            } catch (e: Exception) { }
        }
        val now = System.currentTimeMillis()
        cfg.gateManualState = if (closed) "fechado" else "aberto"
        cfg.gateManualAt = now
        cfg.gateManualFca = fca?.toString() ?: ""
        lastRefusal = null
        unconfirmedClose = 0L
        Registro.i(
            "portão",
            "marcado à mão na tela: ${if (closed) "fechado" else "aberto"} (não acionei o portão; sensor de fechado: ${fca ?: "sem leitura"})",
        )
        parte("histórico do portão") { PortaoLog.manual(closed, now) }
        return GateInfo(if (closed) GateInfo.State.CLOSED else GateInfo.State.OPEN, now, manual = true)
    }

    /** O próprio Jarvis mandou abrir há menos de [ms] (e não mandou fechar depois)? */
    fun openedByMeWithin(ms: Long): Boolean =
        !lastCommandClose && lastCommandAt > 0L && System.currentTimeMillis() - lastCommandAt in 0 until ms

    /** De onde veio o pedido em andamento (para o histórico do portão): voz, tela, pergunta ao chegar... */
    @Volatile private var cmdOrigin = "voz"
    /** A hora do último comando no histórico do portão (para anotar o que o sensor disse depois). */
    @Volatile private var cmdLogAt = 0L

    private fun markCommand(close: Boolean) {
        lastCommandAt = System.currentTimeMillis()
        lastCommandClose = close
        cmdLogAt = try { PortaoLog.command(close, cmdOrigin, lastCommandAt) } catch (e: Exception) { 0L }
        unconfirmedClose = 0L
        clearManual("o Jarvis acionou o portão")
        // v125 (pedido do Wesley em 20/12): acionou o portão pelo carro, a câmera da garagem abre sozinha, a qualquer distância,
        // para ver se há alguém ou alguma coisa perto do portão
        try { CameraJanela.openForGate(ctx, cmdOrigin) } catch (e: Exception) { }
        if (farCommand) {
            farCommand = false
            val left = (cfg.gateRemoteLeft - 1).coerceAtLeast(0)
            cfg.gateRemoteLeft = left
            if (left == 0) cfg.gateRemoteUntil = 0L
            Registro.i("portão", "comando de longe usado; restam $left")
        }
    }

    /**
     * Durante 60 s depois do comando, acompanha os fins de curso a cada 2,5 s: anota no registro,
     * avisa a tela e, se ainda não sabe ler os sensores, aprende com o pedido. `learnFrom` = (fca, fcf)
     * antes do comando, quando a leitura ainda era desconhecida.
     */
    private fun watchGate(via: GateVia, trigger: String, learnFrom: Pair<Boolean, Boolean>?, close: Boolean) {
        val keys = listOf(trigger, "${trigger}_fca", "${trigger}_fcf", "${trigger}_status")
        val mine = ++watchSeq
        watching = true
        val logAt = cmdLogAt
        val started = System.currentTimeMillis()
        Thread {
            var last = ""
            var from = learnFrom
            var closedSeen = false
            var closedAfter: Long? = null
            var leftClosedAfter: Long? = null
            var lastFca: Boolean? = null
            var lastSt: Map<String, TuyaClient.Reading>? = null
            var shownAt = 0L
            val end = System.currentTimeMillis() + 60_000
            try {
                while (System.currentTimeMillis() < end && watchSeq == mine) {
                    try {
                        val st = via.follow()
                        val now = keys.joinToString(" ") { k -> "$k=${st[k]?.value}" }
                        val moved = now != last
                        if (moved) { Registro.i("portão", "acompanhando: $now"); last = now }
                        val fca = st["${trigger}_fca"]?.value as? Boolean
                        val fcf = st["${trigger}_fcf"]?.value as? Boolean
                        lastSt = st
                        if (fca != null) lastFca = fca
                        val pos = gatePos(fca, fcf)
                        if (pos == Pos.CLOSED) {
                            closedSeen = true
                            if (closedAfter == null) closedAfter = System.currentTimeMillis() - started
                        } else if (pos != null && leftClosedAfter == null) {
                            leftClosedAfter = System.currentTimeMillis() - started
                        }
                        val f = from
                        if (f != null && fca != null && fcf != null && (fca != f.first || fcf != f.second) &&
                            sensorMapping().isEmpty() && cfg.gateSensor == "auto"
                        ) {
                            if (close && fca != fcf) {
                                // pediu para fechar e um sensor acabou de ligar: é o do fim de curso de fechado
                                learnMapping(fca, fcf, isClosed = true, why = "pelo pedido de fechar: o portão chegou ao fim e um sensor ligou")
                                from = null
                            } else if (!close && f.first != f.second) {
                                // pediu para abrir com um sensor ligado, e o portão saiu do lugar: aquele era o de fechado
                                learnMapping(f.first, f.second, isClosed = true, why = "pelo pedido de abrir: o portão saiu do fim em que estava")
                                from = null
                            }
                        }
                        // v128: pela TV de casa lê várias vezes por segundo; a tela só redesenha se mudou, ou a cada 2,5 s
                        if (moved || System.currentTimeMillis() - shownAt >= 2_500L) {
                            shownAt = System.currentTimeMillis()
                            gateListener?.invoke(infoFrom(st, trigger))
                        }
                    } catch (e: Exception) {
                        Registro.w("portão", "acompanhando: ${e.message}")
                    }
                    try { Thread.sleep(via.everyMs) } catch (e: InterruptedException) { break }
                }
                // o histórico do portão: o que o sensor disse no primeiro minuto
                if (watchSeq == mine && logAt > 0L && sensorMapping().isNotEmpty()) {
                    val r = if (close) {
                        closedAfter?.let { "o sensor de fechado confirmou em ${(it / 1000).coerceAtLeast(1)} s" to true }
                            ?: ("o sensor de fechado não confirmou em 60 s; confiro de novo em 2, 5 e 15 min" to false)
                    } else {
                        leftClosedAfter?.let { "saiu do fechado em ${(it / 1000).coerceAtLeast(1)} s" to true }
                            ?: ("o sensor continuou marcando fechado por 60 s" to false)
                    }
                    parte("histórico do portão") { PortaoLog.result(logAt, r.first, r.second) }
                }
                if (close && watchSeq == mine && !closedSeen && sensorMapping().isNotEmpty()) {
                    val closedAt = lastCommandAt
                    unconfirmedClose = closedAt
                    unconfirmedFca = lastFca
                    Registro.i("portão", "o sensor de fechado não avisou em 60 s depois de fechar: a tela avisa que não confirmou (toque no estado para marcar fechado); confiro de novo 2, 5 e 15 min depois")
                    lastSt?.let { st -> parte("tela do portão") { gateListener?.invoke(infoFrom(st, trigger)) } }
                    // a tela volta a ler o portão sozinha enquanto esta conferência espera
                    if (watchSeq == mine) watching = false
                    recheckClosed(via, trigger, mine, closedAt, logAt)
                }
            } finally {
                if (watchSeq == mine) watching = false
            }
        }.start()
    }

    /**
     * Confere de novo o sensor de fechado 2, 5 e 15 minutos depois de um "fechar" que ele não confirmou em 60 s. Em
     * 12/12 o módulo não avisou nenhum dos 3 fechamentos no primeiro minuto, mas o sensor já marcava fechado antes da
     * abertura seguinte: sem esta conferência, a tela (e a pergunta de portão aberto) ficavam com a dúvida.
     * Para se o Jarvis acionar o portão de novo, se a marcação à mão ou o sensor já tirarem a dúvida.
     */
    private fun recheckClosed(via: GateVia, trigger: String, mine: Int, closedAt: Long, logAt: Long) {
        for (min in RECHECK_MIN) {
            val wait = closedAt + min * 60_000L - System.currentTimeMillis()
            if (wait > 0) try { Thread.sleep(wait) } catch (e: InterruptedException) { return }
            if (watchSeq != mine || unconfirmedClose != closedAt) return
            try {
                val st = via.follow()
                val fca = st["${trigger}_fca"]?.value as? Boolean
                val fcf = st["${trigger}_fcf"]?.value as? Boolean
                if (gatePos(fca, fcf) == Pos.CLOSED) {
                    if (unconfirmedClose == closedAt) unconfirmedClose = 0L
                    Registro.i("portão", "o sensor de fechado confirmou na conferência de $min min depois de fechar")
                    if (logAt > 0L) parte("histórico do portão") { PortaoLog.result(logAt, "o sensor de fechado confirmou $min min depois", true) }
                    parte("tela do portão") { gateListener?.invoke(infoFrom(st, trigger)) }
                    return
                }
                Registro.i("portão", "conferência de $min min depois de fechar: o sensor ainda não marca fechado (${trigger}_fca=$fca ${trigger}_fcf=$fcf)")
            } catch (e: Exception) {
                Registro.w("portão", "conferência de $min min depois de fechar: ${e.message}")
            }
        }
        if (logAt > 0L && watchSeq == mine && unconfirmedClose == closedAt) {
            parte("histórico do portão") { PortaoLog.result(logAt, "o sensor de fechado não confirmou nem 15 min depois", false) }
        }
    }

    /** Posição do portão para a tela, pelos fins de curso e pela hora em que o módulo os informou. */
    private fun infoFrom(st: Map<String, TuyaClient.Reading>, trigger: String): GateInfo {
        val fcaR = st["${trigger}_fca"]
        val fcfR = st["${trigger}_fcf"]
        when (manualPos(fcaR?.value as? Boolean)) {
            Pos.CLOSED -> return GateInfo(GateInfo.State.CLOSED, cfg.gateManualAt, manual = true)
            Pos.OPEN -> return GateInfo(GateInfo.State.OPEN, cfg.gateManualAt, manual = true)
            else -> {}
        }
        val pos = gatePos(fcaR?.value as? Boolean, fcfR?.value as? Boolean)
        if (pos == null) {
            return GateInfo(
                GateInfo.State.UNKNOWN,
                note = when {
                    fcaR == null || fcfR == null -> "O módulo não informou os sensores do portão."
                    cfg.gateSensor == "desligado" -> "A leitura dos sensores está desligada em Configurações."
                    else -> "Abra ou feche uma vez pelo Jarvis para eu aprender a ler os sensores."
                },
            )
        }
        val now = System.currentTimeMillis()
        val since = listOfNotNull(fcaR?.time, fcfR?.time).filter { it > 0 }.maxOrNull()?.takeIf { it <= now + 60_000L }
        if (pos == Pos.CLOSED) {
            lastEnd = GateInfo.State.CLOSED
            return GateInfo(GateInfo.State.CLOSED, since)
        }
        if (pos == Pos.OPEN && openSensorWorks(sensorMapping())) {
            lastEnd = GateInfo.State.OPEN
            return GateInfo(GateInfo.State.OPEN, since)
        }
        // não está fechado (e o sensor de aberto não confirma): andando, aberto, ou parado no meio
        val recentCommand = now - lastCommandAt in 0 until TRAVEL_MS
        val leftRecently = since != null && now - since < TRAVEL_MS
        val state = when {
            recentCommand -> if (lastCommandClose) GateInfo.State.CLOSING else GateInfo.State.OPENING
            leftRecently && lastEnd == GateInfo.State.CLOSED -> GateInfo.State.OPENING
            leftRecently && lastEnd == GateInfo.State.OPEN -> GateInfo.State.CLOSING
            pos == Pos.OPEN -> GateInfo.State.OPEN
            else -> GateInfo.State.PARTLY
        }
        if (state == GateInfo.State.OPEN) lastEnd = GateInfo.State.OPEN
        val uc = unconfirmedClose
        if (uc > 0L && (state == GateInfo.State.OPEN || state == GateInfo.State.PARTLY)) {
            val fca = fcaR?.value as? Boolean
            // o sensor mudou depois: vale ele de novo
            if (fca != null && unconfirmedFca != null && fca != unconfirmedFca) {
                unconfirmedClose = 0L
            } else {
                return GateInfo(state, since, note = "Fechei às ${Fmt.clock(uc)}, mas o sensor não confirmou. Se fechou, toque aqui.")
            }
        }
        return GateInfo(state, if (recentCommand) lastCommandAt else since)
    }

    /** v128: o último estado que a TV de casa contou, se dá para usar (senão null: vale a nuvem). */
    private fun houseState(): Map<String, Any?>? = PortaoCasa.timed()?.mapValues { it.value.value }?.takeIf { houseTrigger(it) != null }

    private fun houseInfo(): GateInfo? {
        val st = PortaoCasa.timed() ?: return null
        return houseTrigger(st.mapValues { it.value.value })?.let { infoFrom(st, it) }
    }

    /** v128: a TV de casa avisou que o portão mudou: a tela mostra na hora (depois de um comando, quem avisa é o [watchGate]). */
    fun houseMoved() {
        if (watching) return
        val show = gateListener ?: return
        houseInfo()?.let(show)
    }

    /** Lê a posição do portão para a tela, sem encher o registro. Bloqueia: chame fora da thread da tela. */
    fun gateInfo(): GateInfo {
        val t = tuya
        val id = cfg.gateDeviceId
        if (t == null || id.isBlank()) {
            return GateInfo(GateInfo.State.NOT_SET, note = "Configure o portão em Configurações.")
        }
        // v128: pela TV de casa, sem internet e sem gastar consulta da Tuya
        houseInfo()?.let { return it }
        return try {
            val now = System.currentTimeMillis()
            if (now - onlineAt !in 0..5 * 60_000L) {
                online = try { t.details(id, log = false).online } catch (e: Exception) { online }
                onlineAt = now
            }
            if (!online) return GateInfo(GateInfo.State.OFFLINE, note = "O módulo do portão está sem internet.")
            val p = t.profile(id)
            val st = t.readStateTimed(id, log = false)
            val trigger = garenTrigger(p)
            if (trigger != null) return infoFrom(st, trigger)
            val sensor = st.entries.firstOrNull { (k, v) -> v.value is Boolean && k.lowercase() in SENSOR_CODES }
            if (sensor != null) {
                val open = sensor.value.value as Boolean
                return GateInfo(if (open) GateInfo.State.OPEN else GateInfo.State.CLOSED, sensor.value.time.takeIf { it > 0 })
            }
            GateInfo(GateInfo.State.UNKNOWN, note = "Este módulo não informa se o portão está aberto.")
        } catch (e: Exception) {
            val m = e.message.orEmpty()
            GateInfo(
                GateInfo.State.OFFLINE,
                note = when {
                    e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException ->
                        "Sem internet para ler o portão agora."
                    // v127: antes de "sem permissão" e do texto em inglês da Tuya
                    planExpired(e) -> "O plano grátis da Tuya venceu. Estenda no site dela, em IoT Core."
                    m.contains("offline", true) || m.contains("2001") -> "O módulo do portão está sem internet."
                    else -> "A Tuya não respondeu ($m)."
                },
            )
        }
    }

    /** Aberto, fechado ou andando, pelos sensores do módulo (para a pergunta "o portão está aberto?"). */
    fun doGateStatus(): String {
        val t = tuya ?: return "O portão não está configurado na Tuya."
        val id = cfg.gateDeviceId
        if (id.isBlank()) return "O ID do portão não está configurado."
        val house = houseState()
        val st = house ?: t.readState(id)
        val trigger = house?.let(::houseTrigger) ?: garenTrigger(t.profile(id))
        val answer = if (trigger != null) {
            val fca = st["${trigger}_fca"] as? Boolean
            val fcf = st["${trigger}_fcf"] as? Boolean
            val pos = gatePos(fca, fcf)
            val moving = System.currentTimeMillis() - lastCommandAt in 0 until TRAVEL_MS
            when {
                fca == null || fcf == null -> "O módulo não informou a posição do portão."
                pos == null -> "Ainda não sei ler os sensores do portão. Depois que eu abrir ou fechar o portão uma vez, eu aprendo."
                pos == Pos.CLOSED -> "O portão está fechado."
                moving -> if (lastCommandClose) "O portão está fechando." else "O portão está abrindo."
                pos == Pos.OPEN -> "O portão está aberto."
                else -> "O portão está no meio do caminho, ou se mexendo."
            }
        } else {
            val sensor = st.entries.firstOrNull { (k, v) -> v is Boolean && k.lowercase() in SENSOR_CODES }
            when (sensor?.value) {
                true -> "O portão está aberto."
                false -> "O portão está fechado."
                else -> "O módulo do portão não tem sensor de aberto ou fechado."
            }
        }
        Registro.i("portão", "estado perguntado: $answer (" + st.entries.joinToString(" ") { "${it.key}=${it.value}" } + ")")
        return answer
    }

    /** "true"/"false" viram liga/desliga, números viram número, o resto vai como texto. */
    private fun parseValue(v: String): Any = when {
        v.equals("true", true) || v.equals("ligado", true) || v.equals("on", true) -> true
        v.equals("false", true) || v.equals("desligado", true) || v.equals("off", true) -> false
        v.toIntOrNull() != null -> v.toInt()
        else -> v
    }

    private val SENSOR_CODES = listOf("doorcontact_state", "door_state", "contact_state", "door_contact_state")

    fun doSetLight(light: Light, on: Boolean): String {
        val t = tuya ?: return "Tuya não configurada."
        t.setSwitch(light.deviceId, light.code, on)
        return "${light.name} ${if (on) "ligada" else "desligada"}."
    }

    fun doAllLights(on: Boolean): String {
        if (lights.isEmpty()) return "Nenhuma luz cadastrada."
        return lights.joinToString(" ") {
            try { doSetLight(it, on) } catch (e: Exception) { "${it.name}: erro (${e.message})." }
        }
    }

    /** v130: o navegador para este pedido: o que ele disse ([app]) ou o escolhido em Configurações. */
    internal fun navFor(app: String?): String {
        val a = (app ?: cfg.navApp).lowercase()
        return if (a.contains("maps") || a.contains("google")) "maps" else if (a.contains("waze")) "waze" else "jarvis"
    }

    /**
     * Abre a rota até o destino: no próprio Jarvis (v130, [Navegador]), no Waze ou no Maps.
     * Um lugar com nome ou endereço é convertido em coordenadas, para a navegação começar sem toque na tela. Pedidos
     * genéricos ("posto mais próximo") vão pela busca do Waze, que sabe o que está aberto.
     */
    fun doNavigate(destination: String, app: String?, nearby: Boolean): String {
        if (destination.isBlank()) return "Faltou o destino."
        val nav = navFor(app)
        // "o trabalho" salvo (v78): a rota certa, com o tempo de viagem
        if (cfg.work() != null && SaidaDeCasa.isWork(destination)) return SaidaDeCasa.openRoute(ctx, "navegar", nav)
        // v86: "casa" é a casa salva. Em 14/12, "para casa" virou uma busca pela palavra "casa" e o Waze foi aberto para um
        // lugar com esse nome em outro estado.
        val home = cfg.home()
        var before = ""
        if (nav == "jarvis" && !nearby) {
            val target = if (home != null && isHome(destination)) Navegador.Alvo("casa", home.first, home.second, casa = true)
            else Geo.lookup(destination, CarLocation.recent() ?: CarLocation.lastNamed())?.let { Navegador.Alvo(it.name, it.lat, it.lon) }
            if (target != null) {
                val r = Navegador.iniciar(ctx, target, "voz")
                if (r.ok || !r.tentaWaze) return r.frase
                // o serviço de rotas não deu conta: o Waze, como antes
                before = r.frase + " "
            }
        } else {
            // duas vozes guiando atrapalham: a rota daqui sai quando ele pede outro navegador
            Navegador.encerrar("rota pedida no ${if (nav == "maps") "Maps" else "Waze"}")
        }
        val first = if (nav == "maps") "maps" else "waze"
        if (home != null && isHome(destination)) return before + navigateHome(home, first)
        val order = if (first == "waze") listOf("waze", "maps") else listOf("maps", "waze")
        for (which in order) {
            val message: String
            val intent: Intent
            if (which == "waze") {
                val place = if (nearby) null else Geo.lookup(destination, CarLocation.recent() ?: CarLocation.lastNamed())
                lastPlace = place
                val uri = if (place != null) {
                    message = "Navegação iniciada no Waze para ${place.name}."
                    "waze://?ll=${place.lat},${place.lon}&navigate=yes"
                } else {
                    message = "Abri o Waze com a busca por $destination. Falta tocar no resultado para confirmar."
                    "waze://?q=" + Uri.encode(destination) + "&navigate=yes"
                }
                intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.waze")
            } else {
                message = "Rota para $destination aberta no Google Maps."
                intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(destination)))
                    .setPackage("com.google.android.apps.maps")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
                // v100: com as coordenadas, o destino fica guardado para o posto no caminho (sem coordenadas, vale a casa)
                try {
                    val place = lastPlace
                    if (which == "waze" && place != null) Destino.set(ctx, place.name, place.lat, place.lon) else Destino.clear(ctx)
                } catch (e: Exception) { }
                return before + message
            } catch (e: ActivityNotFoundException) {
                // tenta o outro app
            }
        }
        return "Nem o Waze nem o Google Maps estão instalados na multimídia."
    }

    /** v100: o lugar achado na última navegação pelo Waze (para o [Destino]). */
    @Volatile private var lastPlace: Place? = null

    /**
     * O destino é a casa? "casa", "minha casa", "pra casa", "voltar para casa", "home". "Casa da minha mãe" ou "Casa
     * Bahia" não são.
     */
    internal fun isHome(destination: String): Boolean {
        val w = plainWords(destination)
        return w.any { it == "casa" || it == "home" } && w.all { it in HOME_WORDS }
    }

    private val HOME_WORDS = setOf(
        "casa", "home", "minha", "a", "o", "para", "pra", "pro", "de", "em", "ir", "voltar", "volta", "ate", "rota",
        "caminho", "nossa", "la", "me", "leva", "levar", "vamos", "bora",
    )

    /** Abre a navegação até a casa salva (as coordenadas não vão para o registro nem para a fala). */
    private fun navigateHome(home: Pair<Double, Double>, first: String): String {
        val ll = String.format(Locale.US, "%.6f,%.6f", home.first, home.second)
        val order = if (first == "waze") listOf("waze", "maps") else listOf("maps", "waze")
        for (which in order) {
            val intent = if (which == "waze") {
                Intent(Intent.ACTION_VIEW, Uri.parse("waze://?ll=$ll&navigate=yes")).setPackage("com.waze")
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$ll")).setPackage("com.google.android.apps.maps")
            }
            try {
                ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                // v100: o destino volta a ser a casa (o posto no caminho confere a autonomia até ela)
                try { Destino.clear(ctx) } catch (e: Exception) { }
                return if (which == "waze") "Navegação para casa iniciada no Waze." else "Rota para casa aberta no Google Maps."
            } catch (e: ActivityNotFoundException) {
                // tenta o outro app
            }
        }
        return "Nem o Waze nem o Google Maps estão instalados na multimídia."
    }

    /** Manda a mensagem para o Jarvis pelo WhatsApp da multimídia. */
    /**
     * Em que ordem tentar os WhatsApps: o escolhido em Configurações; no automático, primeiro o que
     * mostrou notificação por último (é o que está com a conta conectada), depois o Business e o normal.
     */
    private fun whatsappOrder(): List<String> = when (cfg.whatsappApp) {
        "business" -> listOf(WhatsAppSender.BUSINESS)
        "normal" -> listOf("com.whatsapp")
        else -> (listOf(cfg.whatsappSeen).filter { it in WhatsAppSender.WHATSAPP_PACKAGES } +
            listOf(WhatsAppSender.BUSINESS, "com.whatsapp")).distinct()
    }

    /** [notifyOnly] (v106): só pelo "Responder" da notificação, sem abrir o WhatsApp na tela (com o carro andando). */
    fun doSendJarvis(message: String, notifyOnly: Boolean = false): String {
        Registro.i("whatsapp", "recado para o Jarvis do trabalho: \"${forLog(message.take(300))}\"")
        WhatsAppSender.returnToApp = !overlayMode
        if (message.isBlank()) return "Faltou a mensagem para o Jarvis."
        val number = cfg.jarvisNumber
        if (number.isBlank()) return "O número do WhatsApp do Jarvis não está configurado."

        // 1º: pelo "Responder" da notificação do Jarvis (não abre nada na tela)
        if (JarvisListener.replyViaNotification(ctx, message, whatsappOrder())) {
            return "Mensagem enviada ao Jarvis. A resposta dele será lida em voz alta quando chegar."
        }
        if (notifyOnly) return NO_REPLY_YET
        // 2º: abre a conversa no WhatsApp e aperta Enviar
        // (o envio automático depende do serviço de acessibilidade estar rodando, não só ligado)
        val auto = WhatsAppSender.isEnabled(ctx) && WhatsAppSender.ensureRunning(ctx)
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(message))
        var opened = false
        for (pkg in whatsappOrder()) {
            try {
                if (auto) WhatsAppSender.arm()
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                Registro.i("whatsapp", "abri o ${WhatsAppSender.label(pkg)} com a mensagem")
                opened = true
                break
            } catch (e: ActivityNotFoundException) {
                // não está instalado: tenta o outro
            }
        }
        if (!opened) {
            // v85: nada abriu: o "Enviar" não fica armado (antes ficava até 45 s pronto para qualquer conversa)
            WhatsAppSender.disarm()
            return "O WhatsApp não está instalado na multimídia."
        }
        if (!auto) return "Deixei a mensagem escrita no WhatsApp, mas o envio automático não está funcionando agora. Toque em enviar."
        // espera até 25 s pela resposta; o serviço continua tentando até 45 s se o WhatsApp demorar
        return if (WhatsAppSender.awaitSent(25_000))
            "Mensagem enviada ao Jarvis. A resposta dele será lida em voz alta quando chegar."
        else
            "O WhatsApp está demorando para abrir. A mensagem já está escrita e eu aperto o enviar assim que o botão aparecer."
    }


    // ---------- buscar no mapa (estilo Grok) ----------

    private const val WAZE = "com.waze"

    /** Abre a busca no Waze e devolve os nomes que apareceram na lista de resultados. */
    fun doShowOnMap(query: String): String {
        if (query.isBlank()) return "Faltou o que procurar."
        if (!WhatsAppSender.ensureRunning(ctx)) return "O serviço de acessibilidade do Jarvis está parado; não consigo ler o mapa."
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("waze://?q=" + Uri.encode(query)))
            .setPackage(WAZE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(intent) } catch (e: ActivityNotFoundException) { return "O Waze não está instalado." }
        // espera os resultados carregarem
        var names = emptyList<String>()
        for (i in 0 until 8) {
            Thread.sleep(1000)
            names = mapResults(WhatsAppSender.frontTexts(WAZE), query)
            if (names.size >= 2) break
        }
        if (names.isEmpty()) return "O Waze abriu a busca por $query, mas não consegui ler os resultados na tela."
        lastMapResults = names
        return "Resultados que apareceram no Waze, na ordem da tela: " +
            names.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString("; ")
    }

    /** Toca no resultado escolhido no Waze e inicia a rota. */
    fun doPickOnMap(choice: String): String {
        if (choice.isBlank()) return "Faltou dizer qual opção."
        val n = choice.trim().toIntOrNull()
        val target = if (n != null && n in 1..lastMapResults.size) lastMapResults[n - 1] else choice
        val picked = WhatsAppSender.clickFront(WAZE, listOf(target), 6000)
            ?: return "Não achei \"$target\" na tela do Waze. A lista ainda está aberta?"
        // v130: a rota agora é a do Waze: a daqui (se houver) sai
        Navegador.encerrar("lugar escolhido no Waze")
        Thread.sleep(2000)
        val go = WhatsAppSender.clickFront(WAZE, listOf("Ir agora", "Vamos", "Ir", "Iniciar", "Go now", "Go", "Let's go"), 7000)
        // v100: a rota foi escolhida no Waze (sem as coordenadas aqui): o posto no caminho volta a contar até a casa
        try { Destino.clear(ctx) } catch (e: Exception) { }
        return if (go != null) "Rota iniciada para $picked."
        else "Abri $picked no Waze, mas não achei o botão de iniciar a rota; toque em Ir."
    }

    @Volatile private var lastMapResults: List<String> = emptyList()

    /** Filtra os textos da tela do Waze para ficar só com nomes de lugares. */
    private fun mapResults(texts: List<String>, query: String): List<String> {
        val noise = Regex("(?i)^(\\d+([.,]\\d+)?\\s*(km|m|min|h)\\b.*|aberto.*|fechado.*|abre.*|fecha.*|.*\\bkm\\b.*|cancelar|voltar|pesquisar.*|buscar.*|resultados.*|ver mais.*|patrocinado|anúncio|\\$+|\\d+[.,]\\d|\\d+)$")
        val q = query.trim().lowercase()
        return texts.map { it.trim() }
            .filter { it.length in 3..60 && !noise.matches(it) && it.lowercase() != q && !it.contains("\n") }
            .filter { t -> !t.matches(Regex("(?i).*(rua|av\\.?|avenida|rodovia|br-|ro-)\\s.*")) || t.length < 25 }
            .distinct()
            .take(6)
    }

    // ---------- tempo ----------

    /** Previsão do tempo para o Claude: onde o carro está, ou numa cidade. */
    fun doWeather(city: String): String {
        return try {
            if (city.isBlank()) {
                val here = CarLocation.get(ctx, 2500) ?: CarLocation.recent()
                    ?: return "Não consegui a localização do carro para ver o tempo."
                Weather.summary(Weather.forCar(here.lat, here.lon, here.city))
            } else {
                val place = Geo.lookup(city, CarLocation.recent()) ?: return "Não achei a cidade \"$city\"."
                Weather.summary(Weather.fetch(place.lat, place.lon, place.name.substringBefore(',').trim()))
            }
        } catch (e: java.io.IOException) {
            "Não consegui a previsão do tempo agora: ${e.message}"
        }
    }

    // ---------- perguntas do próprio app (sim ou não) ----------

    private class Pending(
        val id: Long, val question: String, val at: Long, val close: Boolean, val onNo: (() -> Unit)?,
        /** v115: a ação pode abrir outro app (o recado abre o WhatsApp): a tela não volta a ouvir por cima dele. */
        val leftApp: Boolean,
        val action: () -> String,
    ) {
        /** Respondida (por voz ou sinal de luz) ou cancelada: a ação nunca roda duas vezes. */
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    /** A pergunta que a próxima fala responde (some com qualquer fala, como antes). */
    @Volatile private var pending: Pending? = null
    /** A mesma pergunta, para o sinal de luz alta: vale 1 minuto, mesmo depois de uma fala que não era sim nem não. */
    @Volatile private var flashable: Pending? = null
    private val pendingSeq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * O app perguntou algo por conta própria (chegando em casa: "quer que eu abra o portão?"; saindo:
     * "quer que eu feche?"). Se a próxima fala for sim (ou vier um sinal de luz alta), faz [action]; se for
     * não, deixa para lá; qualquer outra coisa segue o caminho normal.
     */
    /**
     * Uma pergunta do app esperando "sim" ou "não". v106: o sinal de luz alta só responde às perguntas do portão
     * ([flash]); as outras (posto no caminho, rota do trabalho, janelas ao desligar) são feitas andando ou sem relação
     * com o portão, e ligar a luz alta para enxergar respondia "sim" sem querer.
     */
    fun askConfirm(
        question: String, close: Boolean, onNo: (() -> Unit)? = null, flash: Boolean = false, leftApp: Boolean = false, action: () -> String,
    ) {
        val p = Pending(pendingSeq.incrementAndGet(), question, System.currentTimeMillis(), close, onNo, leftApp, action)
        pending?.done?.set(true)
        flashable?.done?.set(true)
        pending = p
        flashable = if (flash) p else null
        if (flash) try { FlashYes.watch(ctx, p.id) } catch (e: Throwable) { Falhas.anota("sim pelo sinal de luz", e) }
    }

    /** A pergunta [id] ainda espera um sinal de luz alta? */
    fun flashWaiting(id: Long): Boolean {
        val f = flashable ?: return false
        return f.id == id && !f.done.get() && System.currentTimeMillis() - f.at < FlashYes.WINDOW_MS
    }

    /** Alguma pergunta do app esperando resposta agora (por voz ou sinal de luz)? */
    fun hasQuestion(): Boolean {
        val now = System.currentTimeMillis()
        val f = flashable
        if (f != null && !f.done.get() && now - f.at in 0 until FlashYes.WINDOW_MS) return true
        return voicePending()
    }

    /**
     * v85: a próxima fala ainda responde a pergunta? (Qualquer outra fala gasta a pergunta, como antes; o sinal de luz
     * alta continua valendo pelo minuto dele.) A janelinha usa isto para insistir em "diga sim ou não": antes ela
     * insistia o minuto inteiro, mesmo depois de a pergunta já ter sido gasta, e um "sim" depois não fazia nada.
     */
    fun voicePending(): Boolean {
        val p = pending ?: return false
        return !p.done.get() && System.currentTimeMillis() - p.at in 0 until 90_000L
    }

    /**
     * v85: a fala responde a pergunta pendente (sim ou não, do jeito que [classifyReply] entende)? A janelinha confere
     * isto antes de tratar a fala como despedida: "pode fechar" e "fecha a janela" eram tomados por "tchau", a
     * janelinha fechava e o portão (ou a janela) ficava aberto.
     */
    fun repliesToQuestion(text: String): Boolean {
        val p = pending ?: return false
        if (!voicePending()) return false
        return replyTo(p, text) != Reply.OTHER
    }

    /** v115: a pergunta do recado tem as palavras dela ("pode mandar", "manda", "não manda"); as outras, as do assunto. */
    private fun replyTo(p: Pending, text: String): Reply =
        if (p.question.startsWith(WORK_CONFIRM)) classifyReply(text, false, MESSAGE_WORDS, SEND_VERBS, OPEN_VERBS + CLOSE_VERBS)
        else classifyReply(text, p.close, objectsFor(p.question))

    /**
     * v85: desiste da pergunta pendente (despedida com a pergunta no ar): nem a voz nem o sinal de luz alta acionam
     * depois. Antes, "tchau" ou "deixa" fechavam a janelinha e o sinal de luz continuava armado por um minuto.
     */
    fun cancelPending(why: String) {
        val p = pending
        val f = flashable
        val q = (p ?: f)?.takeIf { !it.done.get() }?.question
        p?.done?.set(true)
        f?.done?.set(true)
        pending = null
        flashable = null
        if (q != null) Registro.i("pergunta", "\"${forLog(q)}\" -> deixada de lado ($why)")
    }

    /** Número da pergunta que ainda espera um sinal de luz (0 = nenhuma). */
    fun questionId(): Long = flashable?.takeIf { !it.done.get() }?.id ?: 0L

    /** Sinal de luz alta depois da pergunta [id]: vale como "sim". Fala o resultado pela janelinha. */
    fun confirmByFlash(app: Context, id: Long) {
        val f = flashable ?: return
        if (f.id != id || System.currentTimeMillis() - f.at > FlashYes.WINDOW_MS) return
        if (!f.done.compareAndSet(false, true)) return
        if (pending === f) pending = null
        flashable = null
        Registro.i("pergunta", "\"${forLog(f.question)}\" -> sim (sinal de luz alta)")
        val text = try { f.action() } catch (e: Exception) { "Não consegui: ${e.message}" }
        Registro.i("resposta", "\"$text\"")
        android.os.Handler(android.os.Looper.getMainLooper()).post { OverlayService.say(app, text) }
    }

    private fun confirmAnswer(text: String): Answer? {
        val p = pending ?: return null
        pending = null
        if (p.done.get() || System.currentTimeMillis() - p.at !in 0..90_000L) return null
        return when (replyTo(p, text)) {
            Reply.NO -> {
                if (!p.done.compareAndSet(false, true)) return null
                if (flashable === p) flashable = null
                Registro.i("pergunta", "\"${forLog(p.question)}\" -> não (\"${forLog(text)}\")")
                parte("resposta não") { p.onNo?.invoke() }
                Answer("Tudo bem.", false)
            }
            Reply.YES -> {
                // o sinal de luz pode ter respondido no mesmo instante: a ação nunca roda duas vezes
                if (!p.done.compareAndSet(false, true)) return null
                if (flashable === p) flashable = null
                Registro.i("pergunta", "\"${forLog(p.question)}\" -> sim (\"${forLog(text)}\")")
                Answer(p.action(), p.leftApp)
            }
            Reply.OTHER -> {
                Registro.i("pergunta", "\"${forLog(p.question)}\" -> a fala não era sim nem não; segue como pedido normal")
                null
            }
        }
    }

    enum class Reply { YES, NO, OTHER }

    /**
     * v85: a fala é um sim, um não, ou outra coisa? Só vale uma resposta curta, feita só de palavras de resposta e do
     * assunto da pergunta: "sim", "pode", "pode fechar", "abre o portão, por favor", "claro que sim" (sim); "não",
     * "agora não", "deixa aberto", "pode deixar", "não precisa" (não). Antes bastava a primeira palavra: com a pergunta
     * do portão no ar, "abre o Spotify", "pode tocar uma música" ou "vai pra casa da minha mãe" acionavam o portão.
     * O verbo contrário ("abre" na pergunta de fechar) e qualquer palavra fora disso seguem o caminho normal.
     */
    internal fun classifyReply(
        text: String,
        close: Boolean,
        objects: Set<String> = GATE_WORDS,
        verbs: Set<String> = if (close) CLOSE_VERBS else OPEN_VERBS,
        opposite: Set<String> = if (close) OPEN_VERBS else CLOSE_VERBS,
    ): Reply {
        val words = plainWords(text)
        if (words.isEmpty() || words.size > 9) return Reply.OTHER
        if (words.any { it in opposite }) return Reply.OTHER
        if (words.any { it in NEGATIVE }) {
            // "não, pode abrir" e "não, sim" ficam para o caminho normal (dá para entender dos dois jeitos)
            if ("sim" in words || ("pode" in words && words.any { it in verbs })) return Reply.OTHER
            return if (words.all { it in NO_OK || it in verbs || it in objects }) Reply.NO else Reply.OTHER
        }
        val hasYes = words.any { it in YES_WORDS || it in verbs }
        return if (hasYes && words.all { it in YES_WORDS || it in FILLER || it in verbs || it in objects }) Reply.YES else Reply.OTHER
    }

    /** As palavras da fala, sem acento, pontuação e "Jarvis" ("Pode, Jarvis! Abre aí." -> pode, abre, ai). */
    internal fun plainWords(text: String): List<String> {
        val noAccents = java.text.Normalizer.normalize(text.lowercase(Locale("pt", "BR")), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return noAccents.replace(Regex("[^a-z0-9 ]"), " ")
            .split(' ')
            .filter { it.isNotBlank() && it != "jarvis" && it != "jarvi" }
    }

    /** O assunto da pergunta, pelas palavras dela: a janela do carro, a rota, ou o portão. */
    internal fun objectsFor(question: String): Set<String> {
        val q = plainWords(question)
        return when {
            q.any { it == "janela" || it == "janelas" } -> WINDOW_WORDS
            q.any { it == "rota" || it == "waze" } -> ROUTE_WORDS
            else -> GATE_WORDS
        }
    }

    private val OPEN_VERBS = setOf("abre", "abra", "abrir", "abrindo")
    private val CLOSE_VERBS = setOf("fecha", "feche", "fechar", "fechando")
    private val YES_WORDS = setOf(
        "sim", "pode", "quero", "isso", "claro", "ok", "okay", "beleza", "manda", "positivo", "uhum", "aham", "ta",
        "vai", "bora", "faz", "certeza", "certo", "confirmo", "confirma", "perfeito", "show", "yes",
    )
    private val FILLER = setOf(
        "por", "favor", "mesmo", "ai", "la", "ja", "entao", "e", "que", "pra", "pro", "para", "mim", "agora", "logo",
        "rapido", "rapidinho", "obrigado", "obrigada", "valeu", "brigado", "opa", "ah", "oi", "ue", "uai", "hum", "bom",
        "com", "ver", "ser", "eu", "voce", "senhor", "cara", "pfv", "pf", "sim",
    )
    private val NEGATIVE = setOf("nao", "nem", "negativo", "dispenso", "deixa", "deixar", "cancela", "cancelar", "nada", "nenhum")
    private val NO_OK = NEGATIVE + setOf(
        "precisa", "agora", "obrigado", "obrigada", "valeu", "brigado", "pra", "la", "pode", "melhor", "assim", "mesmo",
        "ta", "bom", "por", "enquanto", "quero", "e", "isso", "aberto", "aberta", "fechado", "fechada", "como", "esta",
        "ja", "eu", "que", "comigo", "depois", "hoje", "ainda", "cara", "senhor", "obg", "claro", "de", "jeito", "abro", "fecho",
    )
    /** v115: a resposta a "Pode mandar?" (o recado para o Jarvis do trabalho). */
    internal val MESSAGE_WORDS = setOf(
        "o", "a", "ele", "ela", "isso", "assim", "mensagem", "recado", "pergunta", "pro", "pra", "para", "do", "da", "trabalho", "empresa",
    )
    internal val SEND_VERBS = setOf("manda", "mande", "mandar", "mandando", "envia", "envie", "enviar", "enviando")
    internal val GATE_WORDS = setOf("o", "a", "os", "as", "ele", "ela", "portao", "portoes", "garagem", "de", "da", "do", "casa")
    internal val WINDOW_WORDS = setOf("o", "a", "os", "as", "ela", "elas", "janela", "janelas", "vidro", "vidros", "do", "da", "carro", "todas", "tudo")
    internal val ROUTE_WORDS = setOf(
        "o", "a", "ela", "rota", "waze", "caminho", "trabalho", "pro", "pra", "para", "no", "na", "do", "mapa",
        // v100: o posto no caminho ("quer que eu coloque o próximo no Waze?": "coloca", "pode colocar", "mostra")
        "coloca", "coloque", "colocar", "bota", "boto", "poe", "ponha", "posto", "postos", "proximo", "mostra", "mostre",
        "mostrar", "leva", "levar", "me", "esse", "este", "nele", "perto",
    )

    // ---------- ferramentas do Claude ----------

    fun execTool(name: String, args: JSONObject): String {
        val started = System.currentTimeMillis()
        val result = try {
            when (name) {
                "abrir_portao" -> doGate(close = false)
                "fechar_portao" -> doGate(close = true)
                "estado_do_portao" -> doGateStatus()
                "previsao_do_tempo" -> doWeather(args.optString("cidade"))
                "controlar_luz" -> {
                    val nome = args.optString("nome")
                    val ligar = args.optBoolean("ligar")
                    if (nome.equals("todas", ignoreCase = true)) {
                        doAllLights(ligar)
                    } else {
                        val light = lights.firstOrNull { it.name.equals(nome, ignoreCase = true) }
                        if (light == null) "Luz '$nome' não encontrada. Luzes cadastradas: ${lights.joinToString { it.name }}."
                        else doSetLight(light, ligar)
                    }
                }
                "mostrar_no_mapa" -> doShowOnMap(args.optString("busca"))
                "escolher_no_mapa" -> doPickOnMap(args.optString("opcao"))
                "navegar" -> doNavigate(args.optString("destino"), args.optString("app").ifBlank { null }, args.optBoolean("perto_de_mim", false))
                "enviar_ao_jarvis" -> doSendJarvis(args.optString("mensagem"))
                "dados_do_carro" -> CarVoice.data(ctx)
                "janelas_do_carro" -> CarVoice.windows(
                    ctx,
                    args.optString("quais", "todas").ifBlank { "todas" },
                    args.optString("acao"),
                    if (args.has("porcentagem") && !args.isNull("porcentagem")) args.optInt("porcentagem") else null,
                )
                "ar_do_carro" -> CarVoice.ac(
                    ctx,
                    optBool(args, "ligar"),
                    if (args.has("temperatura") && !args.isNull("temperatura")) args.optInt("temperatura") else null,
                    if (args.has("ventilacao") && !args.isNull("ventilacao")) args.optInt("ventilacao") else null,
                    optBool(args, "automatico"),
                    optBool(args, "recircular"),
                    args.optString("lado").ifBlank { null },
                )
                // v85: sem "acao" não abre (antes o padrão era abrir)
                "porta_malas" -> when (args.optString("acao")) {
                    "abrir" -> CarVoice.trunk(ctx, true)
                    "fechar" -> CarVoice.trunk(ctx, false)
                    else -> "Não ficou claro se é para abrir ou fechar o porta-malas."
                }
                // pela voz não libera: precisa do PIN, digitado na tela
                "liberar_portao_de_longe" -> "Liberar o portão de longe é só pela tela, com o PIN: toque em Liberar de longe, embaixo dos botões do portão."
                "controlar_musica" -> Musica.run(ctx, args.optString("acao"))
                "abrir_app" -> AbrirApp.open(ctx, args.optString("nome"), args.optString("aba").ifBlank { null })
                "painel_de_instrumentos" -> Painel.byVoice(ctx, args.optString("acao"))
                "resumo_da_semana" -> Semana.byVoice(ctx, args.optBoolean("enviar", false))
                "rota_aberta" -> Navegador.byVoice(ctx, args.optString("acao"))
                "protocolo" -> Protocolo.byVoice(ctx, args.optString("tipo"), args.optString("destino").ifBlank { null })
                "placar_da_economia" -> Placar.byVoice(ctx)
                "manutencao" -> Manutencao.byVoice(
                    ctx,
                    args.optString("acao", "consultar"),
                    args.optString("item").ifBlank { null },
                    if (args.has("km") && !args.isNull("km")) args.optInt("km") else null,
                    args.optString("data").ifBlank { null },
                )
                "trabalho_e_saida" -> SaidaDeCasa.byVoice(ctx, args.optString("acao", "consultar"), args.optString("endereco").ifBlank { null })
                // v126: a câmera da garagem pelo Claude (qualquer jeito de pedir)
                "camera_da_garagem" -> CameraJanela.whyNot(ctx) ?: run {
                    CameraJanela.open(ctx, "voz, pelo Claude")
                    "Abrindo a câmera da garagem."
                }
                else -> "Ferramenta desconhecida: $name"
            }
        } catch (e: Exception) {
            Registro.e("ferramenta", "$name falhou", e)
            "Erro: ${e.message}"
        }
        // o endereço do trabalho não vai para o registro (v78); v85: nem coordenadas ou o nome do trabalho em outras ferramentas
        val shown = if (name == "trabalho_e_saida") "$name ${args.optString("acao")} -> (resposta guardada só na tela)" else forLog("$name $args -> $result")
        Registro.i("ferramenta", "$shown (${System.currentTimeMillis() - started} ms)")
        return result
    }

    private fun optBool(args: JSONObject, key: String): Boolean? =
        if (args.has(key) && !args.isNull(key)) args.optBoolean(key) else null

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "input_schema", JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required))
            )

    fun buildTools(): JSONArray {
        val names = JSONArray()
        lights.forEach { names.put(it.name) }
        names.put("todas")

        val list = JSONArray()
        if (cfg.carEnabled) carTools().forEach { list.put(it) }
        return list
            .put(tool(
                "abrir_portao",
                "Abre o portão da garagem de casa. Se os sensores disserem que já está aberto, não aciona; chamada de novo logo depois, aciona.",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "fechar_portao",
                "Fecha o portão da garagem de casa. Se os sensores disserem que já está fechado, não aciona; chamada de novo logo depois, aciona.",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "controlar_musica",
                "Controla a música que está tocando no carro: próxima, anterior, pausar ou tocar. Não escolhe música por nome.",
                JSONObject().put("acao", JSONObject().put("type", "string")
                    .put("enum", JSONArray().put("proxima").put("anterior").put("pausar").put("tocar"))),
                listOf("acao")
            ))
            .put(tool(
                "estado_do_portao",
                "Diz se o portão de casa está aberto, fechado ou no meio do caminho, pelos sensores do módulo.",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "previsao_do_tempo",
                "Tempo agora, nas próximas horas e nos próximos 7 dias (temperatura, céu, chance de chuva), onde o carro está ou numa cidade.",
                JSONObject().put("cidade", JSONObject().put("type", "string")
                    .put("description", "Só se o usuário perguntar de outro lugar (ex.: Porto Velho). Vazio = onde o carro está.")),
                emptyList()
            ))
            .put(tool(
                "controlar_luz",
                "Liga ou desliga uma luz da casa, ou todas de uma vez.",
                JSONObject()
                    .put("nome", JSONObject().put("type", "string").put("enum", names)
                        .put("description", "Nome da luz, ou 'todas'"))
                    .put("ligar", JSONObject().put("type", "boolean")
                        .put("description", "true para ligar, false para desligar")),
                listOf("nome", "ligar")
            ))
            .put(tool(
                "mostrar_no_mapa",
                "Abre o Waze com a busca (ex.: pizzaria, restaurante, posto) e devolve os lugares que apareceram no mapa, perto do carro.",
                JSONObject().put("busca", JSONObject().put("type", "string").put("description", "O que procurar, em poucas palavras")),
                listOf("busca")
            ))
            .put(tool(
                "escolher_no_mapa",
                "Escolhe um dos lugares mostrados por mostrar_no_mapa e inicia a rota no Waze.",
                JSONObject().put("opcao", JSONObject().put("type", "string").put("description", "O número da opção (1, 2, 3...) ou o nome do lugar, como apareceu na lista")),
                listOf("opcao")
            ))
            .put(tool(
                "navegar",
                "Calcula a rota até um destino e começa a guiar: no mapa do próprio Jarvis (o padrão, com voz nas curvas) ou, se o " +
                    "usuário pedir ou tiver escolhido, no Waze ou no Google Maps.",
                JSONObject()
                    .put("destino", JSONObject().put("type", "string")
                        .put("description", "Endereço ou nome do lugar, o mais completo possível: inclua a cidade e o estado sempre que o usuário disser ou der para saber pela conversa"))
                    .put("perto_de_mim", JSONObject().put("type", "boolean")
                        .put("description", "true quando o pedido é genérico e depende de onde o carro está (ex.: posto de gasolina mais próximo, uma farmácia); false para um lugar com nome ou um endereço"))
                    .put("app", JSONObject().put("type", "string").put("enum", JSONArray().put("jarvis").put("maps").put("waze"))
                        .put("description", "Só preencha se o usuário pedir um app específico")),
                listOf("destino")
            ))
            .put(tool(
                "rota_aberta",
                "Sobre a rota que está guiando agora no mapa do próprio Jarvis (não a do Waze): quanto_falta (km, minutos e hora da " +
                    "chegada), repetir (a próxima virada), encerrar, abrir_no_waze (continua o mesmo destino no Waze), silenciar " +
                    "(tira a voz das viradas), voz (volta a falar) e refazer (calcula de novo de onde o carro está).",
                JSONObject().put("acao", JSONObject().put("type", "string").put(
                    "enum", JSONArray().put("quanto_falta").put("repetir").put("encerrar").put("abrir_no_waze").put("silenciar").put("voz").put("refazer"),
                )),
                listOf("acao")
            ))
            .put(tool(
                "enviar_ao_jarvis",
                "Envia uma mensagem de WhatsApp para o Jarvis do trabalho (o assistente do usuário no servidor da empresa; ele também " +
                    "o chama de \"meu Jarvis da empresa\" ou \"do serviço\"). " +
                    "A resposta chega depois e o carro a lê sozinho; você não a recebe.",
                JSONObject()
                    .put("mensagem", JSONObject().put("type", "string")
                        .put("description", "O pedido para o Jarvis, com as palavras do usuário")),
                listOf("mensagem")
            ))
            .put(tool(
                "abrir_app",
                "Abre um aplicativo instalado na multimídia pelo nome (Spotify, YouTube, Waze, o app do radar...) ou a tela do " +
                    "próprio Jarvis, que pode abrir numa aba (Jarvis, Estrada, Viagem, Última hora, Pneus ou Portão). " +
                    "Use quando ele pedir para abrir um app ou uma tela. Para rota, use navegar.",
                JSONObject()
                    .put("nome", JSONObject().put("type", "string")
                        .put("description", "O nome do app como ele falou (\"Spotify\", \"radar\", \"Jarvis\")"))
                    .put("aba", JSONObject().put("type", "string")
                        .put("description", "Só para o Jarvis: a aba pedida (Jarvis, Estrada, Viagem, Última hora, Pneus ou Portão)")),
                listOf("nome")
            ))
            .put(tool(
                "painel_de_instrumentos",
                "Mostra a tela do Jarvis (velocidade, ACC e o carro da frente) no painel de instrumentos do carro, ou tira de " +
                    "lá e o painel volta ao original. Use quando ele pedir para mandar para o painel ou tirar do painel.",
                JSONObject()
                    .put("acao", JSONObject().put("type", "string").put("enum", JSONArray().put("mostrar").put("tirar"))),
                listOf("acao")
            ))
            .put(tool(
                "resumo_da_semana",
                "O resumo dos últimos 7 dias do carro: km, viagens, parte no elétrico, litros e gasto, consumo, motor a " +
                    "combustão, pneus e próxima revisão. Com enviar=true manda também no WhatsApp dele (o número do registro). " +
                    "Ele chega sozinho no domingo depois das 18h.",
                JSONObject()
                    .put("enviar", JSONObject().put("type", "boolean")
                        .put("description", "true = mandar no WhatsApp; false = só ler")),
                emptyList()
            ))
            .put(tool(
                "protocolo",
                "Liga um protocolo de direção (v100): viagem = a rota (se ele disser o destino; sem ele, o Waze com o pop-up da Estrada), " +
                    "vista do mapa, música e a conferência de autonomia e pneus; cidade = janelinha pequena, vista do carro, " +
                    "música e a bateria; casa = rota para casa e se dá para chegar sem abastecer. Use quando ele pedir um " +
                    "protocolo ou um modo (\"modo viagem\", \"ativa o protocolo casa\").",
                JSONObject()
                    .put("tipo", JSONObject().put("type", "string").put("enum", JSONArray().put("viagem").put("cidade").put("casa")))
                    .put("destino", JSONObject().put("type", "string")
                        .put("description", "Só no de viagem, se ele disser para onde (com a cidade)")),
                listOf("tipo")
            ))
            .put(tool(
                "camera_da_garagem",
                "Abre a câmera da garagem de casa ao vivo, numa janelinha por cima dos outros apps (mostra o portão e a frente " +
                    "da garagem; fora de casa vem pelo Tailscale). Use quando ele pedir para ver a garagem, o portão, as imagens " +
                    "ou o vídeo da câmera, ou quem está no portão.",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "placar_da_economia",
                "O placar da economia (v100): quanto ele economizou em reais hoje, nos últimos 7 dias e no mês, comparado com um " +
                    "sedã só a gasolina rodando os mesmos km (com a gasolina e a energia da tomada que o King gastou).",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "manutencao",
                "A manutenção do carro (BYD King DM-i: revisão a cada 12.000 km ou 12 meses; troca de óleo; rodízio dos pneus). " +
                    "acao=consultar diz quando é a próxima de cada uma; acao=feita anota a última (\"fiz a revisão com 24 mil\", " +
                    "\"troquei o óleo hoje\"). Sem km, vale o hodômetro de agora.",
                JSONObject()
                    .put("acao", JSONObject().put("type", "string").put("enum", JSONArray().put("consultar").put("feita")))
                    .put("item", JSONObject().put("type", "string").put("enum", JSONArray().put("revisao").put("oleo").put("rodizio").put("todas"))
                        .put("description", "Só com acao=feita: qual foi feita (revisão da BYD inclui o óleo: use revisao)"))
                    .put("km", JSONObject().put("type", "integer")
                        .put("description", "A quilometragem em que foi feita (\"24 mil\" = 24000)"))
                    .put("data", JSONObject().put("type", "string")
                        .put("description", "A data em que foi feita, dd/mm/aaaa (se ele disser)")),
                listOf("acao")
            ))
            .put(tool(
                "trabalho_e_saida",
                "O trabalho dele e a saída de casa (nos dias úteis de manhã, ao ligar o carro em casa: o tempo, o resumo do dia " +
                    "pelo Jarvis do trabalho e a rota). acao: rota = abrir a rota para o trabalho e dizer o tempo de " +
                    "viagem; salvar_aqui = o lugar onde o carro está é o trabalho; endereco = salvar pelo endereço dito; apagar; " +
                    "consultar; testar_saida = fazer a saída de casa agora.",
                JSONObject()
                    .put("acao", JSONObject().put("type", "string").put(
                        "enum", JSONArray().put("rota").put("salvar_aqui").put("endereco").put("apagar").put("consultar").put("testar_saida"),
                    ))
                    .put("endereco", JSONObject().put("type", "string")
                        .put("description", "Só com acao=endereco: o endereço do trabalho como ele falou, com a cidade")),
                listOf("acao")
            ))
    }

    /** As ferramentas do carro (dados, janelas, ar e porta-malas). */
    private fun carTools(): List<JSONObject> {
        val which = JSONArray().apply { CarVoice.WHICH.keys.forEach { put(it) } }
        val actions = JSONArray().apply { CarVoice.ACTIONS.forEach { put(it) } }
        return listOf(
            tool(
                "dados_do_carro",
                "Lê o carro agora: bateria, tanque, autonomia, temperatura lá fora (sensor do carro), ar-condicionado, " +
                    "janelas, portas e porta-malas, travas, pneus (calibragem e alertas), marcha, velocidade, hodômetro e consumo médio.",
                JSONObject(), emptyList()
            ),
            tool(
                "janelas_do_carro",
                "Abre, fecha, deixa uma fresta, abre até a metade ou para as janelas do carro. Diz depois em que ponto cada uma ficou.",
                JSONObject()
                    .put("quais", JSONObject().put("type", "string").put("enum", which)
                        .put("description", "Quais janelas. 'dianteiras' = motorista e passageiro; 'traseiras' = as duas de trás"))
                    .put("acao", JSONObject().put("type", "string").put("enum", actions)
                        .put("description", "abrir = toda aberta; meio = até a metade; fresta = só um pouco, para ventilar; parar = para onde estiver"))
                    .put("porcentagem", JSONObject().put("type", "integer")
                        .put("description", "Só se ele disser um ponto (ex.: 'abre 30%'): quanto aberta, de 0 (fechada) a 100 (toda aberta)")),
                listOf("quais", "acao")
            ),
            tool(
                "ar_do_carro",
                "Ar-condicionado do carro: ligar, desligar, temperatura, ventilação, automático e recirculação. Preencha só o que ele pediu.",
                JSONObject()
                    .put("ligar", JSONObject().put("type", "boolean").put("description", "true liga, false desliga"))
                    .put("temperatura", JSONObject().put("type", "integer").put("description", "Graus Celsius, de 17 a 33"))
                    .put("lado", JSONObject().put("type", "string").put("enum", JSONArray().put("motorista").put("passageiro"))
                        .put("description", "Só se ele falar de um lado; vazio = os dois"))
                    .put("ventilacao", JSONObject().put("type", "integer").put("description", "Força do vento, de 1 a 7"))
                    .put("automatico", JSONObject().put("type", "boolean").put("description", "true = colocar no automático"))
                    .put("recircular", JSONObject().put("type", "boolean").put("description", "true = recircular o ar de dentro; false = puxar ar de fora")),
                emptyList()
            ),
            tool(
                "porta_malas",
                "Abre ou fecha o porta-malas. Só funciona com o carro parado no P.",
                JSONObject().put("acao", JSONObject().put("type", "string").put("enum", JSONArray().put("abrir").put("fechar"))),
                listOf("acao")
            ),
        )
    }

    /**
     * O texto de sistema do Claude em duas partes: a fixa (regras, ferramentas, luzes), que a API guarda no cache por
     * 1 hora e cobra 10% nas chamadas seguintes, e a do momento (hora e onde o carro está), que muda a cada pedido.
     */
    /**
     * v106 (auditoria SEG-10): a posição vai ao Claude com 3 casas (uns 100 m), não 5 (1 m): a cidade e o bairro bastam para
     * as respostas, e as ferramentas que precisam da posição exata (rota, mapa, tempo) a pegam no próprio aparelho.
     */
    fun systemPrompt(here: CarLocation.Here? = null, before: Pair<CarLocation.Here, Long>? = null): ClaudeClient.Prompt {
        val names = if (lights.isEmpty()) "nenhuma" else lights.joinToString { it.name }
        val now = java.text.SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy, HH:mm", Locale("pt", "BR")).format(java.util.Date())
        val zone = java.util.TimeZone.getDefault().id
        val search = if (cfg.webSearch && claude?.webSearchRefused != true)
            "Você pode pesquisar na internet quando a pergunta depender de informação atual (notícias, preços, horários, resultados); pesquise sem pedir permissão. " +
                "Depois de pesquisar, responda com frases suas, completas e claras, em até quatro frases, citando o lugar e a data a que a informação se refere; não cole trechos soltos das páginas nem leia endereços de sites. " +
                "No histórico, respostas suas que começam com ${ClaudeClient.SEARCH_MARK} vieram de uma pesquisa real que você fez: trate-as como pesquisadas e nunca diga que não foram. Nunca escreva essa marca nas suas respostas."
        else
            "Você não tem pesquisa na internet nesta sessão."
        val place = if (here != null) {
            val where = listOfNotNull(here.street, here.city, here.region).joinToString(", ")
            "O carro está agora em " + (if (where.isNotBlank()) where else "local sem endereço conhecido") +
                " (latitude %.3f, longitude %.3f).".format(Locale.US, here.lat, here.lon)
        } else if (before != null) {
            // v80: sem GPS agora, mas com a última posição conhecida (o carro costuma estar no mesmo lugar)
            val (h, at) = before
            val where = listOfNotNull(h.street, h.city, h.region).joinToString(", ")
            val mins = ((System.currentTimeMillis() - at) / 60_000L).coerceAtLeast(0L)
            "Sem sinal de GPS agora (garagem ou estacionamento coberto). A última posição conhecida, de " +
                (if (mins < 120) "$mins minutos atrás" else "${mins / 60} horas atrás") + ", era em " +
                (if (where.isNotBlank()) where else "local sem endereço conhecido") +
                " (latitude %.3f, longitude %.3f).".format(Locale.US, h.lat, h.lon) +
                " Para lugares pedidos sem a cidade (shopping, restaurante, posto), procure primeiro nessa cidade, sem perguntar."
        } else "A localização do carro não está disponível; se o pedido depender dela, pergunte a cidade ou o bairro."
        val abilities = if (cfg.carEnabled) "abrir o portão de casa, ligar ou desligar luzes, abrir a rota no navegador, mandar mensagem ao Jarvis e ler e comandar o carro (janelas, ar-condicionado e porta-malas)"
            else "abrir o portão de casa, ligar ou desligar luzes, abrir a rota no navegador e mandar mensagem ao Jarvis"
        val carRules = if (cfg.carEnabled) {
            "Para qualquer pergunta sobre o carro (bateria, tanque, autonomia, temperatura lá fora agora, ar, janelas, portas, pneus, quilometragem, consumo), use dados_do_carro e responda só o que foi perguntado, com os números dele; se ele não mandar um dado, diga que o carro não informou. " +
                "Use janelas_do_carro, ar_do_carro e porta_malas só quando o usuário pedir claramente; \"está quente\" ou \"está abafado\" não é pedido: pergunte se ele quer que você ligue o ar ou abra uma janela. " +
                "Depois de um comando, repita em poucas palavras o que a ferramenta disse que aconteceu; se ela disser que o carro recusou ou que nada se mexeu, diga isso, sem fingir que deu certo. " +
                "Exceção à regra do tempo: a temperatura lá fora agora vem de dados_do_carro (sensor do carro); se o carro não informar, use previsao_do_tempo. Para previsão, chuva e outros lugares, use previsao_do_tempo."
        } else {
            "As funções do carro (janelas, ar, dados) estão desligadas nas Configurações do Jarvis; se pedirem, diga isso."
        }
        val fixed = """
            Você é o Jarvis, o assistente de voz na central multimídia do carro do usuário (um BYD King), e fala português do Brasil. Quando ele começa a frase com "Jarvis", está falando com você.
            Ele também tem o Jarvis do trabalho (que ele chama também de "meu Jarvis da empresa" ou "do serviço"), outro assistente, no servidor da empresa, que só é alcançado por WhatsApp com a ferramenta enviar_ao_jarvis.
            O usuário está dirigindo e não toca na tela: responda em no máximo três frases curtas, sem markdown, listas ou emojis, porque a resposta será lida em voz alta.
            Com as ferramentas você pode: $abilities.
            Só acione o portão quando o usuário pedir isso claramente: use abrir_portao para abrir e fechar_portao para fechar. Se a ferramenta disser que o portão já está aberto ou fechado, repita isso; se o usuário insistir (ex.: "não, está fechado, abre"), use a ferramenta de novo, porque na segunda vez ela confia nele e aciona. O portão só é acionado com o carro perto de casa: se a ferramenta disser que não acionou por causa da distância ou da localização, repita o motivo. Liberar o portão de longe (2 comandos em 5 minutos) é só pela tela, com o PIN: se pedirem por voz, diga para tocar em Liberar de longe, embaixo dos botões do portão. Para música (próxima, anterior, pausar, tocar), use controlar_musica. Para saber se o portão está aberto ou fechado (ex.: "o portão fechou?"), use estado_do_portao; não acione o portão para isso. Para tempo, temperatura, chuva ou previsão, use previsao_do_tempo (não pesquise na internet) e responda só o que foi perguntado, em uma ou duas frases.
            Quando o usuário pedir algo de trabalho (obras, equipe, relatórios, a empresa) ou disser para mandar, perguntar ou avisar algo ao Jarvis do trabalho, use enviar_ao_jarvis com as palavras dele. Não invente a resposta do Jarvis do trabalho: diga apenas que a mensagem foi enviada e que a resposta será lida quando chegar.
            Para ir ao trabalho ou saber quanto tempo leva até lá ("me leva pro trabalho", "quanto tempo até o trabalho"), use trabalho_e_saida com acao=rota, não navegar. Revisão, troca de óleo e rodízio dos pneus: use manutencao. O resumo da semana do carro: use resumo_da_semana.
            Rotas: use navegar com o nome do lugar e a cidade; a rota abre no mapa do próprio Jarvis e ele mesmo fala as viradas. Repita só a frase que a ferramenta devolver (distância, tempo e hora da chegada; a hora não conta o trânsito de agora). Com a rota aberta ("quanto falta", "encerra a rota", "qual a próxima", "continua no Waze"), use rota_aberta.
            Protocolos e modos de direção ("protocolo viagem", "modo cidade", "ativa o protocolo casa"): use protocolo e repita o que ele disse que fez. Quanto ele economizou, o placar da economia, comparação com carro a gasolina: use placar_da_economia.
            Depois de usar uma ferramenta, confirme em poucas palavras o que aconteceu; se der erro, diga isso de forma simples.
            No histórico, trechos que começam com ${ClaudeClient.ACTIONS_MARK} são um registro interno das ferramentas que você já usou e do resultado; nunca escreva esse registro nas suas respostas.
            $carRules
            $search
            Pedidos de lugar perto (restaurante, pizzaria, lanchonete, posto, farmácia, "estou com fome"): use mostrar_no_mapa, que abre o Waze com os lugares no mapa. Fale até três nomes da lista que voltou e pergunte qual ele quer. Quando ele escolher ("o primeiro", "a segunda", o nome), use escolher_no_mapa com o número ou o nome. Se mostrar_no_mapa não funcionar, pesquise na internet perto de onde o carro está e, quando ele escolher, use navegar com o nome e a cidade. Se ele pedir para ir direto a um tipo de lugar sem escolher ("me leva num posto"), use navegar com perto_de_mim igual a true.
            Se a sua resposta terminar com uma pergunta, o carro volta a ouvir para a resposta do usuário.
            Quando houver opções ou detalhes (lugares, resultados, passos), responda em duas partes, exatamente assim:
            FALA: uma frase curta, só com o essencial e os nomes, terminando com a pergunta (ex.: "Achei três: Pizzaria Bella, Forno a Lenha e Don Mario. Qual você quer?").
            TELA: uma opção por linha, numeradas (1., 2., 3.), cada uma com o nome e no máximo oito palavras de detalhe (bairro, avaliação, se está aberta).
            A FALA é lida em voz alta; a TELA só aparece escrita. Quando o usuário escolher pelo número ou pelo nome, entenda qual é. Para respostas simples, sem opções, não use FALA nem TELA.
            Luzes cadastradas: $names.
        """.trimIndent()
        val live = "Agora são $now (relógio da central, fuso $zone). Use isso para responder data e hora.\n$place"
        return ClaudeClient.Prompt(fixed, live)
    }


    /**
     * "manda pro Jarvis ...", "pergunta pro Jarvis ...", "avisa o Jarvis que ...": recado direto para o
     * Jarvis do trabalho (com as variações que o reconhecimento de voz costuma escrever).
     * Só "Jarvis, ..." no começo da frase é com o próprio carro.
     */
    private val FORWARD = Regex(
        "^\\s*(?:(?:ei|ok|olá|oi)\\s+)?(?:j[aá]rvis[\\s,.:;!?-]+)?" +
            "(manda|mande|mandar|envia|envie|enviar|pergunta|pergunte|perguntar|avisa|avise|avisar|fala|fale|falar|diz|diga|" +
            "dizer|repassa|repasse|repassar)\\s+" +
            "(?:(?:uma\\s+)?mensagem\\s+)?(?:pro|pra|para\\s+o|para|ao|o)\\s+(?:meu\\s+)?" +
            "(?:j[aá]rvis|j[aá]rvi|jarves|djarvis)" +
            "(?:\\s+d[oa]\\s+(?:trabalho|empresa|servi[çc]o))?\\b[\\s,.:;!?-]*(?:que\\s+)?",
        RegexOption.IGNORE_CASE,
    )
}
