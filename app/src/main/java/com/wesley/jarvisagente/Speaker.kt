package com.wesley.jarvisagente

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Voz de resposta (TTS do próprio aparelho, funciona offline). */
class Speaker(ctx: Context) {
    private var ready = false
    private val latches = ConcurrentHashMap<String, CountDownLatch>()
    private var counter = 0

    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(ctx.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale("pt", "BR")
                tts.setSpeechRate(1.08f)
                ready = true
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { utteranceId?.let { latches.remove(it)?.countDown() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { utteranceId?.let { latches.remove(it)?.countDown() } }
            override fun onError(utteranceId: String?, errorCode: Int) { utteranceId?.let { latches.remove(it)?.countDown() } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { utteranceId?.let { latches.remove(it)?.countDown() } }
        })
    }

    /** Fala. Se wait=true, bloqueia (use só fora da thread principal) até terminar. */
    fun say(text: String, wait: Boolean = false) {
        if (!ready || text.isBlank()) return
        val id = "u" + (counter++)
        val latch = CountDownLatch(1)
        if (wait) latches[id] = latch
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, id)
        if (wait) latch.await((text.length * 120L).coerceIn(2000L, 40000L), TimeUnit.MILLISECONDS)
    }

    fun stop() { if (ready) tts.stop(); latches.values.forEach { it.countDown() }; latches.clear() }

    fun shutdown() { stop(); tts.shutdown() }
}
