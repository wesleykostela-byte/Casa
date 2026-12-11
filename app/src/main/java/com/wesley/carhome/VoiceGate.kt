package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlin.math.sqrt

/**
 * Filtro de voz: ouve o microfone e avisa quando você começa a falar.
 *
 * - O microfone abre em modo de chamada, com cancelamento de eco e filtro de ruído do Android
 *   (quando a central oferece), para não confundir a voz do próprio carro com a sua.
 * - Mede o ruído de fundo do carro e só considera "voz" o som que passa algumas vezes desse ruído
 *   e dura um tempo mínimo. Quanto maior a sensibilidade, menos é preciso.
 * - Enquanto o carro fala (`echoGuard`), o limite sobe, para o eco não disparar.
 */
class VoiceGate(private val ctx: Context) {

    /** Limites de cada nível de sensibilidade. */
    data class Level(val name: String, val multiplier: Float, val minSpeechMs: Int, val minRms: Float)

    @Volatile private var running = false
    private var thread: Thread? = null

    /**
     * Começa a ouvir. `onSpeech` é chamado uma vez, fora da thread da tela, quando detectar voz.
     * Para sozinho depois de disparar.
     */
    @SuppressLint("MissingPermission")
    fun start(echoGuard: Boolean, onSpeech: () -> Unit) {
        stop()
        running = true
        val cfg = Config(ctx)
        val level = level(cfg.sensitivity)
        thread = Thread {
            var rec: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var maxRms = 0f
            var floor = cfg.noiseFloor.coerceIn(0.001f, 0.2f)
            var fired = false
            try {
                rec = open()
                if (rec == null) { cfg.lastGate = "não consegui abrir o microfone para o filtro de voz"; return@Thread }
                val session = rec.audioSessionId
                aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.apply { enabled = true } else null } catch (e: Throwable) { null }
                ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.apply { enabled = true } else null } catch (e: Throwable) { null }
                rec.startRecording()
                val frame = ShortArray(FRAME)
                var elapsed = 0
                var voiced = 0
                var gap = 0
                val guard = if (echoGuard) 1.7f else 1f
                while (running) {
                    val n = rec.read(frame, 0, FRAME)
                    if (n <= 0) break
                    val rms = rms(frame, n)
                    elapsed += FRAME_MS
                    if (rms > maxRms) maxRms = rms
                    // os primeiros 400 ms só servem para medir o ruído (e passar o começo do eco)
                    if (elapsed <= 400) { floor = floor * 0.8f + rms * 0.2f; continue }
                    val limit = maxOf(floor * level.multiplier * guard, level.minRms)
                    if (rms > limit) {
                        voiced += FRAME_MS
                        gap = 0
                        if (voiced >= level.minSpeechMs) { fired = true; break }
                    } else {
                        // tolera pausas curtinhas no meio da palavra
                        gap += FRAME_MS
                        if (gap > 120) voiced = 0
                        // o ruído de fundo vai se ajustando devagar quando não há voz
                        floor = floor * 0.97f + rms * 0.03f
                    }
                }
                if (!echoGuard) cfg.noiseFloor = floor
                cfg.lastGate = "ruído %.4f, limite %.4f, voz máx %.4f, eco %s, filtro %s, sensibilidade %s%s".format(
                    floor, maxOf(floor * level.multiplier * guard, level.minRms), maxRms,
                    if (aec != null) "sim" else "não", if (ns != null) "sim" else "não", level.name,
                    if (fired) " · disparou" else ""
                )
            } catch (e: Throwable) {
                cfg.lastGate = "filtro de voz falhou: ${e.message}"
            } finally {
                try { rec?.stop() } catch (e: Exception) { }
                try { aec?.release(); ns?.release(); rec?.release() } catch (e: Exception) { }
                running = false
            }
            if (fired) onSpeech()
        }.apply { name = "filtro-de-voz"; start() }
    }

    fun stop() {
        running = false
        thread?.let { t -> if (t !== Thread.currentThread()) try { t.join(600) } catch (e: Exception) { } }
        thread = null
    }

    /**
     * Calibração: mede `quietSeconds` de silêncio e depois `speakSeconds` com você falando.
     * Chama `progress` com o que está acontecendo e devolve um resumo com a sensibilidade sugerida.
     */
    @SuppressLint("MissingPermission")
    fun calibrate(quietSeconds: Int, speakSeconds: Int, progress: (String) -> Unit): String {
        val rec = open() ?: return "Não consegui abrir o microfone."
        val session = rec.audioSessionId
        val aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.apply { enabled = true } else null } catch (e: Throwable) { null }
        val ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.apply { enabled = true } else null } catch (e: Throwable) { null }
        try {
            rec.startRecording()
            val frame = ShortArray(FRAME)
            val quiet = mutableListOf<Float>()
            val speech = mutableListOf<Float>()
            progress("Fique em silêncio por $quietSeconds segundos...")
            var ms = 0
            while (ms < quietSeconds * 1000) {
                val n = rec.read(frame, 0, FRAME); if (n <= 0) break
                if (ms > 300) quiet.add(rms(frame, n))
                ms += FRAME_MS
            }
            progress("Agora fale normalmente por $speakSeconds segundos (ex.: \"me leva para casa\")...")
            ms = 0
            while (ms < speakSeconds * 1000) {
                val n = rec.read(frame, 0, FRAME); if (n <= 0) break
                speech.add(rms(frame, n))
                ms += FRAME_MS
            }
            if (quiet.isEmpty() || speech.isEmpty()) return "O microfone não entregou áudio."
            quiet.sort(); speech.sort()
            val noise = quiet[quiet.size / 2]
            val voice = speech[(speech.size * 0.85).toInt().coerceAtMost(speech.size - 1)]
            val ratio = if (noise > 0f) voice / noise else 99f
            val suggested = when {
                ratio >= 8f -> "baixa"
                ratio >= 5f -> "media"
                ratio >= 3f -> "alta"
                else -> "maxima"
            }
            val cfg = Config(ctx)
            cfg.noiseFloor = noise.coerceAtLeast(0.001f)
            cfg.sensitivity = suggested
            cfg.lastGate = "calibrado: ruído %.4f, voz %.4f (%.1fx)".format(noise, voice, ratio)
            return "Ruído do carro: %.4f\nSua voz: %.4f (%.1f vezes o ruído)\nCancelamento de eco: %s · filtro de ruído: %s\n\nSensibilidade ajustada para: %s".format(
                noise, voice, ratio, if (aec != null) "sim" else "não", if (ns != null) "sim" else "não", level(suggested).name
            ) + if (ratio < 2f) "\n\nAtenção: sua voz ficou muito perto do ruído. Fale mais perto do microfone ou desligue o ar no máximo para testar." else ""
        } finally {
            try { rec.stop() } catch (e: Exception) { }
            try { aec?.release(); ns?.release(); rec.release() } catch (e: Exception) { }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val size = maxOf(if (min > 0) min else 0, RATE / 2)
        for (source in listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val r = try { AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size) } catch (e: Throwable) { null }
            if (r != null && r.state == AudioRecord.STATE_INITIALIZED) return r
            try { r?.release() } catch (e: Exception) { }
        }
        return null
    }

    private fun rms(frame: ShortArray, n: Int): Float {
        var sum = 0.0
        for (i in 0 until n) { val v = frame[i] / 32768.0; sum += v * v }
        return sqrt(sum / n).toFloat()
    }

    companion object {
        private const val RATE = 16000
        private const val FRAME_MS = 20
        private const val FRAME = RATE * FRAME_MS / 1000

        val LEVELS = listOf(
            "baixa" to "Baixa (só voz alta e clara)",
            "media" to "Média",
            "alta" to "Alta (padrão)",
            "maxima" to "Máxima (pode disparar com ruído)",
        )

        fun level(key: String): Level = when (key) {
            "baixa" -> Level("Baixa", 4.0f, 600, 0.020f)
            "media" -> Level("Média", 3.0f, 450, 0.012f)
            "maxima" -> Level("Máxima", 1.6f, 250, 0.005f)
            else -> Level("Alta", 2.2f, 350, 0.008f)
        }
    }
}
