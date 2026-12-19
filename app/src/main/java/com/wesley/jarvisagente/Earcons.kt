package com.wesley.jarvisagente

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * Sons curtos de confirmação (proposta da auditoria a5; ainda não testado em aparelho).
 *
 * Sons curtos de confirmação para usar SEM olhar a tela (carro, mãos ocupadas):
 *   ok()    → 2 notas subindo (comando entendido e feito)       ~90 ms
 *   fail()  → 1 nota grave (não entendi / não achei)            ~140 ms
 *   ask()   → 2 notas iguais (estou esperando sua confirmação)  ~160 ms
 * Usa USAGE_ASSISTANCE_ACCESSIBILITY (volume de acessibilidade), que o VoiceSession.muteBeep() NÃO silencia
 * (ele silencia NOTIFICATION, SYSTEM e, sem música, MUSIC). Vibração opcional precisa de
 * <uses-permission android:name="android.permission.VIBRATE"/> no manifesto.
 * Ligar/desligar por preferência ("Sons de confirmação"); padrão sugerido: desligado no tablet, ligado no carro.
 */
class Earcons(ctx: Context) {
    private val rate = 22050
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val vib: Vibrator? = try { ctx.getSystemService(Vibrator::class.java) } catch (_: Exception) { null }

    private val okTone = build(listOf(880.0 to 40, 1320.0 to 50))
    private val failTone = build(listOf(220.0 to 140))
    private val askTone = build(listOf(660.0 to 60, 0.0 to 40, 660.0 to 60))

    /** Gera as notas (seno com rampa de 4 ms para não estalar) num AudioTrack estático. */
    private fun build(notes: List<Pair<Double, Int>>, volume: Double = 0.22): AudioTrack? = try {
        val total = notes.sumOf { it.second } * rate / 1000
        val pcm = ShortArray(total)
        var pos = 0
        val ramp = rate * 4 / 1000
        for ((freq, ms) in notes) {
            val n = ms * rate / 1000
            for (i in 0 until n) {
                val env = minOf(1.0, i / ramp.toDouble(), (n - 1 - i) / ramp.toDouble()).coerceAtLeast(0.0)
                val v = if (freq <= 0.0) 0.0 else Math.sin(2 * Math.PI * freq * i / rate) * volume * env
                pcm[pos++] = (v * Short.MAX_VALUE).toInt().toShort()
            }
        }
        AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(total * 2)
            .build().also { it.write(pcm, 0, total) }
    } catch (_: Exception) { null }

    private fun play(t: AudioTrack?) {
        t ?: return
        try { t.stop(); t.reloadStaticData(); t.play() } catch (_: Exception) {}
    }

    fun ok() = play(okTone)
    fun fail() = play(failTone)
    fun ask() = play(askTone)

    /** Toque curto no motor de vibração (não vaza para o microfone como o som). */
    fun tick() {
        try { vib?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)) } catch (_: Exception) {}
    }

    fun release() { listOf(okTone, failTone, askTone).forEach { try { it?.release() } catch (_: Exception) {} } }
}
