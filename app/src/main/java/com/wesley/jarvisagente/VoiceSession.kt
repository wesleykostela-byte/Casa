package com.wesley.jarvisagente

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Escuta contínua: reinicia o reconhecimento sozinha depois de cada frase, para você emendar comandos sem tocar em nada.
 *
 * O que ela faz para parecer instantânea e nunca travar:
 *  - **parcial estável**: comandos seguros e fáceis de desfazer (voltar, rolar, mídia, volume ±, brilho ±, zoom, lanterna,
 *    "de novo", "para" durante uma tarefa, números quando há rótulos na tela) rodam quando o texto parcial fica parado por
 *    250–650 ms, sem esperar o silêncio final ([PartialGate]). A sessão é cancelada (não chega um final duplicado) e o
 *    ERROR_CLIENT que alguns reconhecedores mandam depois do cancelamento é ignorado;
 *  - **reconhecedor no aparelho** (API 31+) quando há pacote pt‑BR instalado (conferido com checkRecognitionSupport, API 33+;
 *    se faltar o pacote, pede o download uma vez e usa o padrão até lá), com recuo automático para o reconhecedor padrão;
 *  - **sessão segmentada** (API 33+): uma sessão longa entrega cada frase por onSegmentResults, sem reiniciar (sem janela
 *    surda nem bip entre frases). Se o reconhecedor ignorar ou falhar, volta sozinha ao modo clássico;
 *  - **termos preferidos** (EXTRA_BIASING_STRINGS, API 33+): "Jarvis", nomes de apps e contatos ([setBiasing]);
 *  - cada código de erro tem tratamento próprio (tabela em [onRecognizerError]);
 *  - **bip**: silencia NOTIFICATION e SYSTEM por um instante a cada início; MUSIC só quando nada está tocando (a música do
 *    usuário nunca é silenciada). Os fluxos silenciados ficam gravados e são restaurados na próxima abertura se o app morrer
 *    no meio;
 *  - **barge-in**: enquanto o TTS fala ([beginSpeaking]/[endSpeaking]), continua ouvindo só para "para/parar/chega/cancela/
 *    Jarvis para"; o resto é tratado como eco da própria voz e descartado (palavra que está na frase falada nunca conta).
 */
class VoiceSession(private val ctx: Context, private val cb: Callbacks) {

    interface Callbacks {
        fun onPartial(text: String)
        fun onFinal(text: String)
        /** O mesmo, com as outras leituras que o reconhecedor deu para esta fala (da mais provável para a menos). */
        fun onFinal(text: String, others: List<String>) { onFinal(text) }
        fun onIdleTimeout()
        fun onFatal(message: String)
        /** Comando seguro executado em cima do parcial estável. Padrão: mesmo caminho de [onFinal]. */
        fun onEarly(text: String) { onFinal(text) }
        /** O usuário mandou parar enquanto o Jarvis falava (barge-in). Quem implementa deve calar o TTS. */
        fun onBargeIn(text: String) {}
        /** Mudança de motor/estado do reconhecimento (para log e diagnóstico). */
        fun onEngine(info: String) { JLog.i("VOZ", info) }
    }

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val store = ctx.getSharedPreferences("jarvis_voz", Context.MODE_PRIVATE)
    private var rec: SpeechRecognizer? = null
    private var recOnDevice = false

    @Volatile var active = false
        private set
    @Volatile private var paused = false
    private var listening = false
    private var sessionSegmented = false          // a sessão atual pediu modo segmentado
    private var sessionReady = false              // já veio onReadyForSpeech nesta sessão
    private var startCalledAt = 0L
    private var cancelAt = 0L                     // último cancelamento NOSSO (para ignorar o ERROR_CLIENT que vem depois)
    private var swapAt = 0L                       // última troca de reconhecedor
    private var swapDeaths = 0                    // quantos seguidos caíram junto com o antigo
    private var errorsInRow = 0
    private var busyInRow = 0
    @Volatile private var lastSpeechAt = 0L

    // ---- configuração (o AgentService pode mudar) ----
    /** Tempo sem nenhum comando para desligar sozinho (economia de bateria). */
    @Volatile var idleLimitMs = IDLE_LIMIT_MS
    /** Executar comandos seguros em cima do parcial estável. */
    @Volatile var earlyEnabled = true
    /** Preferir o reconhecedor no aparelho quando houver pacote pt‑BR. */
    @Volatile var preferOnDevice = true
    /** Tentar sessão segmentada (API 33+). */
    @Volatile var segmentedEnabled = true
    /** Silenciar o bip de início. */
    @Volatile var muteBeep = true
    /** Ouvir "para" enquanto o TTS fala. */
    @Volatile var bargeInEnabled = true
    /** Silêncio que fecha a frase no modo clássico (o reconhecedor pode ignorar). */
    @Volatile var silenceMs = 900L
    /** Quantos rótulos numerados estão na tela agora (0 = nenhum). Ligado pelo AgentService. */
    @Volatile var labelCount: () -> Int = { 0 }
    /** Há tarefa em andamento? (aí "para" roda no parcial). Ligado pelo AgentService. */
    @Volatile var busyNow: () -> Boolean = { false }

    @Volatile private var biasing: ArrayList<String> = arrayListOf("Jarvis")

    /** Termos que o reconhecedor deve preferir (API 33+): "Jarvis" + nomes de apps e contatos. Máximo 100. */
    fun setBiasing(terms: Collection<String>) {
        val l = LinkedHashSet<String>(); l.add("Jarvis")
        for (t in terms) { val s = t.trim(); if (s.length in 2..40) l.add(s); if (l.size >= 100) break }
        biasing = ArrayList(l)
    }

    init { repairMutedStreams() }

    // =====================================================================================================  ciclo de vida

    fun start() = main.post {
        if (active) return@post
        runGen++
        val anyEngine = SpeechRecognizer.isRecognitionAvailable(ctx) ||
                (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx))
        if (!anyEngine) { cb.onFatal("Reconhecimento de voz indisponível neste aparelho."); return@post }
        active = true; paused = false; errorsInRow = 0; busyInRow = 0
        lastSpeechAt = now()
        val gen = runGen
        if (needsProbe()) probeOnDevice { if (active && gen == runGen) { create(); listen() } }
        else { create(); listen() }
    }

    fun stop() = main.post {
        active = false; paused = false; listening = false; speakingText = null
        runGen++
        cancelEarly(); main.removeCallbacks(segmentStall)
        unmuteBeep()
        destroyRec()
    }

    /** Para de ouvir (sem barge-in). */
    fun pause() = main.post {
        paused = true
        cancelOwn()
    }

    fun resume() = main.post {
        paused = false
        if (active) restart(120)
    }

    /** O Jarvis vai falar [text]: ouve só pedidos de parar (barge-in) ou pausa, conforme [bargeInEnabled]. */
    fun beginSpeaking(text: String) = main.post {
        speakingText = CommandParser.norm(text)
        cancelEarly()
        if (!active) return@post
        if (!bargeInEnabled || bargeInBroken) { paused = true; cancelOwn(); return@post }
        paused = false
        // A sessão em curso pode ter som misturado; recomeça já em modo barge-in.
        cancelOwn(); restart(60)
    }

    /** O Jarvis terminou de falar: descarta o que foi ouvido durante a fala (eco) e volta a ouvir normalmente. */
    fun endSpeaking() = main.post {
        val was = speakingText != null
        speakingText = null
        paused = false
        if (!active) return@post
        if (was) { cancelOwn(); restart(150) } else if (!listening) restart(150)
    }

    /** Marca atividade (comando em execução) para não desligar por inatividade. */
    fun touch() { lastSpeechAt = now() }

    // =====================================================================================================  motor

    private fun now() = SystemClock.elapsedRealtime()

    private fun wantOnDevice(): Boolean {
        if (!preferOnDevice || Build.VERSION.SDK_INT < 31 || onDeviceBroken) return false
        if (onDeviceLang == LANG_NOT_SUPPORTED || onDeviceLang == LANG_DOWNLOADING) return false
        return try { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) } catch (_: Exception) { false }
    }

    private fun needsProbe(): Boolean = Build.VERSION.SDK_INT >= 33 && preferOnDevice && !onDeviceBroken &&
            (onDeviceLang == LANG_UNKNOWN || (onDeviceLang == LANG_DOWNLOADING && now() - lastProbeAt > 10 * 60_000L)) &&
            try { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) } catch (_: Exception) { false }

    /** API 33+: o reconhecedor no aparelho tem pt‑BR instalado? Se só "suportado", pede o download uma vez. */
    private fun probeOnDevice(then: () -> Unit) {
        if (Build.VERSION.SDK_INT < 33) { then(); return }
        lastProbeAt = now()
        var done = false
        val finish = { if (!done) { done = true; then() } }
        main.postDelayed({ finish() }, 700)          // não espera mais que isso para começar a ouvir
        val probe = try { SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) } catch (e: Exception) {
            onDeviceBroken = true; cb.onEngine("Reconhecedor no aparelho indisponível (${e.javaClass.simpleName})"); finish(); return
        }
        try {
            probe.checkRecognitionSupport(baseIntent(onDevice = true), ctx.mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    try { probe.destroy() } catch (_: Exception) {}
                    val inst = s.installedOnDeviceLanguages.any { isPtBr(it) }
                    val pend = s.pendingOnDeviceLanguages.any { isPtBr(it) }
                    val supp = s.supportedOnDeviceLanguages.any { isPtBr(it) }
                    onDeviceLang = when { inst -> LANG_INSTALLED; pend -> LANG_DOWNLOADING; supp -> LANG_DOWNLOADING; else -> LANG_NOT_SUPPORTED }
                    when {
                        inst -> cb.onEngine("Reconhecimento no aparelho (pt-BR instalado)")
                        pend -> cb.onEngine("Pacote pt-BR do reconhecimento no aparelho está baixando; uso o padrão até lá")
                        supp -> requestDownload()
                        else -> cb.onEngine("Reconhecedor no aparelho sem pt-BR; uso o padrão")
                    }
                    finish()
                }
                override fun onError(error: Int) {
                    try { probe.destroy() } catch (_: Exception) {}
                    // ERROR_CANNOT_CHECK_SUPPORT etc.: tenta assim mesmo; se falhar na hora, o recuo resolve.
                    cb.onEngine("Não deu para conferir o pacote pt-BR (erro $error); tento o reconhecedor no aparelho")
                    onDeviceLang = LANG_UNCHECKED
                    finish()
                }
            })
        } catch (e: Exception) {
            try { probe.destroy() } catch (_: Exception) {}
            onDeviceLang = LANG_UNCHECKED
            finish()
        }
    }

    private fun requestDownload() {
        if (Build.VERSION.SDK_INT < 33) return
        if (store.getBoolean("ptbr_download_asked", false)) {
            cb.onEngine("Pacote pt-BR do reconhecimento no aparelho ainda não instalado; uso o padrão")
            return
        }
        store.edit().putBoolean("ptbr_download_asked", true).apply()
        try {
            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            r.triggerModelDownload(baseIntent(onDevice = true))
            main.postDelayed({ try { r.destroy() } catch (_: Exception) {} }, 2000)
            cb.onEngine("Pedi o download do pacote de voz pt-BR do aparelho; até terminar uso o reconhecimento padrão")
        } catch (e: Exception) {
            cb.onEngine("Download do pacote pt-BR não disponível (${e.javaClass.simpleName})")
        }
    }

    private fun isPtBr(tag: String) = tag.replace('_', '-').equals("pt-BR", ignoreCase = true)

    private fun create() {
        destroyRec()
        val od = wantOnDevice()
        val r = try {
            if (od && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            else SpeechRecognizer.createSpeechRecognizer(ctx)
        } catch (e: Exception) {
            if (od) { onDeviceBroken = true; cb.onEngine("Reconhecedor no aparelho falhou ao criar; uso o padrão") }
            try { SpeechRecognizer.createSpeechRecognizer(ctx) } catch (e2: Exception) { null }
        }
        if (r == null) { rec = null; return }
        recOnDevice = od && !onDeviceBroken
        r.setRecognitionListener(Ear().also { ear = it })
        rec = r
    }

    private fun destroyRec() {
        val r = rec ?: return
        rec = null; ear = null; swapAt = now()
        try { r.cancel() } catch (_: Exception) {}
        try { r.destroy() } catch (_: Exception) {}
    }

    private fun baseIntent(onDevice: Boolean) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        if (!onDevice && preferOffline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }

    private fun sessionIntent(segmented: Boolean, barge: Boolean): Intent = baseIntent(recOnDevice).apply {
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)       // a 1ª vale; as outras desempatam nomes (ver AgentService.secondHearing)
        if (segmented) {
            // Sessão longa; cada frase vem em onSegmentResults. A doc manda pôr o extra-tipo com valor no mesmo intent.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, SEGMENTED_SESSION_MS)
        } else if (!barge) {
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
        }
        if (Build.VERSION.SDK_INT >= 33) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, biasing)
    }

    // =====================================================================================================  laço

    private fun listen() {
        if (!active || paused || listening) return
        if (now() - lastSpeechAt > idleLimitMs) { cb.onIdleTimeout(); return }
        val r = rec ?: run { create(); rec } ?: run { hard(-1, 1500, recreate = true); return }
        val barge = speakingText != null
        val seg = segmentedEnabled && !barge && Build.VERSION.SDK_INT >= 33 && segmentedOk != false
        sessionSegmented = seg; sessionReady = false; talkingAt = 0L
        segmentEarlyText = null; segmentFiredEarly = false
        if (muteBeep) muteBeepNow()
        listening = true
        startCalledAt = now()
        val seq = ++sessionSeq
        try { r.startListening(sessionIntent(seg, barge)) }
        catch (e: Exception) { listening = false; unmuteBeep(); hard(-2, 500, recreate = true); return }
        newsAt = startCalledAt
        main.postDelayed({ watch(seq) }, READY_LIMIT_MS)
        if (seg) main.postDelayed({ renew(seq) }, renewMs)
    }

    /**
     * Rede de segurança da sessão segmentada que nunca termina: pode ter travado, e impediria o desligamento por inatividade.
     * Trocar custa uns décimos de segundo sem ouvir: não troca no meio de uma frase, nem enquanto o nível da voz continua chegando
     * (está viva), até [SEGMENTED_MAX_MS].
     */
    private fun renew(seq: Int) {
        if (seq != sessionSeq || !listening || !sessionSegmented) return
        val t = now()
        if (talkingAt > 0 && t - talkingAt < 3_000) { main.postDelayed({ renew(seq) }, 300); return }
        val alive = sessionReady && t - newsAt < 3_000 && t - startCalledAt < SEGMENTED_MAX_MS && t - lastSpeechAt <= idleLimitMs
        if (alive) { main.postDelayed({ renew(seq) }, 10_000); return }
        cancelOwn(); restart(40)
    }

    private var runGen = 0
    private var sessionSeq = 0
    private var newsAt = 0L                       // última notícia do reconhecedor nesta sessão (pronto, parcial, nível da voz…)
    private var talkingAt = 0L                    // última notícia da frase que está no meio (0 = nenhuma)

    /**
     * O reconhecedor pode ficar mudo: nem abre o microfone, nem dá erro (o app do Google acabou de se atualizar, travou…). Sem
     * esta conferência a escuta parecia ligada e não ouvia nada: por 90 s no modo segmentado, para sempre no clássico.
     */
    private fun watch(seq: Int) {
        if (seq != sessionSeq || !listening || !active || paused) return
        val quiet = now() - newsAt
        val limit = if (sessionReady) QUIET_LIMIT_MS else READY_LIMIT_MS + 2_000L * errorsInRow.coerceAtMost(4)   // lento, e não travado
        if (sessionSegmented && sessionReady) return            // esta tem a rede de segurança dela (ver listen)
        if (quiet < limit) { main.postDelayed({ watch(seq) }, limit - quiet + 20); return }
        cb.onEngine("$STUCK (${if (sessionReady) "sem notícia" else "não abriu o microfone"} há ${quiet / 1000} s, ${engineName()}): começo de novo")
        // na segunda vez seguida, sem a sessão longa: alguns reconhecedores travam com ela
        if (sessionSegmented && segmentedOk != true && errorsInRow >= 1) segmentedOk = false
        cancelOwn()
        unmuteBeep()
        hard(-3, 200, recreate = true)
    }

    private fun restart(delay: Long, recreate: Boolean = false) {
        val gen = runGen
        main.postDelayed({
            if (!active || gen != runGen) return@postDelayed
            if (recreate) create()
            listen()
        }, delay)
    }

    /** Cancela a sessão atual por decisão nossa (o ERROR_CLIENT que alguns reconhecedores mandam em seguida é ignorado). */
    private fun cancelOwn() {
        cancelEarly(); main.removeCallbacks(segmentStall); lastPartial = null; lastPartialAt = 0L
        if (!listening) return
        listening = false
        cancelAt = now()
        try { rec?.cancel() } catch (_: Exception) {}
    }

    // =====================================================================================================  parcial estável

    private var earlyText: String? = null
    private val earlyRunnable = Runnable { fireEarly() }
    private var segmentEarlyText: String? = null   // modo segmentado: o que já rodou no parcial desta frase
    private var lastEarly: String? = null          // último comando que rodou no parcial (o resto da frase pode chegar depois)
    private var lastEarlyAt = 0L
    private var segmentFiredEarly = false

    private fun cancelEarly() { main.removeCallbacks(earlyRunnable); earlyText = null }

    private fun considerEarly(text: String) {
        main.removeCallbacks(earlyRunnable)
        earlyText = null
        if (!earlyEnabled || segmentFiredEarly) return
        val delay = try { PartialGate.delayFor(text, labelCount(), busyNow()) } catch (_: Exception) { null } ?: return
        earlyText = text
        main.postDelayed(earlyRunnable, delay)
    }

    private fun fireEarly() {
        val t = earlyText ?: return
        earlyText = null
        if (!listening || !active) return
        lastSpeechAt = now()
        lastEarly = CommandParser.norm(t); lastEarlyAt = now()
        if (sessionSegmented) {
            // Não derruba a sessão segmentada: só marca o que já rodou, para o resultado do segmento não duplicar.
            segmentEarlyText = lastEarly; segmentFiredEarly = true
        } else {
            cancelOwn()
            restart(40)
        }
        JLog.i("VOZ", "Parcial estável executado: \"${t.take(60)}\"")
        cb.onEarly(t)
    }

    /** Resultado final de uma frase (clássico ou segmento): entrega, sem duplicar o que já rodou no parcial. */
    private fun deliverFinal(raw: String, others: List<String> = emptyList()) {
        val t = raw.trim()
        val early = segmentEarlyText
        segmentEarlyText = null; segmentFiredEarly = false
        if (t.length < 2) return
        lastSpeechAt = now()
        val ran = lastEarly?.takeIf { now() - lastEarlyAt < 3_000 }
        lastEarly = null
        // "aumenta o volume" rodou no parcial e a frase era "aumenta o volume em 20": desfaz o pedaço e faz a frase inteira
        // (sem isto o "em 20" virava um pedido solto ao Claude).
        if (ran != null) PartialGate.whole(ran, t)?.let { cb.onFinal("desfaz e $it"); return }
        if (early != null) {
            val n = CommandParser.norm(t)
            if (n == early) return                                  // já foi executado no parcial
            if (n.startsWith("$early ")) {                          // "volta" já rodou; chegou "volta volta": roda só o resto
                val rest = n.substring(early.length + 1).trim()
                if (rest.length >= 2 && CommandParser.parse(rest) != null) { cb.onFinal(rest); return }
            }
        }
        cb.onFinal(t, others.filter { o -> o.length >= 2 && CommandParser.norm(o) != CommandParser.norm(t) }.distinctBy { CommandParser.norm(it) })
    }

    // =====================================================================================================  barge-in

    @Volatile private var speakingText: String? = null

    private fun isBargeStop(text: String): Boolean {
        val spoken = speakingText ?: return false
        return bargeStop(text, spoken)
    }

    // =====================================================================================================  bip

    private var mutedStreams = emptyList<Int>()
    private var muteToken = 0

    /**
     * Silencia o bip do reconhecedor. NOTIFICATION e SYSTEM sempre; MUSIC só quando nada está tocando (a música do usuário
     * nunca some). Desfaz em onReadyForSpeech + 250 ms ou, no máximo, 1,2 s depois. Grava o que silenciou para consertar se
     * o processo morrer no meio (ver [repairMutedStreams]).
     */
    private fun muteBeepNow() {
        if (now() < noMuteUntil) return          // um comando de som está rodando agora: não mexe (ver releaseMute)
        val token = ++muteToken
        if (mutedStreams.isEmpty()) {
            val streams = mutableListOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)
            if (!am.isMusicActive && am.mode == AudioManager.MODE_NORMAL) streams.add(AudioManager.STREAM_MUSIC)
            store.edit().putString("muted", streams.joinToString(",")).apply()
            val done = ArrayList<Int>()
            for (s in streams) {
                try {
                    if (!am.isStreamMute(s)) { am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, 0); done.add(s) }
                } catch (_: Exception) {}
            }
            mutedStreams = done
            if (done.isEmpty()) store.edit().remove("muted").apply()
        }
        main.postDelayed({ if (token == muteToken) unmuteBeep() }, 1200)
    }

    @Volatile private var noMuteUntil = 0L

    /**
     * Um comando vai ler ou mudar o som agora (volume, mudo, silencioso, desfazer). O silêncio do bip faria o volume ser
     * lido como 0 ("aumenta em 20" partia do zero), o "desfaz" devolver o aparelho mudo e o "silencia" do usuário ser
     * desfeito junto com o nosso. Desfaz o silêncio já e não o liga de novo por um instante (no pior caso, ouve-se um bip).
     * De qualquer thread. Leva poucos milésimos; com a thread principal ocupada (o reconhecedor abrindo) espera até 1,5 s, porque
     * ler o volume antes disso dava 0.
     */
    fun releaseMute() {
        noMuteUntil = now() + 1_500
        if (Looper.myLooper() == Looper.getMainLooper()) { unmuteBeep(); return }
        val done = java.util.concurrent.CountDownLatch(1)
        main.postAtFrontOfQueue { try { noMuteUntil = now() + 1_500; unmuteBeep() } finally { done.countDown() } }
        done.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun unmuteBeep() {
        if (mutedStreams.isEmpty()) return
        for (s in mutedStreams) {
            try { am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        }
        mutedStreams = emptyList()
        store.edit().remove("muted").apply()
    }

    /** Se o app morreu com fluxos silenciados por nós, devolve o som (só os que nós gravamos). */
    private fun repairMutedStreams() {
        val saved = store.getString("muted", null) ?: return
        for (s in saved.split(',').mapNotNull { it.trim().toIntOrNull() }) {
            try { if (am.isStreamMute(s)) am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        }
        store.edit().remove("muted").apply()
        JLog.i("VOZ", "Som restaurado (fluxos silenciados numa sessão anterior que não terminou)")
    }

    // =====================================================================================================  ouvinte

    /** O ouvinte do reconhecedor em uso. O que acabamos de trocar ainda se despede ("caiu"), e isso não é notícia do novo. */
    private var ear: Ear? = null

    private inner class Ear : RecognitionListener {
        private val old get() = ear !== this

        override fun onReadyForSpeech(params: Bundle?) {
            if (old || !listening) return
            sessionReady = true; newsAt = now()
            errorsInRow = 0; busyInRow = 0; swapDeaths = 0
            val lat = now() - startCalledAt
            deafSum += lat; deafCount++
            if (lat > 900 || deafCount == 1) JLog.i("VOZ", "Microfone pronto em $lat ms (${engineName()})")
            val token = muteToken
            main.postDelayed({ if (token == muteToken) unmuteBeep() }, 250)
        }
        override fun onBeginningOfSpeech() { if (old) return; lastSpeechAt = now(); newsAt = lastSpeechAt; talkingAt = lastSpeechAt }
        override fun onRmsChanged(rmsdB: Float) { if (!old) newsAt = now() }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { if (!old) newsAt = now() }
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (old || !listening) return
            newsAt = now(); talkingAt = newsAt
            val t = first(partialResults) ?: return
            if (speakingText != null) {
                if (isBargeStop(t)) { stopForBargeIn(t) }
                return                                          // o resto é eco da própria voz
            }
            cb.onPartial(t)
            considerEarly(t)
            if (sessionSegmented) {
                lastPartial = t; lastPartialAt = now()
                main.removeCallbacks(segmentStall); main.postDelayed(segmentStall, SEGMENT_STALL_MS)
            }
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (old || !listening) return
            talkingAt = 0L
            if (segmentedOk != true) { segmentedOk = true; cb.onEngine("Sessão segmentada ativa (${engineName()})") }
            cancelEarly(); main.removeCallbacks(segmentStall)
            if (lastPartialAt > 0) {
                // Quanto o fim de frase do modo segmentado demora depois da última palavra. Se for lento, o clássico é melhor.
                segLatSum += now() - lastPartialAt; segLatCount++; lastPartialAt = 0L
                if (segLatCount >= 3 && segLatSum / segLatCount > SEGMENT_SLOW_MS) {
                    segmentedOk = false
                    cb.onEngine("Modo segmentado fecha a frase devagar (${segLatSum / segLatCount} ms); volto ao clássico")
                    // a sessão atual segue até o fim; a próxima já é clássica
                    main.postDelayed({ if (listening && sessionSegmented) { cancelOwn(); restart(40) } }, 50)
                }
            }
            val t = first(segmentResults) ?: run { segmentEarlyText = null; segmentFiredEarly = false; return }
            deliverFinal(t, rest(segmentResults))
        }

        override fun onEndOfSegmentedSession() {
            if (old || !listening) return
            listening = false
            cancelEarly(); main.removeCallbacks(segmentStall)
            restart(30)
        }

        override fun onResults(results: Bundle?) {
            if (old || !listening) return
            listening = false
            cancelEarly(); main.removeCallbacks(segmentStall)
            if (sessionSegmented && segmentedOk == null) {
                segmentedOk = false
                cb.onEngine("Reconhecedor ignorou o modo segmentado; uso o modo clássico")
            }
            val t = first(results)
            if (speakingText != null) {
                if (t != null && isBargeStop(t)) stopForBargeIn(t)
                restart(30)
                return
            }
            if (t != null) deliverFinal(t, rest(results)) else { segmentEarlyText = null; segmentFiredEarly = false }
            restart(30)
        }

        override fun onError(error: Int) { if (!old) onRecognizerError(error) }
    }

    private var lastPartial: String? = null
    private var lastPartialAt = 0L

    /** Modo segmentado: o parcial parou há 2,5 s e o segmento não veio. Entrega o parcial como final e volta ao clássico. */
    private val segmentStall = Runnable {
        val t = lastPartial
        if (!listening || !sessionSegmented || t == null) return@Runnable
        segmentedOk = false
        cb.onEngine("Modo segmentado não entregou a frase; volto ao clássico")
        cancelOwn()
        deliverFinal(t)
        restart(40)
    }

    private fun stopForBargeIn(t: String) {
        JLog.i("VOZ", "Interrompido durante a fala: \"${t.take(30)}\"")
        speakingText = null
        cancelOwn()
        cb.onBargeIn(t)
        restart(150)
    }

    private fun first(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }

    /** As outras leituras da mesma fala (sem a primeira). */
    private fun rest(b: Bundle?): List<String> =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.drop(1)?.filter { !it.isNullOrBlank() }?.map { it.trim() }.orEmpty()

    private fun engineName() = (if (recOnDevice) "no aparelho" else "padrão") + (if (sessionSegmented) ", segmentado" else "")

    /**
     * Tabela de erros (códigos de SpeechRecognizer):
     *  6 SPEECH_TIMEOUT, 7 NO_MATCH → normal, recomeça já;
     *  5 CLIENT → logo depois de um cancelamento nosso: ignora; senão recria;
     *  8 RECOGNIZER_BUSY → cancela e recomeça; recria se repetir;
     *  9 INSUFFICIENT_PERMISSIONS → fatal;
     *  1 NETWORK_TIMEOUT, 2 NETWORK, 10 TOO_MANY_REQUESTS → troca para o reconhecedor no aparelho se houver; senão espera crescente;
     *  3 AUDIO (microfone ocupado: ligação, outro app gravando) → espera 1,5 s;
     *  4 SERVER, 11 SERVER_DISCONNECTED → recria;
     *  12 LANGUAGE_NOT_SUPPORTED, 13 LANGUAGE_UNAVAILABLE → no aparelho: volta ao padrão; no padrão: tira o "preferir offline";
     *  erro antes de ficar pronto numa sessão segmentada → desliga o modo segmentado e tenta de novo (sem contar erro), a não ser
     *  que o erro diga outra coisa (idioma, rede, microfone ocupado): aí o modo segmentado não tem culpa.
     */
    private fun onRecognizerError(error: Int) {
        val t = now()
        // Eco do nosso cancel(). Com o microfone já aberto não é mais eco: ignorar deixava a escuta surda por 90 s.
        val open = listening && sessionReady
        if (error == SpeechRecognizer.ERROR_CLIENT && t - cancelAt < 800 && !open) return
        // Desligar o reconhecedor antigo costuma dar "caiu" no novo. Às vezes ele continua bom, às vezes caiu mesmo: quem diz é o
        // microfone. Se não abrir logo, reabre; se abrir, segue (reabrir à toa engolia a frase que já estava sendo dita).
        if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED && t - maxOf(cancelAt, swapAt) < 1_500 && !open) {
            val seq = sessionSeq
            if (listening) main.postDelayed({
                if (seq == sessionSeq && listening && !sessionReady && active && !paused) {
                    listening = false; swapDeaths++
                    cancelEarly()
                    hard(error, 60, recreate = true)
                }
            }, 600L * (1 + swapDeaths.coerceAtMost(4)))
            return
        }
        if (!listening && error != SpeechRecognizer.ERROR_RECOGNIZER_BUSY) return
        listening = false
        cancelEarly(); main.removeCallbacks(segmentStall)
        if (!active || paused) return
        val wasSegmented = sessionSegmented
        if (speakingText != null) {
            // Barge-in não pode atrapalhar a fala: em erro de motor, desiste do barge-in nesta fala.
            if (error == SpeechRecognizer.ERROR_AUDIO || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                bargeFails++; if (bargeFails >= 3) { bargeInBroken = true; cb.onEngine("Barge-in desligado (motor recusou ouvir durante a fala)") }
                paused = true; return
            }
        }
        if (wasSegmented && !sessionReady && segmentedOk != true &&
            (error !in OTHER_CAUSE || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED && errorsInRow >= 1)) {
            segmentedOk = false
            cb.onEngine("Modo segmentado recusado (erro $error); uso o modo clássico")
            restart(60, recreate = true); return
        }
        when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> { errorsInRow = 0; restart(30) }
            SpeechRecognizer.ERROR_CLIENT -> hard(error, 300, recreate = true)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                busyInRow++
                try { rec?.cancel() } catch (_: Exception) {}
                cancelAt = t
                if (busyInRow >= 3) hard(error, 600, recreate = true) else restart(250L * busyInRow, recreate = busyInRow >= 2)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                cb.onFatal("Sem permissão de microfone. Libere no app Jarvis Agente.")
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> {
                if (!recOnDevice && wantOnDeviceIfNetworkFails()) {
                    cb.onEngine("Sem rede para a voz (erro $error): passo para o reconhecimento no aparelho")
                    restart(60, recreate = true)
                } else hard(error, if (error == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) 3000 else 1200, recreate = true, backoff = true)
            }
            SpeechRecognizer.ERROR_AUDIO -> hard(error, 1500, recreate = false, backoff = true)
            SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> hard(error, 500, recreate = true)
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                when {
                    recOnDevice -> {
                        onDeviceLang = if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) LANG_DOWNLOADING else LANG_NOT_SUPPORTED
                        cb.onEngine("Reconhecedor no aparelho sem pt-BR agora (erro $error); uso o padrão")
                        if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) requestDownload()
                        restart(60, recreate = true)
                    }
                    preferOffline -> {
                        preferOffline = false
                        cb.onEngine("pt-BR offline indisponível (erro $error); deixo o reconhecedor usar a rede")
                        restart(60, recreate = true)
                    }
                    else -> hard(error, 1500, recreate = true)
                }
            }
            else -> hard(error, 500, recreate = true)
        }
    }

    private fun wantOnDeviceIfNetworkFails(): Boolean {
        if (Build.VERSION.SDK_INT < 31 || onDeviceBroken || onDeviceLang == LANG_NOT_SUPPORTED) return false
        val ok = try { SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) } catch (_: Exception) { false }
        if (ok) preferOnDevice = true
        return ok && wantOnDevice()
    }

    private fun hard(error: Int, delay: Long, recreate: Boolean, backoff: Boolean = false) {
        errorsInRow++
        JLog.e("VOZ", "Erro do reconhecedor: $error (${engineName()}, ${errorsInRow}º seguido)")
        if (recOnDevice && errorsInRow >= 3) {
            onDeviceBroken = true
            cb.onEngine("Reconhecedor no aparelho falhou $errorsInRow vezes; uso o padrão")
            restart(200, recreate = true); return
        }
        if (errorsInRow >= 8) {
            cb.onFatal("A voz falhou várias vezes (erro $error). Toque na bolha para tentar de novo."); return
        }
        restart(if (backoff) delay * errorsInRow.coerceAtMost(4) else delay, recreate)
    }

    /** Janela surda média (startListening → onReadyForSpeech), para o diagnóstico. */
    fun stats(): String = if (deafCount == 0) "sem medidas" else
        "microfone pronto em ${deafSum / deafCount} ms em média ($deafCount inícios, ${engineName()})"

    private var deafSum = 0L
    private var deafCount = 0
    private var bargeFails = 0
    @Volatile private var bargeInBroken = false

    // =====================================================================================================  portão do parcial

    /**
     * Decide se um texto PARCIAL já pode ser executado e com que atraso de estabilidade (ms), ou null para esperar o final.
     * Lista fechada: voltar; rolar; mídia; próximo/anterior; volume ±; brilho ±; zoom; lanterna; "de novo"; "para" quando há
     * tarefa rodando; número quando há rótulos na tela e o número não pode ser começo de outro ("sete" com 70+ rótulos espera).
     * Nunca: abrir app, tocar por nome, digitar, enviar, ligar, alternar conexões, valores exatos ("volume 50").
     */
    object PartialGate {
        private val STOP = Regex("""^(?:jarvis )?(?:para|pare|parar|cancela|cancelar|chega|stop)(?: tudo)?(?: jarvis)?$""")
        /** Parcial terminando nessas palavras ainda vai continuar ("volta a…", "desce até…", "vinte e…"). */
        private val DANGLING = Regex("""(?:^|\s)(?:a|o|as|os|pra|para|pro|de|do|da|dos|das|no|na|em|um|uma|mais|e|ate|com|que|pela|pelo|ao)$""")

        fun delayFor(partial: String, labels: Int, busy: Boolean): Long? {
            val n = CommandParser.norm(partial)
            if (n.isEmpty()) return null
            if (STOP.matches(n)) return if (busy) 250 else null     // parado: "para a música" precisa do final
            val words = n.split(' ').size
            if (words > 5 || DANGLING.containsMatchIn(n)) return null
            val c = CommandParser.parse(partial) ?: return null
            val ok = when (c) {
                is Cmd.Global -> c.action == "back"
                is Cmd.Media -> !(c.action == "play" && words == 1)   // "continua"/"toca" sozinhos são ambíguos
                is Cmd.Scroll, is Cmd.Next, is Cmd.Zoom, is Cmd.Torch, is Cmd.Again -> true
                is Cmd.Volume -> c.mode == "up" || c.mode == "down"
                is Cmd.Brightness -> c.mode == "up" || c.mode == "down"
                is Cmd.Number -> return numberDelay(c, labels, words)
                else -> false
            }
            if (!ok) return null
            // "aumenta o volume" costuma continuar ("em 20", "para 50"): espera mais antes de agir.
            if (openEnded(c)) return 700
            if (c is Cmd.Volume || c is Cmd.Brightness) return 500      // "em 20" ainda pode virar "em 25"
            return if (words == 1) 450 else 300
        }

        /** Volume/brilho sem número: a frase ainda pode trazer o quanto. */
        private fun openEnded(c: Cmd?) = (c is Cmd.Volume && (c.mode == "up" || c.mode == "down") && c.value <= 0) ||
                (c is Cmd.Brightness && (c.mode == "up" || c.mode == "down") && c.value <= 0)

        private val TAIL = Regex("""^(?:em|para|pra|ate|mais|menos)?\s*\d+(?:\s*(?:por cento|porcento|%))?$""")

        /**
         * [ran] já rodou no parcial e agora chegou [arrived] (a frase inteira ou só o resto dela): devolve a frase inteira se
         * o resto só completa o mesmo comando ("aumenta o volume" + "em 20"). null = não é continuação.
         */
        fun whole(ran: String, arrived: String): String? {
            val a = try { CommandParser.parse(ran) } catch (_: Exception) { null }
            if (!openEnded(a)) return null
            val n = CommandParser.norm(arrived)
            val all = when {
                n.startsWith("$ran ") -> n
                TAIL.matches(n) -> "$ran $n"
                else -> return null
            }
            val b = try { CommandParser.parse(all) } catch (_: Exception) { null } ?: return null
            val same = (a is Cmd.Volume && b is Cmd.Volume) || (a is Cmd.Brightness && b is Cmd.Brightness)
            return if (same && !openEnded(b)) all else null
        }

        private fun numberDelay(c: Cmd.Number, labels: Int, words: Int): Long? {
            if (labels <= 0 || c.long || c.n < 1 || c.n > labels) return null
            val n = c.n
            // Pode virar outro número se a frase continuar: "vinte" → "vinte e um", "sete" → "setenta", "dez" → "dezesseis".
            val extendable = (n in 20..90 && n % 10 == 0 && labels > n) || (n == 10 && labels >= 16) ||
                    (n == 7 && labels >= 70) || (n == 8 && labels >= 80) || (n == 9 && labels >= 90)
            if (extendable) return null
            return if (words == 1) 450 else 300
        }
    }

    companion object {
        /** Desliga sozinho depois de 5 minutos sem nenhum comando (economia de bateria). */
        const val IDLE_LIMIT_MS = 5 * 60_000L
        /** Duração mínima pedida para a sessão segmentada (depois dela, a sessão termina e recomeça). */
        const val SEGMENTED_SESSION_MS = 60_000L
        private const val SEGMENTED_MAX_MS = 5 * 60_000L
        /** Sessão segmentada que passou disto sem terminar é conferida (só o teste no emulador encurta). */
        @Volatile var renewMs = SEGMENTED_SESSION_MS + 30_000L
        /** Sem o "pode falar" do reconhecedor por este tempo, ele travou (o normal é menos de 1 s; frio, uns 2 a 3 s). */
        private const val READY_LIMIT_MS = 4_000L
        /** Com o microfone aberto e sem notícia nenhuma (no silêncio ele mesmo encerra em uns 5 s). */
        private const val QUIET_LIMIT_MS = 45_000L
        const val STUCK = "O reconhecimento de voz não respondeu"
        /** Erros que não têm a ver com o modo segmentado (até a v1.0.17 qualquer um deles o desligava até o app reiniciar). */
        private val OTHER_CAUSE = setOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS)
        private const val SEGMENT_STALL_MS = 2_500L
        private const val SEGMENT_SLOW_MS = 1_300L

        private val BARGE_STOP = Regex("""^(?:jarvis )?(?:para|pare|parar|chega|cancela|cancelar|silencio|stop|cala a boca|ja chega)(?: jarvis)?$""")

        /**
         * Pedido de parar durante a fala que não pode ser eco da própria voz: precisa ter ao menos uma palavra cujo radical
         * (4 primeiras letras) NÃO começa nenhuma palavra da frase que o Jarvis está dizendo. "para" não vale se a frase tem
         * "para"/"parada"; "chega" não vale com "chegou"; "Jarvis, para" vale (a menos que a frase diga "Jarvis").
         */
        fun bargeStop(heard: String, spokenNorm: String): Boolean {
            val n = CommandParser.norm(heard)
            if (!BARGE_STOP.matches(n)) return false
            val spoken = spokenNorm.split(' ')
            return n.split(' ').filter { it.length >= 2 }.any { w -> val st = w.take(4); spoken.none { it.startsWith(st) } }
        }

        // Aprendizado do processo (vale para as próximas sessões, até o app reiniciar).
        private const val LANG_UNKNOWN = 0
        private const val LANG_INSTALLED = 1
        private const val LANG_DOWNLOADING = 2
        private const val LANG_NOT_SUPPORTED = 3
        private const val LANG_UNCHECKED = 4          // não deu para conferir (API 31–32 ou erro): tenta e recua se falhar
        @Volatile private var onDeviceLang = LANG_UNKNOWN
        @Volatile private var onDeviceBroken = false
        @Volatile private var segmentedOk: Boolean? = null
        @Volatile private var preferOffline = true
        @Volatile private var lastProbeAt = 0L
        @Volatile private var segLatSum = 0L
        @Volatile private var segLatCount = 0
    }
}
