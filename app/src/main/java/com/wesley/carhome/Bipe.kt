package com.wesley.carhome

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * O bipe curto de "entendi" (v70): duas notas subindo, uns 130 ms, no mesmo canal e volume da voz. Toca quando o
 * reconhecimento devolveu a frase e o pedido seguiu, para saber que foi ouvido antes de a resposta chegar
 * (a resposta do Claude leva de 1 a 4 s). Liga e desliga em Configurações > Voz.
 *
 * v127: o bipe do microfone ([micOpen]), uma nota só, quando ele abre: dirigindo, dá para saber sem olhar a tela que já pode
 * falar. Vem desligado: o microfone já está aberto e ouve o próprio bipe, e só no carro dá para saber se isso atrapalha.
 */
object Bipe {
    private const val RATE = 22050

    /** As amostras (16 bits): 660 Hz e depois 990 Hz, cada nota com entrada e saída suaves (sem estalo). */
    internal fun samples(gain: Float = 0.22f): ShortArray = tone(listOf(660.0 to 0.055, 990.0 to 0.075), gain)

    /** v127: a nota do microfone aberto: 880 Hz por 60 ms, mais baixa que o "entendi". */
    internal fun micSamples(gain: Float = 0.14f): ShortArray = tone(listOf(880.0 to 0.06), gain)

    private fun tone(notes: List<Pair<Double, Double>>, gain: Float): ShortArray {
        val fade = (0.008 * RATE).toInt()
        val out = ShortArray(notes.sumOf { (it.second * RATE).toInt() })
        var i = 0
        for ((hz, sec) in notes) {
            val n = (sec * RATE).toInt()
            for (k in 0 until n) {
                val env = minOf(1.0, k / fade.toDouble(), (n - 1 - k) / fade.toDouble()).coerceAtLeast(0.0)
                val v = kotlin.math.sin(2 * Math.PI * hz * k / RATE) * env * gain
                out[i++] = (v * Short.MAX_VALUE).toInt().coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        return out
    }

    /** Toca o bipe de "entendi" se estiver ligado em Configurações. Não espera: volta na hora. */
    fun heard(ctx: Context) {
        val app = ctx.applicationContext
        if (Config(app).beepOnHeard) play(app) { gain -> samples((0.22f * gain).coerceAtMost(0.6f)) }
    }

    /** v127: toca o bipe do microfone aberto se estiver ligado em Configurações. Não espera: volta na hora. */
    fun micOpen(ctx: Context) {
        val app = ctx.applicationContext
        if (Config(app).beepOnMic) play(app) { gain -> micSamples((0.14f * gain).coerceAtMost(0.4f)) }
    }

    private fun play(app: Context, make: (gain: Float) -> ShortArray) {
        Thread({
            var track: AudioTrack? = null
            try {
                val snd = LocalTts.sound(app)
                val pcm = make(snd.gain)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(snd.usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / RATE + 150L)
            } catch (e: Throwable) {
            } finally {
                try { track?.release() } catch (e: Throwable) { }
            }
        }, "bipe").start()
    }
}
