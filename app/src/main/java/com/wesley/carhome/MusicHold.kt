package com.wesley.carhome

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * v118 (auditoria COD-11, que ficou pela metade): a música enquanto o Jarvis ouve e responde, num lugar só, para a tela
 * principal e a janelinha (a correção da v114 tinha sido copiada quase linha a linha). Conforme Configurações > Voz: com
 * "baixar" (o padrão) ela fica baixinha, como quando o Waze fala (a BYD só abaixa com som de navegação tocando: toca um
 * som de navegação mudo, veja [MusicDip]); com "pausar", para e volta no fim. [tag] vai para o registro.
 */
class MusicHold(private val ctx: Context, private val tag: String, private val what: String) {
    private var focus: AudioFocusRequest? = null

    val held: Boolean get() = focus != null

    fun hold() {
        if (focus != null) return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val snd = LocalTts.sound(ctx)
            val duck = snd.focusGain == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            val req = AudioFocusRequest.Builder(snd.focusGain)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(snd.usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                // se outro app (por exemplo o reconhecimento de voz) tomar o som, fica no registro
                .setOnAudioFocusChangeListener { change -> Registro.i(tag, "som: a vez mudou ($change)") }
                .build()
            val r = am.requestAudioFocus(req)
            focus = req
            val dip = when {
                !duck -> null
                snd.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> MusicDip.start(tag)
                else -> "a voz não sai como navegação (Configurações > Voz), então a central não abaixa a música enquanto ouve"
            }
            Registro.i(
                tag,
                "música ${if (duck) "abaixada" else "pausada"} $what; foco " +
                    (if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "concedido" else "negado ($r)") +
                    (dip?.let { "; $it" } ?: ""),
            )
        } catch (e: Throwable) {
            Falhas.anota("$tag: pausar a música", e)
        }
    }

    fun release() {
        if (MusicDip.stop(tag)) Registro.i(tag, "som de navegação mudo parado: a música volta")
        val f = focus ?: return
        focus = null
        try { (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(f) } catch (e: Throwable) { }
    }
}
