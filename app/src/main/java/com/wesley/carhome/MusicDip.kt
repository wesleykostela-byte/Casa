package com.wesley.carhome

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * "Baixar a música" enquanto a janelinha está aberta (ouvindo, pensando e falando).
 *
 * Na BYD, quem abaixa a música é a própria central, e só enquanto um som de navegação está tocando de verdade: é
 * assim que a música abaixa quando o Jarvis fala (a voz sai como navegação, igual ao Waze). Só pedir a vez no som
 * com "pode abaixar" não basta: da v50 à v53, enquanto a janelinha ouvia, a música continuava no mesmo volume.
 *
 * Então, enquanto a janelinha está aberta, toca um som de navegação mudo (só silêncio, em laço). Para a central, a
 * navegação está falando, e ela segura a música baixa do mesmo jeito que faz quando o Jarvis fala. Quando a janelinha
 * fecha, o som para e a música volta sozinha (não mexe no volume do carro).
 */
object MusicDip {

    private const val RATE = 16_000

    private val lock = Any()
    @Volatile private var track: AudioTrack? = null

    /** Quem pediu a música baixa (a janelinha, a tela principal): o som mudo só para quando todos soltam. */
    private val holders = mutableSetOf<String>()

    /** true enquanto o som mudo está tocando. */
    val active: Boolean get() = track != null

    /** O som que a central trata como navegação (o mesmo da voz do Jarvis no canal "Navegação"). */
    private fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun format(): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(RATE)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()

    /**
     * [who] quer a música baixa: começa o som mudo. Devolve uma frase para o registro. Se já estava tocando, só
     * anota quem pediu. Primeiro tenta meio segundo de silêncio repetido sem fim (não gasta nada); se a central não
     * aceitar, escreve silêncio sem parar numa linha à parte.
     */
    fun start(who: String): String {
        synchronized(lock) {
            holders.add(who)
            if (track != null) return "som de navegação mudo já estava tocando"
            val looped = try { loopTrack() } catch (e: Throwable) { null }
            if (looped != null) {
                track = looped
                return "som de navegação mudo tocando (em laço), para a central abaixar a música"
            }
            return try {
                val t = streamTrack()
                track = t
                Thread({ feed(t) }, "musica-baixa").apply { isDaemon = true }.start()
                "som de navegação mudo tocando (em fluxo), para a central abaixar a música"
            } catch (e: Throwable) {
                track = null
                "não consegui tocar o som de navegação mudo (${e.message}); a música fica como está"
            }
        }
    }

    /** [who] não precisa mais da música baixa. Se ninguém mais precisa, para o som mudo e a música volta. */
    fun stop(who: String): Boolean {
        synchronized(lock) {
            if (!holders.remove(who) || holders.isNotEmpty()) return false
            val t = track ?: return false
            track = null
            try { t.pause() } catch (e: Throwable) { }
            try { t.flush() } catch (e: Throwable) { }
            try { t.stop() } catch (e: Throwable) { }
            try { t.release() } catch (e: Throwable) { }
            return true
        }
    }

    private fun loopTrack(): AudioTrack? {
        val frames = RATE / 2
        val t = AudioTrack.Builder()
            .setAudioAttributes(attributes())
            .setAudioFormat(format())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(frames * 2)
            .build()
        try {
            val ok = t.state == AudioTrack.STATE_INITIALIZED || t.state == AudioTrack.STATE_NO_STATIC_DATA
            if (ok && t.write(ShortArray(frames), 0, frames) == frames &&
                t.setLoopPoints(0, frames, -1) == AudioTrack.SUCCESS
            ) {
                t.play()
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) return t
            }
        } catch (e: Throwable) { }
        try { t.release() } catch (e: Throwable) { }
        return null
    }

    private fun streamTrack(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(attributes())
            .setAudioFormat(format())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, RATE / 5 * 2))
            .build()
        t.play()
        return t
    }

    /** Escreve silêncio enquanto este som for o atual (a escrita espera a vez, então não gira à toa). */
    private fun feed(t: AudioTrack) {
        val zeros = ShortArray(RATE / 50)
        while (track === t) {
            val n = try { t.write(zeros, 0, zeros.size) } catch (e: Throwable) { -1 }
            if (n < 0) break
            if (n == 0) try { Thread.sleep(20) } catch (e: InterruptedException) { break }
        }
    }
}
