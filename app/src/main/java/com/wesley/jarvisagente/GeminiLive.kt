package com.wesley.jarvisagente

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue

/**
 * 5. Voz em tempo real (Gemini Live): conversa contínua e natural, você pode interromper.
 * O Gemini só cuida da VOZ; tudo que mexe no aparelho é delegado ao agente Claude
 * pela ferramenta "usar_celular" (como no Matcha: agente de voz + agente de ação).
 */
class GeminiLive(
    private val ctx: Context,
    private val prefs: Prefs,
    private val cb: Callbacks
) : MiniWebSocket.Listener {

    interface Callbacks {
        /** Executa o pedido no celular (bloqueia) e devolve (resultado, falar?). */
        fun runTask(request: String): Pair<String, Boolean>
        /** Interrompe a tarefa em andamento (o usuário pediu outra coisa). */
        fun cancelTask()
        fun onUserText(text: String)
        fun onAssistantText(text: String)
        fun onState(state: String)       // conectando | ouvindo | falando | agindo | desligado
        fun onEnd(reason: String)
    }

    private var ws: MiniWebSocket? = null
    @Volatile private var active = false
    @Volatile private var ready = false
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private val taskExec = Executors.newSingleThreadExecutor()
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var prevMode = AudioManager.MODE_NORMAL
    private var userLine = StringBuilder()
    private var botLine = StringBuilder()
    private var reconnects = 0

    // ---------- ciclo de vida ----------

    fun start() {
        if (active) return
        active = true; reconnects = 0
        cb.onState("conectando")
        openSocket()
    }

    fun stop(reason: String = "Voz desligada.") {
        if (!active) return
        active = false; ready = false
        try { ws?.close() } catch (_: Exception) {}
        ws = null
        stopAudio()
        cb.onState("desligado")
        cb.onEnd(reason)
    }

    val isActive: Boolean get() = active

    private fun openSocket() {
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
                URLEncoder.encode(prefs.geminiKey, "UTF-8")
        ws = MiniWebSocket(url, this).also { it.connect() }
    }

    // ---------- WebSocket ----------

    override fun onOpen() {
        JLog.i("GEMINI", "Conectado; enviando setup (modelo ${prefs.geminiModel})")
        ws?.sendText(setupMessage(prefs, !noLanguage).toString())
    }

    override fun onText(text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { JLog.e("GEMINI", "mensagem não-JSON: ${text.take(200)}"); return }
        when {
            m.has("setupComplete") -> {
                JLog.i("GEMINI", "Sessão pronta")
                ready = true; everReady = true; reconnects = 0
                startAudio()
                cb.onState("ouvindo")
            }
            m.has("serverContent") -> handleContent(m.getJSONObject("serverContent"))
            m.has("toolCall") -> handleToolCall(m.getJSONObject("toolCall"))
            m.has("toolCallCancellation") -> {
                val ids = m.getJSONObject("toolCallCancellation").optJSONArray("ids")
                JLog.i("GEMINI", "Chamada de ferramenta cancelada pelo Gemini: $ids")
                val set = HashSet<String>(); if (ids != null) for (i in 0 until ids.length()) set.add(ids.optString(i))
                cancelCalls { it.id in set }
            }
            m.has("goAway") -> { JLog.i("GEMINI", "Servidor vai encerrar a sessão: ${m.optJSONObject("goAway")}") }
            m.has("error") -> JLog.e("GEMINI", "Erro: ${text.take(500)}")
        }
    }

    override fun onClosed(code: Int, reason: String) {
        JLog.i("GEMINI", "Conexão fechada: $code $reason")
        ready = false
        stopAudio()
        if (!active) return
        // Se recusou o campo de idioma, tenta de novo sem ele.
        if (!everReady && !noLanguage && (reason.contains("languageCode", true) || reason.contains("language_code", true) || reason.contains("transcription", true) || reason.contains("speech_config", true) || reason.contains("speechConfig", true))) {
            JLog.i("GEMINI", "Idioma recusado pelo modelo; conectando sem ele")
            noLanguage = true
            reconnect(); return
        }
        // Fechou logo no início = configuração recusada (modelo/chave/cota). Não fica tentando.
        if (code != 1000 && reason.isNotBlank() && reconnects == 0 && !everReady) {
            active = false
            cb.onState("desligado")
            cb.onEnd("Gemini recusou: ${reason.take(160)}")
            return
        }
        reconnect()
    }

    override fun onFailure(e: Exception) {
        JLog.e("GEMINI", "Falha na conexão: ${e.message}")
        ready = false
        stopAudio()
        if (!active) return
        if (!everReady) {
            active = false
            cb.onState("desligado")
            cb.onEnd("Não consegui conectar ao Gemini: ${e.message?.take(160)}")
            return
        }
        reconnect()
    }

    private var everReady = false

    private fun reconnect() {
        if (reconnects >= 3) { active = false; cb.onState("desligado"); cb.onEnd("A conexão com o Gemini caiu."); return }
        reconnects++
        cb.onState("conectando")
        Thread { Thread.sleep(800L * reconnects); if (active) openSocket() }.start()
    }

    // setupMessage(prefs) fica no companion para o botão de teste usar sem abrir áudio.

    private fun handleContent(sc: JSONObject) {
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            lastUserSpeechAt = System.currentTimeMillis()
            userLine.append(it); cb.onUserText(userLine.toString().trim())
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
            // As marcações ("<!--no speech-->") às vezes chegam picadas: limpa a linha inteira.
            botLine.append(it)
            val shown = clean(botLine.toString()).trim()
            if (shown.isNotEmpty() && !shown.startsWith("<")) cb.onAssistantText(shown)
        }
        if (sc.optBoolean("interrupted")) {
            // Você começou a falar: corta a fala do Jarvis na hora.
            playQueue.clear()
            try { track?.pause(); track?.flush(); track?.play() } catch (_: Exception) {}
            botLine.clear()
        }
        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType")
                if (!mime.startsWith("audio/")) continue
                val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
                ensureTrack(rate)
                playQueue.offer(Base64.decode(inline.optString("data"), Base64.DEFAULT))
                cb.onState("falando")
            }
        }
        if (sc.optBoolean("turnComplete")) {
            if (userLine.isNotBlank()) JLog.i("GEMINI", "Você: ${userLine.toString().trim()}")
            clean(botLine.toString()).trim().takeIf { it.isNotEmpty() }?.let { JLog.i("GEMINI", "Jarvis: $it") }
            userLine.clear(); botLine.clear()
            cb.onState("ouvindo")
        }
    }

    /** Tira marcações internas que o modelo às vezes transcreve ("<no speech>", "{pause}", espaços invisíveis). */
    private fun clean(t: String): String =
        t.replace(Regex("<[^>]*>|\\{[^}]*\\}|[\\u200B-\\u200D\\uFEFF]"), "")

    // Proteção contra pedido duplicado (o modelo às vezes chama a mesma ferramenta 2x seguidas).
    private var lastReq = ""
    private var lastReqAt = 0L
    private var lastResult: Pair<String, Boolean>? = null
    /** Última vez que o usuário falou algo (transcrição de entrada). Repetição sem fala nova = loop do modelo. */
    @Volatile private var lastUserSpeechAt = 0L
    @Volatile private var noLanguage = false
    @Volatile private var lastJobStartAt = 0L
    @Volatile private var lastIgnoredKey = ""

    /** Uma chamada de ferramenta em fila ou em execução. */
    private class Job(val id: String, val name: String, val key: String) {
        @Volatile var future: java.util.concurrent.Future<*>? = null
        @Volatile var superseded = false
        @Volatile var running = false
    }
    private val jobs = java.util.concurrent.CopyOnWriteArrayList<Job>()

    /** Cancela chamadas (em fila ou rodando). Não responde ao Gemini por elas. */
    private fun cancelCalls(match: (Job) -> Boolean) {
        for (j in jobs) if (match(j)) {
            j.superseded = true
            if (j.running) cb.cancelTask()
            j.future?.cancel(true)
            jobs.remove(j)
        }
    }

    private fun handleToolCall(tc: JSONObject) {
        val calls = tc.optJSONArray("functionCalls") ?: return
        for (i in 0 until calls.length()) {
            val c = calls.getJSONObject(i)
            val id = c.optString("id"); val name = c.optString("name")
            val args = c.optJSONObject("args") ?: JSONObject()
            JLog.i("GEMINI", "Ferramenta: $name $args")
            if (name == "encerrar_conversa") {
                sendToolResponse(id, name, JSONObject().put("ok", true))
                Thread { Thread.sleep(400); stop("Até mais.") }.start()
                continue
            }
            val pedido = args.optString("pedido")
            val key = Actions.normalize(pedido)
            // Repetido = mesmo pedido já feito (ou em andamento) e o usuário não falou nada novo desde então.
            val inProgress = jobs.any { it.key == key }
            if ((inProgress || (key == lastReq && lastResult != null)) && lastUserSpeechAt <= maxOf(lastReqAt, lastJobStartAt)) {
                if (key != lastIgnoredKey) JLog.i("GEMINI", "Pedido repetido ignorado: \"$pedido\" (repetições seguintes não aparecem no log)")
                lastIgnoredKey = key
                sendToolResponse(id, name, JSONObject()
                    .put("resultado", if (inProgress) "JÁ ESTÁ SENDO FEITO. Não chame de novo." else "JÁ FEITO. Não chame a ferramenta de novo; espere o usuário pedir outra coisa.")
                    .put("falar", false))
                continue
            }
            // Pedido novo: o que estava em andamento ou na fila fica velho. Cancela e avisa o Gemini.
            for (old in jobs) {
                JLog.i("GEMINI", "Interrompendo pedido anterior por um novo: \"${old.key}\"")
                sendToolResponse(old.id, old.name, JSONObject().put("resultado", "INTERROMPIDO: o usuário fez um novo pedido.").put("falar", false))
            }
            cancelCalls { true }

            cb.onState("agindo")
            val job = Job(id, name, key)
            jobs.add(job)
            lastJobStartAt = System.currentTimeMillis()
            lastIgnoredKey = ""
            job.future = taskExec.submit {
                if (job.superseded) return@submit
                job.running = true
                val r = try { cb.runTask(pedido) } catch (e: Exception) { ("Erro: ${e.message}") to true }
                job.running = false
                jobs.remove(job)
                if (job.superseded || Thread.currentThread().isInterrupted) return@submit
                lastReq = key; lastReqAt = System.currentTimeMillis(); lastResult = r
                sendToolResponse(id, name, JSONObject().put("resultado", r.first).put("falar", r.second))
                cb.onState("ouvindo")
            }
        }
    }

    private fun sendToolResponse(id: String, name: String, response: JSONObject) {
        val msg = JSONObject().put("toolResponse", JSONObject().put("functionResponses",
            JSONArray().put(JSONObject().put("id", id).put("name", name).put("response", response))))
        ws?.sendText(msg.toString())
    }

    // ---------- áudio ----------

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        if (recorder != null) return
        prevMode = am.mode
        try { am.mode = AudioManager.MODE_IN_COMMUNICATION } catch (_: Exception) {}
        routeToSpeaker()
        val rate = 16000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
        } catch (e: Exception) { JLog.e("GEMINI", "AudioRecord falhou", e); cb.onEnd("Microfone indisponível."); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { JLog.e("GEMINI", "AudioRecord não inicializou"); rec.release(); cb.onEnd("Microfone indisponível."); return }
        if (AcousticEchoCanceler.isAvailable()) try { AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true } catch (_: Exception) {}
        if (NoiseSuppressor.isAvailable()) try { NoiseSuppressor.create(rec.audioSessionId)?.enabled = true } catch (_: Exception) {}
        recorder = rec
        rec.startRecording()
        Thread({
            val buf = ByteArray(rate / 25 * 2) // 40 ms
            while (active && recorder === rec) {
                val n = try { rec.read(buf, 0, buf.size) } catch (_: Exception) { -1 }
                if (n <= 0) { if (n < 0) break else continue }
                if (!ready) continue
                val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                ws?.sendText("{\"realtimeInput\":{\"audio\":{\"data\":\"$b64\",\"mimeType\":\"audio/pcm;rate=16000\"}}}")
            }
        }, "gemini-mic").start()
        Thread({
            while (active) {
                val chunk = try { playQueue.take() } catch (_: InterruptedException) { break }
                try { track?.write(chunk, 0, chunk.size) } catch (_: Exception) {}
            }
        }, "gemini-play").start()
    }

    private fun ensureTrack(rate: Int) {
        if (track != null && track!!.sampleRate == rate) return
        try { track?.release() } catch (_: Exception) {}
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(min, rate))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { it.play() }
    }

    /** Em modo "chamada" o Android manda o som para o fone de ouvido do celular: força o alto-falante (se não houver fone/Bluetooth). */
    private fun routeToSpeaker() {
        try {
            val devices = am.availableCommunicationDevices
            val external = devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            val target = external ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (target != null) am.setCommunicationDevice(target)
        } catch (e: Exception) { JLog.e("GEMINI", "Não consegui escolher o alto-falante: ${e.message}") }
    }

    private fun stopAudio() {
        val r = recorder; recorder = null
        try { r?.stop() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
        playQueue.clear()
        try { track?.stop(); track?.release() } catch (_: Exception) {}
        track = null
        try { am.clearCommunicationDevice() } catch (_: Exception) {}
        try { am.mode = prevMode } catch (_: Exception) {}
    }

    companion object {
        fun setupMessage(prefs: Prefs, withLanguage: Boolean = true): JSONObject {
            val fn = JSONArray()
                .put(JSONObject()
                    .put("name", "usar_celular")
                    .put("description", "Executa no celular/tablet tudo que envolve o aparelho: abrir apps, tocar, rolar, digitar, pesquisar, " +
                            "mandar mensagens, ler o que está na tela, responder perguntas sobre a tela. Passe o pedido do usuário com as palavras dele.")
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
    - Quando a ferramenta voltar com falar=false (foi uma ação), não diga nada (no máximo "pronto" se ele perguntar).
    - Quando voltar com falar=true, diga o "resultado" com naturalidade. Se o resultado for uma pergunta (ex.: confirmar envio), faça a pergunta e, quando ele responder, chame usar_celular de novo com a resposta dele.
    - Hora, data, bateria, espaço livre, contas, alarmes, timers, volume, brilho e ligar/desligar Wi-Fi, Bluetooth etc.: chame usar_celular (o aparelho resolve na hora).
    - Perguntas de conhecimento geral você mesmo responde, em no máximo 2 frases.
    - Se ele se despedir ou pedir para parar de ouvir, chame encerrar_conversa.
    - Chame usar_celular UMA ÚNICA vez por pedido falado. Nunca repita a mesma chamada sem um pedido novo do usuário, mesmo que o resultado pareça curto.
- Ignore conversas dele com outras pessoas que claramente não são para você.
- O usuário fala português do Brasil; interprete tudo como português.
    """.trimIndent()
            return JSONObject().put("setup", JSONObject()
                .put("model", "models/" + prefs.geminiModel.removePrefix("models/"))
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")).apply {
                if (withLanguage) put("speechConfig", JSONObject().put("languageCode", "pt-BR"))
            })
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sys))))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", fn)))
                .put("inputAudioTranscription", JSONObject().apply {
                // Dica de idioma para a transcrição (sem ela, trechos saem em espanhol/italiano).
                if (withLanguage) put("languageCodes", JSONArray().put("pt-BR"))
            })
                .put("outputAudioTranscription", JSONObject()))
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
                    result = if (reason.contains("languageCode", true) || reason.contains("language_code", true) || reason.contains("transcription", true) || reason.contains("speech", true))
                        "⚠️ Gemini funciona, mas sem o ajuste de idioma (o app conecta sem ele): ${reason.take(120)}"
                    else "❌ Gemini recusou ($code): ${reason.take(200)}"
                    latch.countDown()
                }
                override fun onFailure(e: Exception) { result = "❌ Falha: ${e.message?.take(200)}"; latch.countDown() }
            }
            val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" +
                    URLEncoder.encode(prefs.geminiKey, "UTF-8")
            socket = MiniWebSocket(url, l).also { it.connect() }
            latch.await(12, java.util.concurrent.TimeUnit.SECONDS)
            socket.close()
            JLog.i("GEMINI", "Teste: $result")
            return result
        }
    }
}
