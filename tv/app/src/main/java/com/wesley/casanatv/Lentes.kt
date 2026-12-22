package com.wesley.casanatv

import kotlin.math.abs
import kotlin.math.min

/**
 * v12: onde cada lente da câmera aparece na TV (só contas, sem Android: os testes rodam no computador).
 *
 * A câmera da garagem tem duas lentes e manda as duas imagens numa só, uma em cima da outra: a de cima é a garagem, a de
 * baixo é a que gira (a rua). Esticada na tela larga, a imagem saía achatada. Aqui cada lente fica na proporção certa dela.
 */
object Lentes {
    enum class Modo(val chave: String) {
        /** A garagem na tela toda e a rua numa janelinha. */
        GARAGEM("garagem"),
        /** A rua na tela toda e a garagem numa janelinha. */
        RUA("rua"),
        /** As duas do mesmo tamanho, uma ao lado da outra. */
        LADO("lado");

        /** O próximo (1) ou o anterior (-1), dando a volta. */
        fun outro(passo: Int): Modo = values()[(ordinal + passo + values().size) % values().size]

        companion object {
            fun de(chave: String): Modo = values().firstOrNull { it.chave == chave } ?: GARAGEM
        }
    }

    /**
     * Um pedaço do vídeo num retângulo da tela: [x], [y], [l] e [a] em pontos, a partir do canto de cima; [v0] a [v1] é a
     * faixa do vídeo, de cima (0) para baixo (1).
     */
    class Quadro(val x: Float, val y: Float, val l: Float, val a: Float, val v0: Float, val v1: Float, val janelinha: Boolean = false)

    /** Mais alta do que uma imagem comum = duas lentes empilhadas (a da garagem tem 640x720 na leve). */
    fun duas(proporcao: Float): Boolean = proporcao in 0.3f..1.2f

    /**
     * [proporcao] = largura / altura do vídeo inteiro; [l] x [a] = a tela; [margem] = a folga dos lados; [topo] e [rodape] = o
     * que a etiqueta de cima e a barra de baixo ocupam (a janelinha fica logo acima da barra).
     */
    fun arranjo(modo: Modo, proporcao: Float, l: Float, a: Float, margem: Float, topo: Float, rodape: Float): List<Quadro> {
        if (l <= 0f || a <= 0f) return emptyList()
        // uma lente só: a imagem inteira, sem esticar
        if (!duas(proporcao)) return listOf(caber(l, a, proporcao, 0f, 1f))
        val lente = proporcao * 2f
        if (modo == Modo.LADO) {
            val livre = (a - topo - rodape).coerceAtLeast(a * 0.3f)
            val altura = min((l - margem * 3) / 2f / lente, livre)
            val largura = altura * lente
            val x = (l - largura * 2 - margem) / 2f
            val y = topo + (livre - altura) / 2f
            return listOf(
                Quadro(x, y, largura, altura, V0[0], V1[0]),
                Quadro(x + largura + margem, y, largura, altura, V0[1], V1[1]),
            )
        }
        val grande = if (modo == Modo.GARAGEM) 0 else 1
        val pequena = 1 - grande
        val lp = l * JANELINHA
        val ap = lp / lente
        return listOf(
            caber(l, a, lente, V0[grande], V1[grande]),
            Quadro(margem, a - rodape - ap, lp, ap, V0[pequena], V1[pequena], janelinha = true),
        )
    }

    /** A maior imagem na proporção [p] que cabe na tela, no meio; quase igual à tela, ocupa tudo (sem uma faixinha preta). */
    private fun caber(l: Float, a: Float, p: Float, v0: Float, v1: Float): Quadro {
        val tela = l / a
        if (abs(p / tela - 1f) < 0.03f) return Quadro(0f, 0f, l, a, v0, v1)
        val largura = if (tela > p) a * p else l
        val altura = if (tela > p) a else l / p
        return Quadro((l - largura) / 2f, (a - altura) / 2f, largura, altura, v0, v1)
    }

    /** A janelinha tem 26% da largura da tela: na garagem, ela não encosta na moto. */
    private const val JANELINHA = 0.26f
    /** Uma linha a menos de cada lado da divisa, para uma lente não aparecer na borda da outra. */
    private const val DIVISA = 0.0015f
    private val V0 = floatArrayOf(0f, 0.5f + DIVISA)
    private val V1 = floatArrayOf(0.5f - DIVISA, 1f)
}
