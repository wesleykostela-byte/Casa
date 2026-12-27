package com.wesley.casanatv

/**
 * v18: o vídeo do vigia não pode ficar para trás do que a câmera manda. O ExoPlayer toca o vídeo RTSP no ritmo do relógio da
 * TV e guarda sem limite o que chega a mais: se a câmera manda um pouco mais depressa do que as marcas de tempo dela dizem, a
 * sobra só cresce (em 27/12/2026 o site mostrava como "agora" uma imagem de 25 minutos antes). Aqui se decide, pelo tamanho
 * da sobra, a velocidade que a gasta (sem perder imagem) e quando não resta senão reabrir o vídeo.
 */
object Ritmo {
    /** Abaixo disto o vídeo está em dia: velocidade normal. */
    const val EM_DIA_MS = 1_200L
    /** Acima disto acelera (entre os dois, fica como está: não troca de velocidade a todo instante). */
    const val ACELERA_MS = 1_500L
    /** Acelerar não joga nada fora: o vigia vê tudo o que chegou, só que mais depressa. */
    const val MAXIMA = 3f
    /**
     * Reabrir o vídeo joga fora o que chegou e ainda não foi mostrado: só como último recurso, quando acelerar não deu conta
     * (um atraso destes só existe se o aparelho não consegue passar o vídeo mais depressa do que ele chega).
     */
    const val REABRIR_MS = 120_000L
    /** A partir daqui a imagem não é mais "de agora" (o site avisa e a tela do portão não confia nela). */
    const val ATRASADA_MS = 10_000L

    /** A velocidade para uma sobra de [atrasoMs], estando em [atual]: 1 em dia, até 3 com 7 s ou mais (de 0,05 em 0,05). */
    fun velocidade(atrasoMs: Long, atual: Float): Float = when {
        atrasoMs < EM_DIA_MS -> 1f
        atrasoMs <= ACELERA_MS -> atual
        else -> Math.round((1f + (atrasoMs - 1_000L) / 3_000f).coerceAtMost(MAXIMA) * 20f) / 20f
    }

    /** No meio de um movimento só reabre com um atraso bem maior: ali o que está na fila é justamente o que interessa ver. */
    fun reabrir(atrasoMs: Long, emMovimento: Boolean): Boolean = atrasoMs > (if (emMovimento) REABRIR_MS * 4 else REABRIR_MS)
}
