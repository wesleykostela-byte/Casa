package com.wesley.jarvisagente

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Voz de resposta (TTS do próprio aparelho, funciona offline).
 *
 * - Fala como "assistente" (USAGE_ASSISTANT/CONTENT_TYPE_SPEECH: mesmo volume de mídia de antes) e pede foco de áudio
 *   TRANSIENT_MAY_DUCK só enquanto fala: a música do usuário abaixa um pouco e volta sozinha (antes tocava por cima).
 * - [isSpeaking] diz se há fala em curso ou na fila (para o toque na bolha e o "para" interromperem a fala).
 * - [stop] corta a fala na hora e solta quem está esperando em [say] com wait=true.
 */
class Speaker(ctx: Context) {
    @Volatile private var ready = false
    private val latches = ConcurrentHashMap<String, CountDownLatch>()
    private val counter = AtomicInteger(0)
    private val pending = AtomicInteger(0)
    private val am = ctx.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener { }      // perder o foco não cala o Jarvis (o reconhecedor também pede foco)
        .build()
    @Volatile private var hasFocus = false

    /** Avisado (em qualquer thread) quando começa a falar (true) e quando a fila esvazia (false). */
    @Volatile var onSpeaking: ((Boolean) -> Unit)? = null

    val isSpeaking: Boolean get() = pending.get() > 0

    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = try { tts.setLanguage(Locale("pt", "BR")) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)
                    JLog.e("VOZ", "Voz pt-BR não instalada no mecanismo de fala (código $r): a resposta pode sair com sotaque errado")
                tts.setSpeechRate(1.08f)
                try { tts.setAudioAttributes(attrs) } catch (_: Exception) {}
                ready = true
            } else JLog.e("VOZ", "Mecanismo de fala (TTS) não iniciou: $status")
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finished(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId)
        })
    }

    private fun finished(id: String?) {
        id?.let { latches.remove(it)?.countDown() }
        while (true) {                       // nunca fica negativo (o onStop pode chegar depois de um stop())
            val c = pending.get()
            if (c <= 0) return
            if (pending.compareAndSet(c, c - 1)) {
                if (c == 1) { releaseFocus(); onSpeaking?.invoke(false) }
                return
            }
        }
    }

    /** Fala. Se wait=true, bloqueia (use só fora da thread principal) até terminar ou até [stop]. */
    fun say(text: String, wait: Boolean = false) {
        if (!ready || text.isBlank()) return
        val parts = split(text)
        var lastLatch: CountDownLatch? = null
        for ((i, part) in parts.withIndex()) {
            val id = "u" + counter.incrementAndGet()
            val latch = if (wait && i == parts.lastIndex) CountDownLatch(1).also { latches[id] = it; lastLatch = it } else null
            if (pending.getAndIncrement() == 0) { takeFocus(); onSpeaking?.invoke(true) }
            val r = try { tts.speak(part, TextToSpeech.QUEUE_ADD, null, id) } catch (_: Exception) { TextToSpeech.ERROR }
            if (r != TextToSpeech.SUCCESS) { latch?.let { latches.remove(id) }; finished(null); lastLatch = null }
        }
        lastLatch?.await((text.length * 120L).coerceIn(2000L, 60000L), TimeUnit.MILLISECONDS)
    }

    /** Corta a fala na hora e solta quem espera. */
    fun stop() {
        if (ready) try { tts.stop() } catch (_: Exception) {}
        latches.values.forEach { it.countDown() }; latches.clear()
        if (pending.getAndSet(0) > 0) onSpeaking?.invoke(false)
        releaseFocus()
    }

    fun shutdown() { stop(); try { tts.shutdown() } catch (_: Exception) {} }

    private fun takeFocus() {
        if (hasFocus) return
        hasFocus = try { am.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED } catch (_: Exception) { false }
    }

    private fun releaseFocus() {
        if (!hasFocus) return
        hasFocus = false
        try { am.abandonAudioFocusRequest(focus) } catch (_: Exception) {}
    }

    /** O TTS aceita no máximo getMaxSpeechInputLength() (4.000) caracteres por fala: quebra em frases. */
    private fun split(text: String): List<String> {
        val max = try { TextToSpeech.getMaxSpeechInputLength() - 100 } catch (_: Exception) { 3900 }
        if (text.length <= max) return listOf(text)
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > max) {
            val cut = rest.lastIndexOfAny(charArrayOf('.', '!', '?', ';', '\n'), max).takeIf { it > max / 2 } ?: max
            out.add(rest.substring(0, cut + 1)); rest = rest.substring(cut + 1)
        }
        if (rest.isNotBlank()) out.add(rest)
        return out
    }
}
