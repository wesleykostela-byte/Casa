package com.wesley.jarvisagente

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Escuta contínua: reinicia o reconhecimento sozinha depois de cada frase,
 * para você emendar comandos sem tocar em nada (igual ao vídeo).
 * Pausa enquanto o Jarvis fala, para não ouvir a própria voz.
 */
class VoiceSession(private val ctx: Context, private val cb: Callbacks) {

    interface Callbacks {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onIdleTimeout()
        fun onFatal(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var rec: SpeechRecognizer? = null
    @Volatile var active = false
        private set
    @Volatile private var paused = false
    private var listening = false
    private var hardErrors = 0
    private var lastSpeechAt = 0L
    private var mutedStreams = emptyList<Int>()

    fun start() = main.post {
        if (active) return@post
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            cb.onFatal("Reconhecimento de voz indisponível neste aparelho."); return@post
        }
        active = true; paused = false; hardErrors = 0
        lastSpeechAt = System.currentTimeMillis()
        create()
        listen()
    }

    fun stop() = main.post {
        active = false; paused = false; listening = false
        unmuteBeep()
        try { rec?.cancel(); rec?.destroy() } catch (_: Exception) {}
        rec = null
    }

    /** Para de ouvir (ex.: enquanto fala). */
    fun pause() = main.post {
        paused = true
        if (listening) { try { rec?.cancel() } catch (_: Exception) {}; listening = false }
    }

    fun resume() = main.post {
        paused = false
        if (active) main.postDelayed({ listen() }, 150)
    }

    /** Marca atividade (comando em execução) para não desligar por inatividade. */
    fun touch() { lastSpeechAt = System.currentTimeMillis() }

    private fun create() {
        try { rec?.destroy() } catch (_: Exception) {}
        rec = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
    }

    private val intent: Intent
        get() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

    private fun listen() {
        if (!active || paused || listening) return
        if (System.currentTimeMillis() - lastSpeechAt > IDLE_LIMIT_MS) {
            cb.onIdleTimeout(); return
        }
        val r = rec ?: run { create(); rec } ?: return
        muteBeep()
        listening = true
        try { r.startListening(intent) } catch (_: Exception) { listening = false; restart(500, recreate = true) }
        main.postDelayed({ unmuteBeep() }, 600)
    }

    private fun restart(delay: Long, recreate: Boolean = false) {
        main.postDelayed({
            if (!active) return@postDelayed
            if (recreate) create()
            listen()
        }, delay)
    }

    /** Silencia o "bip" do reconhecedor a cada reinício (não mexe se houver música tocando). */
    private fun muteBeep() {
        if (mutedStreams.isNotEmpty()) return
        val streams = mutableListOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)
        if (!am.isMusicActive) streams.add(AudioManager.STREAM_MUSIC)
        val done = ArrayList<Int>()
        for (s in streams) {
            try { am.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, 0); done.add(s) } catch (_: Exception) {}
        }
        mutedStreams = done
    }

    private fun unmuteBeep() {
        for (s in mutedStreams) {
            try { am.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        }
        mutedStreams = emptyList()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let { cb.onPartial(it) }
        }

        override fun onResults(results: Bundle?) {
            listening = false
            hardErrors = 0
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (t.length >= 2) {
                lastSpeechAt = System.currentTimeMillis()
                cb.onFinal(t)
            }
            restart(80)
        }

        override fun onError(error: Int) {
            listening = false
            if (!active || paused) return
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                JLog.e("VOZ", "Erro do reconhecedor: $error")
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restart(60)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> restart(400, recreate = true)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    cb.onFatal("Sem permissão de microfone. Libere no app Jarvis Agente.")
                else -> {
                    hardErrors++
                    if (hardErrors >= 8) cb.onFatal("A voz falhou várias vezes (erro $error). Toque na bolha para tentar de novo.")
                    else restart(if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) 1200 else 500, recreate = true)
                }
            }
        }
    }

    companion object {
        /** Desliga sozinho depois de 5 minutos sem nenhum comando (economia de bateria). */
        const val IDLE_LIMIT_MS = 5 * 60_000L
    }
}
