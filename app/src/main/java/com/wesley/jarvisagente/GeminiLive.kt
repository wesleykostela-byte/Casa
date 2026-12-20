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
 *  - `gemini-3.8-live`: função assíncrona (NON_BLOCKING) é o padrão; o resultado volta com `scheduling` dentro de `response`:
 *    AÇÃO → SILENT (o modelo não fala nada), PERGUNTA/RESPOSTA → WHEN_IDLE (fala quando terminar o que está fazendo);
 *  - modelos de áudio nativo não aceitam `speechConfig.languageCode` (o idioma vai nas instruções); a transcrição de entrada
 *    leva `languageCodes: [pt-BR]` e `customVocabulary` ("Jarvis", apps, contatos);
 *  - VAD automático com fim de fala mais curto (600 ms) e início menos sensível (ruído/eco não interrompem a fala);
 *  - no `interrupted` a fala é cortada na hora (pausa + descarta o buffer do AudioTrack + fila).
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

    private fun url() = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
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
        // Setup recusado por campo opcional: tenta uma vez com o setup mínimo.
        if (!c.ready && !minimalSetup && code >= 0 && looksLikeSetupField(reason)) {
            JLog.i("GEMINI", "Setup recusado (${reason.take(120)}); conectando com o setup mínimo")
            minimalSetup = true
            reconnect(0); return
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

    private fun handleContent(sc: JSONObject) {
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            lastUserSpeechAt = now(); lastActivityAt = lastUserSpeechAt
            userLine.append(it); cb.onUserText(userLine.toString().trim())
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            // As marcações ("<!--no speech-->") às vezes chegam picadas: limpa a linha inteira.
            botLine.append(it)
            val shown = clean(botLine.toString()).trim()
            if (shown.isNotEmpty() && !shown.startsWith("<")) cb.onAssistantText(shown)
        }
        if (sc.optBoolean("interrupted")) {
            // Você começou a falar: corta a fala do Jarvis na hora (pausa já; o descarte do buffer é feito na thread de som).
            interruptPlayback()
            botLine.setLength(0)
        }
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType")
                if (!mime.startsWith("audio/")) continue
                val rate = RATE_RE.find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                val pcm = try { Base64.decode(inline.optString("data"), Base64.DEFAULT) } catch (_: Exception) { continue }
                lastActivityAt = now()
                if (!prefs.speak) continue          // modo sem voz: a resposta só aparece escrita na tela
                if (!modelTalking) { modelTalking = true; duck(true); cb.onState("falando") }
                playQueue.offer(Chunk(playGen, rate, pcm))
            }
        }
        if (sc.optBoolean("turnComplete") || sc.optBoolean("interrupted")) {
            if (sc.optBoolean("turnComplete")) {
                if (userLine.isNotBlank()) JLog.i("GEMINI", "Você: ${Guard.logHeard(userLine.toString().trim())}")
                clean(botLine.toString()).trim().takeIf { it.isNotEmpty() }?.let { JLog.i("GEMINI", "Jarvis: $it") }
                userLine.setLength(0); botLine.setLength(0)
            }
            modelTalking = false
            playQueue.offer(Chunk(playGen, 0, EMPTY))       // marca de fim de turno: devolve o foco quando a fila esvaziar
            if (jobs.isEmpty()) cb.onState("ouvindo")
            if (migrateWhenIdle) migrate()
        }
    }

    /** Tira marcações internas que o modelo às vezes transcreve ("<no speech>", "{pause}", espaços invisíveis). */
    private fun clean(t: String): String = t.replace(CLEAN_RE, "")

    // =====================================================================================================  ferramentas

    /** Uma chamada de ferramenta em fila ou em execução. Responde exatamente uma vez ([answered]). */
    private class Job(val id: String, val name: String, val key: String, val conn: Conn, val createdAt: Long, val batch: Int) {
        @Volatile var future: java.util.concurrent.Future<*>? = null
        @Volatile var superseded = false
        @Volatile var running = false
        val answered = AtomicBoolean(false)
    }
    private val jobs = java.util.concurrent.CopyOnWriteArrayList<Job>()
    private var batchSeq = 0
    // Proteção contra pedido duplicado (o modelo às vezes chama a mesma ferramenta 2x seguidas).
    @Volatile private var lastReq = ""

    private val STOP = setOf("abra", "abre", "abrir", "abri", "meu", "minha", "o", "a", "os", "as", "de", "do", "da", "para", "pra",
        "ai", "agora", "por", "favor", "me", "um", "uma", "e", "no", "na", "em", "aplicativo", "app", "jarvis", "pode", "voce")

    /** Pedidos parecidos: as palavras de conteúdo se sobrepõem em pelo menos metade. */
    private fun similar(a: String, b: String): Boolean {
        val x = a.split(' ').filter { it.isNotBlank() && it !in STOP }.toSet()
        val y = b.split(' ').filter { it.isNotBlank() && it !in STOP }.toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        return x.intersect(y).size * 2 >= x.union(y).size
    }
    @Volatile private var lastReqAt = 0L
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
            JLog.i("GEMINI", "Ferramenta: $name ${args.toString().take(200)}")
            when (name) {
                "encerrar_conversa" -> {
                    respond(c, id, name, "ok", speak = false)
                    Thread { Thread.sleep(400); stop("Até mais.") }.start()
                    continue
                }
                "usar_celular" -> {}
                else -> { respond(c, id, name, "Função desconhecida: $name. Use usar_celular.", speak = false); continue }
            }
            val pedido = args.optString("pedido").trim()
            if (pedido.isEmpty()) { respond(c, id, name, "Pedido vazio.", speak = false); continue }
            val key = Actions.normalize(pedido)
            if (LocalRouter.isStop(pedido)) {
                // "para": interrompe tudo na hora (não espera a fila) e deixa o comando de parar rodar em seguida.
                for (old in jobs) { answer(old, "INTERROMPIDO: o usuário mandou parar.", speak = false) }
                cancelCalls { true }
            }
            // Repetido = mesmo pedido em andamento/acabado e o usuário não falou nada novo desde então.
            val same = jobs.firstOrNull { it.key == key }
            val lastStart = maxOf(lastReqAt, same?.createdAt ?: 0L)
            // Mesmo pedido com outras palavras ("Abra meu e-mail" → "Abrir e-mail") logo em seguida: é o modelo repetindo.
            val paraphrase = key != lastReq && now() - lastReqAt < 4_000 && similar(key, lastReq)
            if (paraphrase || (same != null || (key == lastReq && now() - lastReqAt < 60_000)) && lastUserSpeechAt <= lastStart) {
                if (key != lastIgnoredKey) JLog.i("GEMINI", "Pedido repetido ignorado: \"${pedido.take(80)}\" (repetições seguintes não aparecem no log)")
                lastIgnoredKey = key
                respond(c, id, name, if (same != null) "JÁ ESTÁ SENDO FEITO. Não chame de novo." else
                    "JÁ FEITO. Não chame a ferramenta de novo; espere o usuário pedir outra coisa.", speak = false)
                continue
            }
            // Pedido novo depois de o usuário falar de novo: o que estava na fila/rodando (de mensagens anteriores) ficou velho.
            // Chamadas da MESMA mensagem (o modelo pediu várias de uma vez) e encadeamentos sem fala nova não são cancelados.
            for (old in jobs) if (old.batch != batch && lastUserSpeechAt > old.createdAt) {
                JLog.i("GEMINI", "Interrompendo pedido anterior por um novo: \"${old.key.take(60)}\"")
                answer(old, "INTERROMPIDO: o usuário fez um novo pedido.", speak = false)
                old.superseded = true
                if (old.running) cb.cancelTask()
                old.future?.cancel(true)
                jobs.remove(old)
            }
            cb.onState("agindo")
            val job = Job(id, name, key, c, now(), batch)
            jobs.add(job)
            lastIgnoredKey = ""
            job.future = taskExec.submit {
                if (job.superseded) return@submit
                job.running = true
                val r = try { cb.runTask(pedido) } catch (e: InterruptedException) { null } catch (e: Exception) { ("Erro: ${e.message}") to true }
                job.running = false
                jobs.remove(job)
                if (job.superseded || r == null) return@submit
                lastReq = key; lastReqAt = now(); lastActivityAt = lastReqAt
                answer(job, r.first.ifBlank { "feito" }, r.second)
                if (jobs.isEmpty()) cb.onState(if (modelTalking) "falando" else "ouvindo")
            }
        }
    }

    private fun answer(job: Job, result: String, speak: Boolean) {
        if (!job.answered.compareAndSet(false, true)) return
        // Só na conexão que fez a chamada: um id desconhecido numa sessão nova pode derrubá-la.
        if (job.conn !== conn) { JLog.i("GEMINI", "Resposta descartada: a conexão da chamada já foi trocada"); return }
        respond(job.conn, job.id, job.name, result, speak)
    }

    /** AÇÃO (speak=false) → SILENT: o modelo não fala. PERGUNTA/RESPOSTA → WHEN_IDLE: fala quando terminar o que faz. */
    private fun respond(c: Conn, id: String, name: String, result: String, speak: Boolean) {
        val response = JSONObject().put("result", result).put("falar", speak)
            .put("scheduling", if (speak) "WHEN_IDLE" else "SILENT")
        val msg = JSONObject().put("toolResponse", JSONObject().put("functionResponses",
            JSONArray().put(JSONObject().put("id", id).put("name", name).put("response", response))))
        if (!c.send(msg.toString())) JLog.e("GEMINI", "Não consegui mandar o resultado da ferramenta (conexão caiu)")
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

    companion object {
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
- Quando ele mandar parar ou cancelar o que está sendo feito ("para", "chega", "cancela"), chame usar_celular com "para".
- Resultado com falar=false foi uma ação: não diga nada. Resultado com falar=true: diga o "result" com naturalidade. Se for uma pergunta (ex.: confirmar envio), faça a pergunta e, quando ele responder, chame usar_celular de novo com a resposta dele.
- Hora, data, bateria, espaço livre, contas, alarmes, timers, volume, brilho e ligar/desligar Wi-Fi, Bluetooth etc.: chame usar_celular (o aparelho resolve na hora).
- "autoteste", "diagnóstico", "sem voz", "fica quieto", "com voz", "pode falar": chame usar_celular com a frase dele.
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
            val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
                    URLEncoder.encode(prefs.geminiKey, "UTF-8")
            socket = MiniWebSocket(url, l).also { it.connect() }
            latch.await(12, TimeUnit.SECONDS)
            socket.close()
            JLog.i("GEMINI", "Teste: $result")
            return result
        }
    }
}
