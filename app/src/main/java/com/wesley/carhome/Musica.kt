package com.wesley.carhome

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import java.text.Normalizer
import java.util.Locale

/**
 * Comandos da música que está tocando (rádio, pen drive, Spotify...): próxima, anterior, pausar e
 * tocar, como as teclas do volante. Manda a tecla de mídia para o app que está tocando.
 * Frases curtas ("próxima música", "volta a música") são resolvidas aqui, sem esperar o Claude.
 */
object Musica {

    /** Ação ("proxima", "anterior", "pausar", "tocar") se a frase inteira for um desses pedidos. */
    fun parse(text: String): String? {
        val t = normalize(text)
        if (t.isEmpty() || t.split(' ').size > 6) return null
        return when {
            NEXT.matches(t) -> "proxima"
            PREVIOUS.matches(t) -> "anterior"
            PAUSE.matches(t) -> "pausar"
            PLAY.matches(t) -> "tocar"
            else -> null
        }
    }

    /** Manda a tecla e devolve a frase para falar. */
    fun run(ctx: Context, action: String): String {
        val (key, said) = when (action) {
            "proxima" -> KeyEvent.KEYCODE_MEDIA_NEXT to "Próxima música."
            "anterior" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Voltando a música."
            "pausar" -> KeyEvent.KEYCODE_MEDIA_PAUSE to "Música pausada."
            "tocar" -> KeyEvent.KEYCODE_MEDIA_PLAY to "Tocando."
            else -> return "Não entendi o que fazer com a música."
        }
        return try {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0))
            Registro.i("música", "tecla $action")
            said
        } catch (e: Exception) {
            Registro.w("música", "não consegui mandar a tecla $action: ${e.message}")
            "Não consegui mexer na música agora."
        }
    }

    private fun normalize(text: String): String {
        val noAccents = Normalizer.normalize(text.lowercase(Locale("pt", "BR")), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        return noAccents
            .replace(Regex("[.,!?;:]"), " ")
            .replace(Regex("\\bj?arvis\\b"), " ")
            .replace(Regex("\\b(por favor|ai|ae|ei|ok)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private const val WHAT = "(?:a |essa |esta |de )?(?:musica|faixa|cancao)"

    private val NEXT = Regex(
        "^(?:proxima(?: $WHAT)?|$WHAT seguinte|(?:pula|passa|avanca|pular|passar|avancar)(?: $WHAT)?|" +
            "(?:muda|troca|mudar|trocar) $WHAT|(?:coloca|poe|toca) a proxima(?: $WHAT)?)$"
    )
    private val PREVIOUS = Regex(
        "^(?:$WHAT anterior|anterior|(?:volta|voltar|retorna) (?:a |pra |para a )?(?:musica|faixa|cancao|anterior)(?: anterior)?|(?:coloca|poe|toca) a anterior)$"
    )
    private val PAUSE = Regex("^(?:pausa|pausar|pause)(?: $WHAT)?$|^(?:para|parar) $WHAT$")
    private val PLAY = Regex("^(?:(?:toca|tocar|continua|continuar|solta|despausa|play)(?: $WHAT)?|volta a tocar)$")
}
