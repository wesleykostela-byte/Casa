package com.wesley.jarvisagente

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Voz em tempo real (Gemini Live): conversa contínua e natural, você pode interromper.
 * O Gemini só cuida da VOZ; tudo que mexe no aparelho é delegado pela ferramenta "usar_celular" (comando local → Claude).
 *
 * Conforme a documentação atual (ai.google.dev, set–nov/2026):
 *  - sessão com `sessionResumption` (guarda o último handle "resumable"), `contextWindowCompression` (sem limite de 15 min de
 *    áudio) e troca transparente de conexão: no `goAway` (ou aos 9 min) abre uma conexão nova com o handle, troca o
 *    microfone para ela quando o setup volta e só então fecha a velha; queda inesperada → reconecta com o handle e com o áudio
 *    dos últimos 2 s guardado;
 *  - `gemini-3.8-live`: função assíncrona (NON_BLOCKING) é o padrão; o resultado volta com `scheduling` AO LADO de `response`
 *    (campo de FunctionResponse): AÇÃO → SILENT (só entra no contexto), PERGUNTA/RESPOSTA → WHEN_IDLE (o modelo fala). Até a
 *    v1.0.17 ele ia dentro de `response`, onde o servidor o ignora e vale o padrão WHEN_IDLE: depois de cada ação o modelo era
 *    chamado a falar de novo e repetia o pedido ou soltava uma frase em inglês (log de 22/12);
 *  - modelos de áudio nativo não aceitam `speechConfig.languageCode` (o idioma vai nas instruções); a transcrição de entrada
 *    leva `languageCodes: [pt-BR]` e `customVocabulary` ("Jarvis", apps, contatos);
 *  - VAD automático com fim de fala mais curto (600 ms) e início menos sensível (ruído/eco não interrompem a fala);
 *  - no `interrupted` a fala é cortada na hora (pausa + descarta o buffer do AudioTrack + fila);
 *  - o servidor fecha a frase em 600 ms de silêncio: pedido que termina no meio ("colocar o log para") espera o resto e vira um
 *    só ([LiveText.cut]); fala que aparece depois de uma ação sem o usuário ter dito nada só sai se for para ele ([LiveText.stray]).
 * Toda chamada de ferramenta recebe exatamente uma resposta, exceto as que o próprio servidor cancelou.
 */
class GeminiLive(
    private val ctx: Context,
    private val prefs: Prefs,
    private val cb: Callbacks
) {

    interface Callbacks {
        /** Executa o pedido no celular (bloqueia) e devolve (resultado, falar?). */
        fun runTask(request: String): Pair<String, Boolean>
        /** Interrompe a tarefa em andamento (o usuário pediu outra coisa). */
        fun cancelTask()
        fun onUserText(text: String)
        fun onAssistantText(text: String)
        fun onState(state: String)       // conectando | ouvindo | falando | agindo | desligado
        fun onEnd(reason: String)
        /** Termos para a transcrição acertar: nomes de apps e contatos ("Jarvis" já vai sempre). */
        fun vocabulary(): List<String> = emptyList()
        /** O pedido parou no meio ("colocar o log para"): mostra que ainda está ouvindo o resto. */
        fun onIncomplete(text: String) {}
    }

    private val lock = Any()
    @Volatile private var active = false
    @Volatile private var conn: Conn? = null          // conexão que recebe o microfone
    @Volatile private var next: Conn? = null          // conexão nova sendo preparada (goAway)
    @Volatile private var resumeHandle: String? = null
    @Volatile private var handleAt = 0L
    @Volatile private var everReady = false
    @Volatile private var minimalSetup = false
    private var reconnects = 0
    private var failedFresh = 0
    @Volatile private var migrateWhenIdle = false
    @Volatile private var modelTalking = false
    @Volatile private var lastActivityAt = 0L
    @Volatile private var lastUserSpeechAt = 0L

    /** Tempo sem fala do usuário nem ação para desligar sozinho (como no modo clássico). */
    @Volatile var idleLimitMs = VoiceSession.IDLE_LIMIT_MS

    private val taskExec = Executors.newSingleThreadExecutor()
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val userLine = StringBuilder()
    private val botLine = StringBuilder()

    val isActive: Boolean get() = active

    /** [A6b] true = não manda o áudio do microfone ao Gemini (enquanto a voz do aparelho fala uma resposta privada). */
    @Volatile var holdMic = false

    private fun now() = SystemClock.elapsedRealtime()

    // =====================================================================================================  ciclo de vida

    fun start() {
        holdMic = false
        synchronized(lock) {
            if (active) return
            active = true; everReady = false; reconnects = 0; failedFresh = 0
            resumeHandle = null; migrateWhenIdle = false; modelTalking = false
            lastActivityAt = now(); lastUserSpeechAt = 0L
            quietAfter = false; verdict = 0; waitingAudio.clear(); lastReq = ""; lastReqAt = 0L; lastCallAt = 0L; lastIgnoredKey = ""; headDone = ""
            askedTextAt = 0L; calledInTurn = false
            cb.onState("conectando")
            conn = Conn(null).also { it.open() }
        }
    }

    fun stop(reason: String = "Voz desligada.") {
        val c: Conn?; val n: Conn?
        synchronized(lock) {
            if (!active) return
            active = false
            c = conn; n = next; conn = null; next = null
        }
        try { c?.ws?.close() } catch (_: Exception) {}
        try { n?.ws?.close() } catch (_: Exception) {}
        cancelCalls { true }
        stopAudio()
        cb.onState("desligado")
        cb.onEnd(reason)
    }

    private fun url() = "$base/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
            URLEncoder.encode(prefs.geminiKey, "UTF-8")

    /** Uma conexão WebSocket (a atual ou a nova, durante a troca). Eventos de conexões velhas são ignorados. */
    private inner class Conn(val resume: String?) : MiniWebSocket.Listener {
        val ws = MiniWebSocket(url(), this)
        @Volatile var ready = false
        val openedAt = now()
        fun open() = ws.connect()
        fun send(text: String): Boolean = ws.sendText(text)

        override fun onOpen() {
            JLog.i("GEMINI", "Conectado; enviando setup (modelo ${prefs.geminiModel}${if (resume != null) ", retomando sessão" else ""})")
            send(setupMessage(prefs, resume, vocab(), minimalSetup).toString())
        }
        override fun onText(text: String) = onMessage(this, text)
        override fun onClosed(code: Int, reason: String) = onConnEnd(this, code, reason)
        override fun onFailure(e: Exception) = onConnEnd(this, -1, e.message ?: e.javaClass.simpleName)
    }

    private fun vocab(): List<String> = try { cb.vocabulary() } catch (_: Exception) { emptyList() }

    // =====================================================================================================  mensagens

    private fun onMessage(c: Conn, text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { JLog.e("GEMINI", "mensagem não-JSON: ${text.take(200)}"); return }
        if (!active) return
        if (m.has("setupComplete")) { setupDone(c); return }
        m.optJSONObject("sessionResumptionUpdate")?.let { u ->
            val h = u.optString("newHandle")
            if (u.optBoolean("resumable") && h.isNotEmpty() && (c === conn || c === next)) { resumeHandle = h; handleAt = now() }
        }
        if (c !== conn) return                       // a conexão nova só conta depois da troca
        when {
            m.has("serverContent") -> handleContent(m.getJSONObject("serverContent"))
            m.has("toolCall") -> handleToolCall(c, m.getJSONObject("toolCall"))
            m.has("toolCallCancellation") -> {
                val ids = m.getJSONObject("toolCallCancellation").optJSONArray("ids")
                JLog.i("GEMINI", "Chamada de ferramenta cancelada pelo Gemini: $ids")
                val set = HashSet<String>(); if (ids != null) for (i in 0 until ids.length()) set.add(ids.optString(i))
                cancelCalls { it.id in set }
            }
            m.has("goAway") -> {
                val left = m.optJSONObject("goAway")?.optString("timeLeft").orEmpty()
                JLog.i("GEMINI", "Servidor vai encerrar a conexão em $left: renovando")
                migrate()
            }
            m.has("error") -> JLog.e("GEMINI", "Erro: ${text.take(500)}")
        }
    }

    private fun setupDone(c: Conn) {
        var old: Conn? = null
        synchronized(lock) {
            if (!active) return
            if (c === next) {                          // troca transparente: o microfone passa para a conexão nova
                old = conn; conn = c; next = null
            } else if (c !== conn) return
            c.ready = true
            everReady = true; reconnects = 0; failedFresh = 0
        }
        if (old != null) {
            JLog.i("GEMINI", "Sessão renovada sem cortar a conversa")
            try { old?.ws?.close() } catch (_: Exception) {}
        } else JLog.i("GEMINI", if (c.resume != null) "Sessão retomada" else "Sessão pronta")
        startAudio()
        flushMicBuffer(c)
        cb.onState(if (jobs.isNotEmpty()) "agindo" else "ouvindo")
    }

    @Volatile private var lastMigrateAt = 0L

    /** Renova a conexão com o último handle. Se o modelo estiver falando, espera o turno acabar. */
    private fun migrate() {
        synchronized(lock) {
            if (!active || next != null) return
            lastMigrateAt = now()
            val h = resumeHandle
            if (h == null) { JLog.i("GEMINI", "Sem handle para retomar: quando a conexão cair, recomeço do zero"); return }
            if (modelTalking) { migrateWhenIdle = true; return }
            migrateWhenIdle = false
            next = Conn(h).also { it.open() }
        }
    }

    private fun onConnEnd(c: Conn, code: Int, reason: String) {
        JLog.i("GEMINI", "Conexão ${if (code < 0) "falhou" else "fechada"}: ${if (code >= 0) "$code " else ""}${reason.take(200)}")
        val wasCurrent: Boolean
        synchronized(lock) {
            if (!active) return
            if (c === next) {                          // a renovação falhou: segue na atual; tenta de novo do jeito normal se ela cair
                next = null
                if (c.resume != null && !c.ready && looksLikeBadHandle(reason)) resumeHandle = null
                return
            }
            wasCurrent = c === conn
            if (!wasCurrent) return
            conn = null
        }
        // Caiu no meio de uma fala: o fim do turno não vem mais (sem isto a música ficava baixa e a voz não desligava sozinha).
        if (modelTalking) { modelTalking = false; playQueue.offer(Chunk(playGen, 0, EMPTY)) }
        userLine.setLength(0); botLine.setLength(0); waitingAudio.clear(); verdict = 0
        // Setup recusado por campo opcional: tenta uma vez com o setup mínimo.
        if (!c.ready && !minimalSetup && code >= 0 && looksLikeSetupField(reason)) {
            JLog.i("GEMINI", "Setup recusado (${reason.take(120)}); conectando com o setup mínimo")
            minimalSetup = true
            reconnect(0); return
        }
        // Modelo que não aceita "scheduling" (o de raciocínio estendido fecha com 1007): deixa de mandar e segue a conversa.
        if (c.ready && !noScheduling && (reason.contains("schedul", true) || code == 1007 && now() - scheduledAt < 3_000)) {
            noScheduling = true
            JLog.i("GEMINI", "Este modelo não aceita o aviso de silêncio (scheduling): sigo sem ele")
        }
        if (!c.ready && c.resume != null) {            // o handle não serviu (expirou?): recomeça do zero
            resumeHandle = null
            reconnect(300); return
        }
        if (!everReady) {
            failedFresh++
            if (code >= 0 && code != 1000 && reason.isNotBlank()) { end("Gemini recusou: ${reason.take(160)}"); return }
            if (failedFresh >= 2) { end("Não consegui conectar ao Gemini: ${reason.take(160)}"); return }
            reconnect(1000); return
        }
        reconnect(if (reconnects == 0) 200L else 500L * (1 shl (reconnects - 1).coerceAtMost(4)))
    }

    private fun reconnect(delay: Long) {
        if (reconnects >= 6) { end("A conexão com o Gemini caiu."); return }
        reconnects++
        cb.onState("conectando")
        Thread({
            try { Thread.sleep(delay) } catch (_: InterruptedException) { return@Thread }
            synchronized(lock) {
                if (!active || conn != null) return@Thread
                val h = resumeHandle?.takeIf { now() - handleAt < HANDLE_TTL_MS }
                conn = Conn(h).also { it.open() }
            }
        }, "gemini-reconnect").apply { isDaemon = true }.start()
    }

    private fun end(reason: String) {
        synchronized(lock) { if (!active) return }
        stop(reason)
    }

    private fun looksLikeSetupField(r: String) = SETUP_FIELDS.any { r.contains(it, ignoreCase = true) }
    private fun looksLikeBadHandle(r: String) = r.contains("handle", true) || r.contains("resum", true)

    // =====================================================================================================  conteúdo

    /**
     * A última coisa que o modelo recebeu foi o resultado de uma AÇÃO (calada) e o usuário não falou nada desde então: o que o
     * modelo disser agora ninguém pediu. Segura o som até dar para ler o começo e só deixa passar se for para o usuário.
     */
    @Volatile private var quietAfter = false
    private var verdict = 0                                  // 0 = ainda não dá para saber, 1 = pode falar, 2 = não é para ele
    private val waitingAudio = ArrayList<Chunk>()

    private fun handleContent(sc: JSONObject) {
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            lastUserSpeechAt = now(); lastActivityAt = lastUserSpeechAt
            if (quietAfter && newSpeech()) { quietAfter = false; if (verdict == 0) releaseAudio() }
            userLine.append(it); cb.onUserText(userLine.toString().trim())
            if (jobs.any { j -> j.waiting }) cb.onIncomplete(userLine.toString().trim())
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            // As marcações ("<!--no speech-->") às vezes chegam picadas: limpa a linha inteira.
            botLine.append(it)
            val shown = clean(botLine.toString()).trim()
            if (quietAfter && verdict == 0 && LiveText.enough(shown)) judge(shown)
            if (shown.isNotEmpty() && !shown.startsWith("<") && verdict != 2 && !(quietAfter && verdict == 0)) cb.onAssistantText(shown)
        }
        if (sc.optBoolean("interrupted")) {
            askedTextAt = 0                                    // o que se ouviu até aqui é só o começo da fala
            // Você começou a falar: corta a fala do Jarvis na hora (pausa já; o descarte do buffer é feito na thread de som).
            interruptPlayback()
            botLine.setLength(0)
            waitingAudio.clear(); verdict = 0
        }
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType")
                if (!mime.startsWith("audio/")) continue
                val rate = RATE_RE.find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val pcm = try { Base64.decode(inline.optString("data"), Base64.DEFAULT) } catch (_: Exception) { continue }
                if (verdict == 2) continue
                if (!prefs.speak) { lastActivityAt = now(); continue }          // modo sem voz: a resposta só aparece escrita na tela
                if (quietAfter && verdict == 0) { waitingAudio.add(Chunk(playGen, rate, pcm)); continue }
                play(Chunk(playGen, rate, pcm))
            }
        }
        if (sc.optBoolean("turnComplete") || sc.optBoolean("interrupted")) {
            if (sc.optBoolean("turnComplete")) {
                val heard = userLine.toString().trim()
                if (heard.isNotEmpty()) JLog.i("GEMINI", "Você: ${Guard.logHeard(heard)}")
                val said = clean(botLine.toString()).trim()
                if (quietAfter && verdict == 0 && (said.isNotEmpty() || waitingAudio.isNotEmpty())) {
                    judge(said)
                    if (verdict == 1) cb.onAssistantText(said)
                }
                if (said.isNotEmpty()) JLog.i("GEMINI", (if (verdict == 2) "Jarvis (calei: ninguém perguntou): " else "Jarvis: ") + said)
                userLine.setLength(0); botLine.setLength(0)
                waitingAudio.clear(); verdict = 0
                if (heard.isNotEmpty()) {
                    if (askedTextAt > 0 && now() - askedTextAt < 60_000 && !calledInTurn) LiveText.asText(heard)?.let { runAlone(it) }
                    askedTextAt = 0
                }
                if (LiveText.asksText(said)) askedTextAt = now()
                calledInTurn = false
            }
            modelTalking = false
            playQueue.offer(Chunk(playGen, 0, EMPTY))       // marca de fim de turno: devolve o foco quando a fila esvaziar
            if (jobs.none { !it.waiting }) cb.onState("ouvindo")
            if (migrateWhenIdle) migrate()
        }
    }

    /** Quando o Jarvis perguntou que texto escrever (0 = não perguntou): a próxima fala é o texto. */
    private var askedTextAt = 0L
    private var calledInTurn = false

    /** O modelo perguntou, o usuário respondeu e o modelo não chamou a ferramenta: o app faz, sem chamada para responder. */
    private fun runAlone(pedido: String) {
        val c = conn ?: return
        JLog.i("GEMINI", "Ele perguntou o que escrever e não usou a resposta: escrevo eu")
        val job = Job("", "", pedido, Actions.normalize(pedido), c, now(), ++batchSeq)
        job.answered.set(true)
        cb.onState("agindo")
        enqueue(job, pedido)
    }

    /** Decide se a fala que ninguém pediu pode sair (ver [quietAfter]). */
    private fun judge(said: String) {
        verdict = if (LiveText.stray(said)) 2 else 1
        if (verdict == 1) releaseAudio() else waitingAudio.clear()
    }

    private fun releaseAudio() {
        for (ch in waitingAudio) play(Chunk(playGen, ch.rate, ch.pcm))
        waitingAudio.clear()
    }

    /**
     * O usuário falou de novo depois da última chamada? O texto de uma fala às vezes chega depois da chamada que ela mesma gerou:
     * aí quem desempata é o microfone. Sem medida do microfone, conta como fala nova.
     */
    private fun newSpeech(): Boolean = meter.lastAt == 0L || meter.lastAt > lastCallAt + 200 || now() - lastCallAt > 3_000

    private fun play(ch: Chunk) {
        lastActivityAt = now()
        if (!modelTalking) { modelTalking = true; duck(true); cb.onState("falando") }
        playQueue.offer(ch)
    }

    /** Tira marcações internas que o modelo às vezes transcreve ("<no speech>", "{pause}", espaços invisíveis). */
    private fun clean(t: String): String = t.replace(CLEAN_RE, "")

    // =====================================================================================================  ferramentas

    /** Uma chamada de ferramenta em fila ou em execução. Responde exatamente uma vez ([answered]). */
    private class Job(val id: String, val name: String, val ask: String, val key: String, val conn: Conn, val createdAt: Long, val batch: Int) {
        /** Frase que parou no meio: espera o resto antes de agir (ver [waitRest]). */
        @Volatile var waiting = false
        @Volatile var future: java.util.concurrent.Future<*>? = null
        @Volatile var superseded = false
        @Volatile var running = false
        val answered = AtomicBoolean(false)
    }
    private val jobs = java.util.concurrent.CopyOnWriteArrayList<Job>()
    private var batchSeq = 0
    // Proteção contra pedido duplicado (o modelo às vezes chama a mesma ferramenta 2x seguidas).
    @Volatile private var lastReq = ""

    @Volatile private var lastReqAt = 0L
    /** Quando chegou a última chamada que virou trabalho. */
    @Volatile private var lastCallAt = 0L
    /** Começo de frase que já foi feito enquanto o usuário terminava de falar ("abre o app do Jarvis" e vamos…). */
    private var headDone = ""
    private var headAt = 0L
    @Volatile private var lastIgnoredKey = ""

    /** Cancela chamadas (em fila ou rodando) sem responder ao Gemini por elas (ele já as descartou, ou a sessão acabou). */
    private fun cancelCalls(match: (Job) -> Boolean) {
        for (j in jobs) if (match(j)) {
            j.superseded = true
            j.answered.set(true)
            if (j.running) cb.cancelTask()
            j.future?.cancel(true)
            jobs.remove(j)
        }
    }

    private fun handleToolCall(c: Conn, tc: JSONObject) {
        val calls = tc.optJSONArray("functionCalls") ?: return
        val batch = ++batchSeq
        lastActivityAt = now()
        for (i in 0 until calls.length()) {
            val call = calls.getJSONObject(i)
            val id = call.optString("id"); val name = call.optString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            var pedido = args.optString("pedido").trim()
            val gap = now() - meter.lastAt                       // quanto o Gemini levou para fechar a frase e chamar
            calledInTurn = true
            JLog.i("GEMINI", "Ferramenta: $name" + (if (pedido.isEmpty()) "" else " \"${Guard.logHeard(pedido).take(200)}\"") +
                    (if (meter.lastAt > 0 && gap in 0..9_999) " ($gap ms depois da voz)" else ""))
            when (name) {
                "encerrar_conversa" -> {
                    respond(c, id, name, "ok", speak = false)
                    Thread { Thread.sleep(400); stop("Até mais.") }.start()
                    continue
                }
                "usar_celular" -> {}
                else -> { respond(c, id, name, "Função desconhecida: $name. Use usar_celular.", speak = false); continue }
            }
            if (pedido.isEmpty()) { respond(c, id, name, "Pedido vazio.", speak = false); continue }
            if (headDone.isNotEmpty() && now() - headAt < 10_000) pedido = LiveText.without(headDone, pedido)
            var key = Actions.normalize(pedido)
            val stop = LocalRouter.isStop(pedido)
            if (stop) {
                // "para": interrompe tudo na hora (não espera a fila) e deixa o comando de parar rodar em seguida.
                for (old in jobs) { answer(old, "INTERROMPIDO: o usuário mandou parar.", speak = false) }
                cancelCalls { true }
            }
            // O resto de uma frase que parou no meio ("colocar o log para" + "compartilhar"): emenda e faz um pedido só.
            if (!stop) jobs.firstOrNull { it.waiting && it.key != key }?.let { held ->
                pedido = LiveText.join(held.ask, pedido)
                key = Actions.normalize(pedido)
                JLog.i("GEMINI", "Frase emendada com a anterior: \"${Guard.logHeard(pedido).take(200)}\"")
                held.superseded = true
                answer(held, "continua no pedido seguinte", speak = false)
                held.future?.cancel(true)
                jobs.remove(held)
            }
            // Repetido = mesmo pedido em andamento/acabado e o usuário não falou nada novo desde então.
            // O microfone ouviu voz depois da última chamada: foi o usuário que pediu de novo, não o modelo que repetiu
            // (que repete logo; falar de novo e o servidor fechar a frase leva mais de 1 s).
            val spokeAgain = meter.lastAt > lastCallAt + 200 && now() - lastReqAt > 1_000
            val same = jobs.firstOrNull { it.key == key }
                ?: jobs.firstOrNull { !spokeAgain && !it.waiting && it.batch != batch && lastUserSpeechAt <= it.createdAt && LiveText.sameAsk(key, it.key) }
            val lastStart = maxOf(lastReqAt, same?.createdAt ?: 0L)
            // Mesmo pedido com outras palavras ("Abra meu e-mail" → "Abrir e-mail") logo em seguida: é o modelo repetindo.
            val paraphrase = key != lastReq && now() - lastReqAt < 4_000 && !spokeAgain && LiveText.sameAsk(key, lastReq)
            val again = (same != null || (key == lastReq && now() - lastReqAt < 60_000)) && lastUserSpeechAt <= lastStart &&
                    !(spokeAgain && same == null && LiveText.harmless(CommandParser.parse(pedido)))     // "volta" … "volta"
            if (paraphrase || again) {
                if (key != lastIgnoredKey) JLog.i("GEMINI", "Pedido repetido ignorado: \"${Guard.logHeard(pedido).take(80)}\" (repetições seguintes não aparecem no log)")
                lastIgnoredKey = key
                // Sem bronca: "espere o usuário pedir outra coisa" ficava na conversa e ele deixava de atender a fala seguinte.
                respond(c, id, name, if (noScheduling) "JÁ FEITO. Não chame de novo." else if (same != null) "em andamento" else "feito", speak = false)
                continue
            }
            // Pedido novo depois de o usuário falar de novo: o que estava na fila/rodando (de mensagens anteriores) ficou velho.
            // Chamadas da MESMA mensagem (o modelo pediu várias de uma vez) e encadeamentos sem fala nova não são cancelados.
            for (old in jobs) if (old.batch != batch && lastUserSpeechAt > old.createdAt) {
                JLog.i("GEMINI", "Interrompendo pedido anterior por um novo: \"${Guard.logHeard(old.ask).take(60)}\"")
                answer(old, "INTERROMPIDO: o usuário fez um novo pedido.", speak = false)
                old.superseded = true
                if (old.running) cb.cancelTask()
                old.future?.cancel(true)
                jobs.remove(old)
            }
            // Parou no meio: faz já o que está inteiro ("abre o app do Jarvis e vamos") ou espera o resto da frase.
            val cut = LiveText.cut(pedido)
            val run = cut?.now ?: pedido
            headDone = cut?.now.orEmpty(); headAt = now()
            val job = Job(id, name, pedido, key, c, now(), batch)
            job.waiting = cut != null && cut.now == null
            if (job.waiting) {
                JLog.i("GEMINI", "A frase parou no meio: espero o resto")
                cb.onState("ouvindo"); cb.onIncomplete(pedido)
            } else cb.onState("agindo")
            enqueue(job, run)
        }
    }

    /** Põe o pedido na fila (um de cada vez) e responde ao Gemini quando acabar. */
    private fun enqueue(job: Job, run: String) {
        jobs.add(job)
        lastCallAt = job.createdAt
        lastIgnoredKey = ""
        job.future = taskExec.submit {
            if (job.superseded || job.waiting && !waitRest(job)) return@submit
            job.running = true
            val r = try { cb.runTask(run) } catch (e: InterruptedException) { null } catch (e: Exception) { ("Erro: ${e.message}") to true }
            job.running = false
            jobs.remove(job)
            if (job.superseded || r == null) return@submit
            lastReq = job.key; lastReqAt = now(); lastActivityAt = lastReqAt
            if (job.id.isNotEmpty()) answer(job, r.first.ifBlank { "feito" }, r.second) else if (r.second) cb.onAssistantText(r.first)
            if (jobs.isEmpty()) cb.onState(if (modelTalking) "falando" else "ouvindo")
        }
    }

    /**
     * Espera o resto de uma frase que parou no meio. Enquanto houver voz (no microfone ou no texto que chega), continua esperando;
     * depois de um silêncio, faz com o que tem. false = o resto chegou e outro pedido já levou esta frase.
     */
    private fun waitRest(job: Job): Boolean {
        // O microfone ouviu esta frase? Então dá para confiar nele para saber se a pessoa voltou a falar; senão, espera mais.
        val quiet = if (meter.lastAt > 0 && job.createdAt - meter.lastAt < 3_000) REST_QUIET_MS else REST_BLIND_MS
        try {
            while (active && !job.superseded) {
                val t = now()
                if (t - maxOf(job.createdAt, meter.lastAt, lastUserSpeechAt) >= quiet || t - job.createdAt >= REST_MAX_MS) break
                Thread.sleep(40)
            }
        } catch (_: InterruptedException) { return false }
        if (job.superseded || !active) return false
        job.waiting = false
        JLog.i("GEMINI", "O resto da frase não veio em ${now() - job.createdAt} ms: faço com o que tenho")
        cb.onState("agindo")
        return true
    }

    private fun answer(job: Job, result: String, speak: Boolean) {
        if (!job.answered.compareAndSet(false, true)) return
        // Só na conexão que fez a chamada: um id desconhecido numa sessão nova pode derrubá-la.
        if (job.conn !== conn) { JLog.i("GEMINI", "Resposta descartada: a conexão da chamada já foi trocada"); return }
        respond(job.conn, job.id, job.name, result, speak)
    }

    /** AÇÃO (speak=false) → SILENT: o modelo não fala. PERGUNTA/RESPOSTA → WHEN_IDLE: fala quando terminar o que faz. */
    private fun respond(c: Conn, id: String, name: String, result: String, speak: Boolean) {
        quietAfter = !speak
        if (!noScheduling) scheduledAt = now()
        if (!c.send(toolResponse(id, name, result, speak, !noScheduling).toString()))
            JLog.e("GEMINI", "Não consegui mandar o resultado da ferramenta (conexão caiu)")
    }

    // =====================================================================================================  áudio

    private class Chunk(val gen: Int, val rate: Int, val pcm: ByteArray)
    private val playQueue = LinkedBlockingQueue<Chunk>()
    @Volatile private var playGen = 0
    @Volatile private var flushPending = false
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    private var effects = ArrayList<AudioEffect>()
    private var prevMode = AudioManager.MODE_NORMAL
    private var audioOn = false
    private val micBuf = ArrayDeque<ByteArray>()
    private var micBufBytes = 0
    private val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener { }
        .build()
    @Volatile private var ducking = false
    @Volatile private var duckEndAt = 0L
    private val meter = VoiceMeter()

    private fun interruptPlayback() {
        playGen++
        playQueue.clear()
        flushPending = true
        try { track?.pause() } catch (_: Exception) {}      // silêncio imediato; a thread de som descarta o buffer
        modelTalking = false
    }

    /** Abaixa a música do usuário enquanto o modelo fala (e devolve depois). */
    private fun duck(on: Boolean) {
        if (on == ducking) return
        if (!on) duckEndAt = now()
        ducking = on
        try { if (on) am.requestAudioFocus(focusReq) else am.abandonAudioFocusRequest(focusReq) } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        synchronized(lock) { if (audioOn || !active) return; audioOn = true }
        prevMode = am.mode
        // Modo "comunicação": é o que liga o cancelamento de eco do aparelho de verdade (precisa de MODIFY_AUDIO_SETTINGS
        // no manifesto; sem ela o Android ignora em silêncio). Efeitos: teclas de volume passam a controlar o volume de
        // chamada; com fone/carro Bluetooth o áudio vai pelo perfil de chamada (a música A2DP pausa até a voz desligar).
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (_: Exception) {}
        routeOutput()
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
        } catch (e: Exception) { JLog.e("GEMINI", "AudioRecord falhou", e); Thread { stop("Microfone indisponível.") }.start(); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            JLog.e("GEMINI", "AudioRecord não inicializou"); rec.release(); Thread { stop("Microfone indisponível.") }.start(); return
        }
        if (AcousticEchoCanceler.isAvailable()) try { AcousticEchoCanceler.create(rec.audioSessionId)?.let { it.enabled = true; effects.add(it) } } catch (_: Exception) {}
        if (NoiseSuppressor.isAvailable()) try { NoiseSuppressor.create(rec.audioSessionId)?.let { it.enabled = true; effects.add(it) } } catch (_: Exception) {}
        recorder = rec
        try { rec.startRecording() } catch (e: Exception) { JLog.e("GEMINI", "startRecording falhou", e) }
        Thread({ micLoop(rec, rate) }, "gemini-mic").start()
        Thread({ playLoop() }, "gemini-play").start()
    }

    private fun micLoop(rec: AudioRecord, rate: Int) {
        val buf = ByteArray(rate / 25 * 2) // 40 ms
        var lastIdleCheck = now()
        while (active && recorder === rec) {
            val n = try { rec.read(buf, 0, buf.size) } catch (_: Exception) { -1 }
            if (n < 0) { JLog.e("GEMINI", "Leitura do microfone falhou ($n)"); Thread { stop("O microfone parou.") }.start(); break }
            if (n == 0) continue
            // com o Jarvis falando, o que o microfone ouve pode ser a voz dele
            if (!holdMic && !ducking && now() - duckEndAt > 500) meter.feed(buf, n, now())
            val c = conn
            if (c != null && c.ready) {
                // Microfone em espera enquanto a voz do aparelho fala algo privado (não vai para o Google).
                if (!holdMic) {
                    val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                    c.send("{\"realtimeInput\":{\"audio\":{\"data\":\"$b64\",\"mimeType\":\"audio/pcm;rate=16000\"}}}")
                }
            } else if (!holdMic) synchronized(micBuf) {
                // Reconectando: guarda os últimos 2 s para o modelo ouvir o que foi dito no buraco.
                micBuf.addLast(buf.copyOf(n)); micBufBytes += n
                while (micBufBytes > MIC_BUFFER_BYTES) micBufBytes -= micBuf.removeFirst().size
            }
            val t = now()
            if (t - lastIdleCheck > 5_000) {
                lastIdleCheck = t
                if (t - lastActivityAt > idleLimitMs && jobs.isEmpty() && !modelTalking) {
                    Thread { stop("Desliguei a voz por inatividade.") }.start(); break
                }
                // Conexão perto dos ~10 min de vida: renova antes do goAway, num momento quieto.
                val cur = conn
                if (cur != null && cur.ready && t - cur.openedAt > PROACTIVE_RENEW_MS && !modelTalking && jobs.isEmpty() &&
                    t - lastMigrateAt > 60_000) migrate()
            }
        }
    }

    private fun flushMicBuffer(c: Conn) {
        val chunks: List<ByteArray>
        synchronized(micBuf) { chunks = micBuf.toList(); micBuf.clear(); micBufBytes = 0 }
        for (b in chunks) {
            val b64 = Base64.encodeToString(b, Base64.NO_WRAP)
            if (!c.send("{\"realtimeInput\":{\"audio\":{\"data\":\"$b64\",\"mimeType\":\"audio/pcm;rate=16000\"}}}")) break
        }
    }

    private fun playLoop() {
        val slice = 960                                   // 20 ms a 24 kHz: a interrupção nunca espera mais que isso
        while (active) {
            val ch = try { playQueue.poll(500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break } ?: continue
            if (flushPending) {
                flushPending = false
                try { track?.pause(); track?.flush(); track?.play() } catch (_: Exception) {}
            }
            if (ch.gen != playGen) continue
            if (ch.pcm.isEmpty()) { if (playQueue.isEmpty()) duck(false); continue }   // fim de turno
            val t = ensureTrack(ch.rate) ?: continue
            var off = 0
            while (off < ch.pcm.size && ch.gen == playGen && active) {
                val len = minOf(slice, ch.pcm.size - off)
                val w = try { t.write(ch.pcm, off, len) } catch (_: Exception) { -1 }
                if (w <= 0) break
                off += w
            }
        }
        duck(false)
    }

    private fun ensureTrack(rate: Int): AudioTrack? {
        track?.let { if (it.sampleRate == rate) return it }
        try { track?.release() } catch (_: Exception) {}
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(min, rate / 2))  // ~250 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build().also { it.play() }
        } catch (e: Exception) { JLog.e("GEMINI", "AudioTrack falhou", e); null }
        return track
    }

    /** Em modo "chamada" o Android manda o som para o fone de ouvido do celular: escolhe fone/headset/carro ou o alto-falante. */
    private fun routeOutput() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = am.availableCommunicationDevices
                val external = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                }
                val target = external ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                if (target != null) am.setCommunicationDevice(target)
            } else {
                @Suppress("DEPRECATION") am.isSpeakerphoneOn = true
            }
        } catch (e: Exception) { JLog.e("GEMINI", "Não consegui escolher a saída de som: ${e.message}") }
    }

    private fun stopAudio() {
        synchronized(lock) { if (!audioOn) return; audioOn = false }
        val r = recorder; recorder = null
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
        for (e in effects) try { e.release() } catch (_: Exception) {}
        effects = ArrayList()
        playGen++
        playQueue.clear()
        val t = track; track = null
        try { t?.pause(); t?.flush(); t?.stop() } catch (_: Exception) {}
        try { t?.release() } catch (_: Exception) {}
        duck(false)
        synchronized(micBuf) { micBuf.clear(); micBufBytes = 0 }
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else @Suppress("DEPRECATION") { am.isSpeakerphoneOn = false }
        } catch (_: Exception) {}
        // Volta ao modo anterior, a não ser que ele fosse o próprio modo de comunicação (sobra de uma sessão que caiu).
        try { am.mode = if (prevMode == AudioManager.MODE_IN_COMMUNICATION) AudioManager.MODE_NORMAL else prevMode } catch (_: Exception) {}
    }

    @Volatile private var scheduledAt = 0L

    companion object {
        /** Endereço do serviço (só o teste no emulador troca, por um Gemini de mentira). */
        @Volatile var base = "wss://generativelanguage.googleapis.com"
        /** O modelo em uso recusou o campo "scheduling" (vale até o app reiniciar). */
        @Volatile private var noScheduling = false
        /**
         * Silêncio que encerra a espera pelo resto de uma frase. O servidor leva ~1,2 s para fechar a frase e chamar; no log de
         * 22/12 os pedaços vieram com 3,1 e 3,7 s de um para o outro. Só atrasa frase que acaba no ar (nenhuma das 200 do log).
         */
        private const val REST_QUIET_MS = 2_600L
        private const val REST_BLIND_MS = 4_000L
        private const val REST_MAX_MS = 8_000L

        /**
         * O resultado de uma ferramenta. `scheduling` é um campo de FunctionResponse e vai AO LADO de `response`: dentro dele o
         * servidor o ignora e vale o padrão (WHEN_IDLE), que chama o modelo a falar de novo depois de cada ação.
         */
        fun toolResponse(id: String, name: String, result: String, speak: Boolean, scheduling: Boolean = true): JSONObject {
            // "retryable": o guia do 3.8 Live pede para dizer isso; sem ele o modelo às vezes repete a chamada
            val r = JSONObject().put("id", id).put("name", name)
                .put("response", JSONObject().put("status", "ok").put("result", result).put("falar", speak).put("retryable", false))
            if (scheduling) r.put("scheduling", if (speak) "WHEN_IDLE" else "SILENT")
            return JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(r)))
        }

        private const val HANDLE_TTL_MS = 2 * 60 * 60_000L          // handle vale 2 h (doc de sessão)
        private const val PROACTIVE_RENEW_MS = 9 * 60_000L          // conexão dura ~10 min
        private const val MIC_BUFFER_BYTES = 16000 * 2 * 2          // 2 s
        private val EMPTY = ByteArray(0)
        private val RATE_RE = Regex("rate=(\\d+)")
        private val CLEAN_RE = Regex("<[^>]*>|\\{[^}]*\\}|[\\u200B-\\u200D\\uFEFF]")
        private val SETUP_FIELDS = listOf("languageCode", "language_code", "customVocabulary", "custom_vocabulary",
            "transcription", "speech_config", "speechConfig", "realtimeInputConfig", "realtime_input_config",
            "automaticActivityDetection", "automatic_activity_detection", "contextWindowCompression",
            "context_window_compression", "sessionResumption", "session_resumption", "Unknown name", "Cannot find field")

        /**
         * Mensagem de setup. [minimal] = sem campos opcionais (VAD, vocabulário, idioma da transcrição, compressão), para
         * modelos/contas que recusarem algum deles. A retomada de sessão vai sempre que houver handle.
         */
        fun setupMessage(prefs: Prefs, resumeHandle: String? = null, vocabulary: List<String> = emptyList(), minimal: Boolean = false): JSONObject {
            val fn = JSONArray()
                .put(JSONObject()
                    .put("name", "usar_celular")
                    .put("description", "Executa no celular/tablet tudo que envolve o aparelho: abrir apps, tocar, rolar, digitar, pesquisar, " +
                            "mandar mensagens, ler o que está na tela, responder perguntas sobre a tela, e parar o que está sendo feito. " +
                            "Passe o pedido do usuário com as palavras dele.")
                    .put("parameters", JSONObject().put("type", "OBJECT")
                        .put("properties", JSONObject().put("pedido", JSONObject().put("type", "STRING")
                            .put("description", "o pedido completo, em português")))
                        .put("required", JSONArray().put("pedido"))))
                .put(JSONObject()
                    .put("name", "encerrar_conversa")
                    .put("description", "Desliga a escuta quando o usuário se despede ou pede para parar de ouvir.")
                    .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject())))
            val sys = """
Você é o Jarvis, assistente de voz do Wesley, falando SEMPRE em português do Brasil, com frases curtas e naturais.
Você controla o celular/tablet dele através da ferramenta usar_celular.
Regras:
- Qualquer pedido que envolva o aparelho, apps, a tela, mensagens, e-mails, pesquisas ou o que está aberto: chame usar_celular imediatamente com o pedido, SEM falar antes.
- Chame mesmo que falte informação (quem, qual, que texto): a ferramenta vê a tela e pergunta o que faltar. Não faça você mesmo perguntas sobre o aparelho.
- Depois de uma pergunta, sua ou da ferramenta, a próxima fala dele é a RESPOSTA: chame usar_celular com o pedido completo. Ex.: "O que você quer que eu escreva?" / "Chego às oito" → "digita: Chego às oito".
- Para escrever no campo que está na tela ("digita aí que…"), monte o texto final e passe "digita: " mais o texto pronto, sem as palavras da ordem. Ex.: "digita aí agora que isso é um teste" → "digita: Isso é um teste". Se ele também mandar enviar, termine com "e envia".
- Para completar ou continuar o que acabou de ser escrito, passe "acrescenta: " mais só o que falta. Ex.: "completa dizendo que foi digitado pelo Jarvis" → "acrescenta: digitado pelo Jarvis". Uma frase solta dele logo depois de digitar também é continuação do texto.
- Mensagem ou e-mail para alguém ("manda para o João que…", "escreve um e-mail para o chefe…") não é digitar: passe o pedido inteiro, com as palavras dele.
- Quando ele mandar parar ou cancelar o que está sendo feito ("para", "chega", "cancela"), chame usar_celular com "para".
- Resultado com falar=false foi uma ação: fique em silêncio, sem comentar e sem pensar em voz alta. Resultado com falar=true: diga o "result" com naturalidade; se for uma pergunta (ex.: confirmar envio), faça a pergunta.
- Hora, data, bateria, espaço livre, contas, alarmes, timers, volume, brilho e ligar/desligar Wi-Fi, Bluetooth etc.: chame usar_celular (o aparelho resolve na hora).
- "autoteste", "diagnóstico", "compartilha o log", "sem voz", "fica quieto", "com voz", "pode falar": chame usar_celular com a frase dele.
- Perguntas de conhecimento geral você mesmo responde, em no máximo 2 frases.
- Se ele se despedir ou pedir para parar de ouvir, chame encerrar_conversa.
- Chame usar_celular UMA ÚNICA vez por pedido falado. Nunca repita a mesma chamada sem um pedido novo do usuário.
- Ignore conversas dele com outras pessoas que claramente não são para você.
- O usuário fala português do Brasil; interprete tudo como português.
""".trim() + (if (!prefs.speak) "\n- MODO SEM VOZ: o usuário lê na tela. Responda com o mínimo de palavras e nunca comente ações; foque em agir." else "")
            val setup = JSONObject()
                .put("model", "models/" + prefs.geminiModel.removePrefix("models/"))
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", fn)))
                .put("sessionResumption", if (resumeHandle != null) JSONObject().put("handle", resumeHandle) else JSONObject())
                .put("outputAudioTranscription", JSONObject())
            if (minimal) {
                setup.put("inputAudioTranscription", JSONObject())
            } else {
                val vocab = LinkedHashSet<String>().apply { add("Jarvis"); vocabulary.forEach { v -> v.trim().takeIf { it.length in 2..40 }?.let { add(it) } } }
                setup.put("inputAudioTranscription", JSONObject()
                    // Dica de idioma para a transcrição (sem ela, trechos saem em espanhol/italiano).
                    .put("languageCodes", JSONArray().put("pt-BR"))
                    .put("customVocabulary", JSONArray(vocab.take(100))))
                setup.put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", JSONObject()
                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")   // ruído/eco não interrompem a fala do Jarvis
                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")      // fecha a frase mais cedo
                    .put("prefixPaddingMs", 200)
                    .put("silenceDurationMs", 600)))                             // padrão do servidor ≈800 ms
                setup.put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
            }
            return JSONObject().put("setup", setup)
        }

        /** Teste rápido: conecta, manda o setup e espera "setupComplete". Bloqueia (até ~12 s). */
        fun test(prefs: Prefs): String {
            val latch = java.util.concurrent.CountDownLatch(1)
            var result = "Sem resposta do Gemini (tempo esgotado)."
            var socket: MiniWebSocket? = null
            val l = object : MiniWebSocket.Listener {
                override fun onOpen() { socket?.sendText(setupMessage(prefs).toString()) }
                override fun onText(text: String) {
                    if (text.contains("setupComplete")) { result = "✅ Gemini Live funcionando (${prefs.geminiModel})"; latch.countDown() }
                }
                override fun onClosed(code: Int, reason: String) {
                    result = if (SETUP_FIELDS.any { reason.contains(it, true) })
                        "⚠️ Gemini funciona, mas recusou um ajuste opcional (o app conecta sem ele): ${reason.take(120)}"
                    else "❌ Gemini recusou ($code): ${reason.take(200)}"
                    latch.countDown()
                }
                override fun onFailure(e: Exception) { result = "❌ Falha: ${e.message?.take(200)}"; latch.countDown() }
            }
            val url = "$base/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
                    URLEncoder.encode(prefs.geminiKey, "UTF-8")
            socket = MiniWebSocket(url, l).also { it.connect() }
            latch.await(12, TimeUnit.SECONDS)
            socket.close()
            JLog.i("GEMINI", "Teste: $result")
            return result
        }
    }
}
