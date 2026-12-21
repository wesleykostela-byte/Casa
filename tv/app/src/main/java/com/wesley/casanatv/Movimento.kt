package com.wesley.casanatv

import kotlin.math.abs
import kotlin.math.max

/**
 * v6: o detector de movimento do vigia da câmera (sem nada do Android: os testes rodam no computador).
 *
 * Recebe a imagem pequena em tons de cinza (128x72), compara com o "fundo" (a média das últimas imagens) e conta os blocos
 * de 8x8 que mudaram. Movimento = pelo menos [minBlocos] blocos mudados em 2 imagens seguidas.
 * - Ruído (a imagem granulada de noite): o limiar sobe junto com a diferença média da imagem toda.
 * - Mudança de luz (o infravermelho ligando, um farol): quase a imagem toda muda de uma vez. Não conta como movimento e o
 *   fundo se ajusta depressa.
 * - O relógio da câmera e o que mexe o tempo todo (folhas, uma luz piscando): a faixa de cima (onde fica a data e a hora)
 *   não conta, e um bloco que muda quase sempre fica "mascarado" até sossegar.
 * - Quem para na frente da câmera vira fundo em menos de um minuto (não fica gerando um evento atrás do outro).
 */
class Movimento(
    val largura: Int = 128,
    val altura: Int = 72,
    private val bloco: Int = 8,
    /** Quantos blocos mudados contam como movimento (são 144 blocos; a faixa de cima não conta). */
    var minBlocos: Int = 2,
    /** As linhas de cima ignoradas (a data e a hora da câmera). */
    private val faixaTopo: Int = 7,
    /** Imagens de aprendizado antes de avisar (o fundo e a máscara se ajustando). */
    private val aquecimento: Int = 30,
) {
    class Resultado(
        val movimento: Boolean,
        /** Quantos blocos mudaram (a "nota" da imagem: mais blocos = mais coisa acontecendo). */
        val blocos: Int,
        /** A parte da imagem que mudou (0 a 1). */
        val fracao: Float,
        /** Mudou a luz da imagem toda (não é movimento). */
        val luz: Boolean,
    )

    private val n = largura * altura
    private val colunas = largura / bloco
    private val linhas = altura / bloco
    private val fundo = FloatArray(n)
    private val contagem = IntArray(colunas * linhas)
    private val atividade = FloatArray(colunas * linhas)
    private var quadros = 0
    private var seguidos = 0
    private var ajusteRapido = 0

    /** Esquece tudo (a câmera voltou depois de uma pausa: o fundo antigo não vale mais). */
    fun zerar() {
        quadros = 0
        seguidos = 0
        ajusteRapido = 0
        atividade.fill(0f)
    }

    fun analisar(lum: ByteArray): Resultado {
        require(lum.size >= n) { "imagem menor que ${largura}x$altura" }
        if (quadros == 0) {
            for (i in 0 until n) fundo[i] = (lum[i].toInt() and 0xFF).toFloat()
            quadros = 1
            return Resultado(false, 0, 0f, false)
        }
        quadros++

        // a diferença média (o ruído da imagem) define o limiar de "mudou"
        var soma = 0L
        for (i in 0 until n) soma += abs((lum[i].toInt() and 0xFF) - fundo[i].toInt())
        val media = soma.toFloat() / n
        val limiar = max(LIMIAR_MIN, (media * 2.5f + 8f).toInt())

        contagem.fill(0)
        var mudados = 0
        for (y in 0 until linhas * bloco) {
            val base = y * largura
            val linhaBloco = (y / bloco) * colunas
            for (x in 0 until colunas * bloco) {
                val d = abs((lum[base + x].toInt() and 0xFF) - fundo[base + x].toInt())
                if (d > limiar) {
                    mudados++
                    if (y >= faixaTopo) contagem[linhaBloco + x / bloco]++
                }
            }
        }
        val fracao = mudados.toFloat() / n
        val luz = fracao > FRACAO_LUZ || media > MEDIA_LUZ

        val minPixels = bloco * bloco / 4
        var ativos = 0
        for (b in contagem.indices) {
            val ativo = contagem[b] >= minPixels
            atividade[b] = atividade[b] * DECAI + (if (ativo) 1f - DECAI else 0f)
            if (ativo && atividade[b] < MASCARA) ativos++
        }

        // o fundo acompanha a cena: depressa depois de uma mudança de luz, devagar enquanto há movimento
        if (luz) ajusteRapido = 4
        val alfa = when {
            ajusteRapido > 0 -> 0.5f
            ativos >= minBlocos -> 0.02f
            else -> 0.08f
        }
        if (ajusteRapido > 0) ajusteRapido--
        for (i in 0 until n) fundo[i] += ((lum[i].toInt() and 0xFF) - fundo[i]) * alfa

        seguidos = if (!luz && ativos >= minBlocos) seguidos + 1 else 0
        val movimento = quadros > aquecimento && seguidos >= 2
        return Resultado(movimento, if (luz) 0 else ativos, fracao, luz)
    }

    companion object {
        /** Diferença mínima (de 0 a 255) para um ponto contar como mudado. */
        private const val LIMIAR_MIN = 15
        /** Mais que isso da imagem mudando de uma vez = mudou a luz. */
        private const val FRACAO_LUZ = 0.6f
        private const val MEDIA_LUZ = 40f
        /** A memória da "atividade" de cada bloco (cerca de 45 s a 3 imagens por segundo). */
        private const val DECAI = 0.995f
        /** Um bloco ativo em mais de 35% do tempo recente fica mascarado (folhas, luz piscando, chuva fina). */
        private const val MASCARA = 0.35f

        /**
         * As fotos do evento: a primeira (o começo do movimento) e as de nota mais alta, pelo menos [distanciaMs] longe
         * das já escolhidas. Devolve as posições em ordem de tempo. [candidatas] = (hora em ms, nota).
         */
        fun escolherFotos(candidatas: List<Pair<Long, Int>>, maximo: Int = 3, distanciaMs: Long = 1000L): List<Int> {
            if (candidatas.isEmpty()) return emptyList()
            val escolhidas = mutableListOf(0)
            val resto = candidatas.indices.drop(1).sortedWith(compareByDescending<Int> { candidatas[it].second }.thenBy { candidatas[it].first })
            for (i in resto) {
                if (escolhidas.size >= maximo) break
                if (escolhidas.all { abs(candidatas[it].first - candidatas[i].first) >= distanciaMs }) escolhidas += i
            }
            return escolhidas.sortedBy { candidatas[it].first }
        }

        /** RGBA (como o OpenGL devolve) em cinza, já reduzindo pela metade (256x144 vira 128x72). */
        fun cinzaMetade(rgba: ByteArray, largura: Int, altura: Int, saida: ByteArray) {
            val l2 = largura / 2
            val a2 = altura / 2
            for (y in 0 until a2) {
                for (x in 0 until l2) {
                    var s = 0
                    for (dy in 0..1) for (dx in 0..1) {
                        val p = ((y * 2 + dy) * largura + x * 2 + dx) * 4
                        s += (rgba[p].toInt() and 0xFF) * 77 + (rgba[p + 1].toInt() and 0xFF) * 150 + (rgba[p + 2].toInt() and 0xFF) * 29
                    }
                    saida[y * l2 + x] = (s shr 10).toByte()
                }
            }
        }
    }
}
