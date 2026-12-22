package com.wesley.casanatv

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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
 *
 * v9: a câmera da garagem tem duas lentes (as duas imagens vêm uma em cima da outra) e a de baixo gira sozinha atrás de
 * quem passa. A altura acompanha a proporção da câmera (cada lente continua com 128x72); o que mudou de uma imagem para a
 * outra ([Resultado.agora]) diz se ainda há movimento (antes, a lente virada contava como movimento até o fundo se
 * acostumar); e [assentar] aceita a cena nova quando o movimento termina.
 */
class Movimento(
    val largura: Int = 128,
    val altura: Int = 72,
    private val bloco: Int = 8,
    /** Quantos blocos mudados contam como movimento (são 144 blocos por lente; a faixa de cima não conta). */
    var minBlocos: Int = 2,
    /** As linhas de cima ignoradas (a data e a hora da câmera). */
    private val faixaTopo: Int = 7,
    /** Imagens de aprendizado antes de avisar (o fundo e a máscara se ajustando). */
    private val aquecimento: Int = 30,
) {
    class Resultado(
        val movimento: Boolean,
        /** Quantos blocos estão diferentes do fundo. */
        val blocos: Int,
        /** A parte da imagem que mudou (0 a 1). */
        val fracao: Float,
        /** Mudou a luz da imagem toda (não é movimento). */
        val luz: Boolean,
        /** v9: quantos blocos mudaram desde a imagem anterior (0 = nada se mexendo neste instante). */
        val agora: Int = 0,
    ) {
        /**
         * v9: a nota da foto: muita coisa diferente do fundo (tem alguém) e pouca coisa mudando neste instante (não está
         * borrada nem com a lente girando).
         */
        val nota: Int get() = max(0, blocos * 2 - agora)
    }

    private val n = largura * altura
    private val colunas = largura / bloco
    private val linhas = altura / bloco
    private val fundo = FloatArray(n)
    private val anterior = ByteArray(n)
    private val contagem = IntArray(colunas * linhas)
    private val contagemAgora = IntArray(colunas * linhas)
    private val atividade = FloatArray(colunas * linhas)
    private var quadros = 0
    private var seguidos = 0
    private var ajusteRapido = 0

    /**
     * O fundo recomeça (a câmera voltou depois de uma pausa: o antigo não vale mais). v9: a máscara fica: o que piscava
     * antes da pausa continua piscando.
     */
    fun zerar() {
        quadros = 0
        seguidos = 0
        ajusteRapido = 0
    }

    /** v9: o movimento terminou: a cena de agora (a lente virada, um carro que estacionou) passa a ser o fundo. */
    fun assentar() {
        if (quadros == 0) return
        for (i in 0 until n) fundo[i] = (anterior[i].toInt() and 0xFF).toFloat()
        seguidos = 0
        ajusteRapido = 0
    }

    /** [emEvento] = um movimento em andamento: a máscara não aprende com ele (quem aparece não pode virar "folha"). */
    fun analisar(lum: ByteArray, emEvento: Boolean = false): Resultado {
        require(lum.size >= n) { "imagem menor que ${largura}x$altura" }
        if (quadros == 0) {
            for (i in 0 until n) fundo[i] = (lum[i].toInt() and 0xFF).toFloat()
            System.arraycopy(lum, 0, anterior, 0, n)
            quadros = 1
            return Resultado(false, 0, 0f, false)
        }
        quadros++

        // a diferença média (o ruído da imagem) define o limiar de "mudou"
        var soma = 0L
        var somaAgora = 0L
        for (i in 0 until n) {
            val v = lum[i].toInt() and 0xFF
            soma += abs(v - fundo[i].toInt())
            somaAgora += abs(v - (anterior[i].toInt() and 0xFF))
        }
        val media = soma.toFloat() / n
        val limiar = max(LIMIAR_MIN, (media * 2.5f + 8f).toInt())
        val limiarAgora = max(LIMIAR_MIN, (somaAgora.toFloat() / n * 2.5f + 8f).toInt())

        contagem.fill(0)
        contagemAgora.fill(0)
        var mudados = 0
        for (y in 0 until linhas * bloco) {
            val base = y * largura
            val linhaBloco = (y / bloco) * colunas
            for (x in 0 until colunas * bloco) {
                val v = lum[base + x].toInt() and 0xFF
                if (abs(v - fundo[base + x].toInt()) > limiar) {
                    mudados++
                    if (y >= faixaTopo) contagem[linhaBloco + x / bloco]++
                }
                if (y >= faixaTopo && abs(v - (anterior[base + x].toInt() and 0xFF)) > limiarAgora) contagemAgora[linhaBloco + x / bloco]++
            }
        }
        val fracao = mudados.toFloat() / n
        val luz = fracao > FRACAO_LUZ || media > MEDIA_LUZ

        val minPixels = bloco * bloco / 4
        var ativos = 0
        var agora = 0
        for (b in contagem.indices) {
            val ativo = contagem[b] >= minPixels
            if (!emEvento) atividade[b] = atividade[b] * DECAI + (if (ativo) 1f - DECAI else 0f)
            if (atividade[b] >= MASCARA) continue
            if (ativo) ativos++
            if (contagemAgora[b] >= minPixels / 2) agora++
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
        System.arraycopy(lum, 0, anterior, 0, n)

        seguidos = if (!luz && ativos >= minBlocos) seguidos + 1 else 0
        val movimento = quadros > aquecimento && seguidos >= 2
        return Resultado(movimento, if (luz) 0 else ativos, fracao, luz, if (luz) 0 else agora)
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
         * v9: a altura da imagem do detector (128 de largura) para a [proporcao] da câmera (largura / altura), em blocos
         * inteiros de 8: 16:9 dá 72; a câmera de duas lentes (640x720) dá 144.
         */
        fun alturaPara(proporcao: Float): Int =
            if (proporcao <= 0f) 72 else (((128f / proporcao) / 8f).roundToInt() * 8).coerceIn(64, 192)

        /** v9: as fotos bem separadas (2,5 s) quando o movimento dura; se faltar foto, aceita mais perto (1 s). */
        fun escolherEspalhadas(candidatas: List<Pair<Long, Int>>, maximo: Int = 3): List<Int> {
            val longe = escolherFotos(candidatas, maximo, 2_500L)
            return if (longe.size >= maximo) longe else escolherFotos(candidatas, maximo, 1_000L).let { if (it.size > longe.size) it else longe }
        }

        /**
         * v15: num movimento longo (o portão abre, o carro sai, o portão fecha), a primeira foto, a última (como ficou a cena)
         * e a de nota mais alta de cada parte do meio. Com só as do começo, o carro indo embora não aparecia.
         */
        fun escolherLongo(candidatas: List<Pair<Long, Int>>, partes: Int = 3): List<Int> {
            if (candidatas.size <= 2) return candidatas.indices.toList()
            val inicio = candidatas.first().first
            val fim = candidatas.last().first
            val out = sortedSetOf(0, candidatas.size - 1)
            for (k in 0 until partes) {
                val de = inicio + (fim - inicio) * k / partes
                val ate = inicio + (fim - inicio) * (k + 1) / partes
                candidatas.indices
                    .filter { i -> candidatas[i].first in de..ate && out.all { abs(candidatas[it].first - candidatas[i].first) >= 1_500L } }
                    .maxByOrNull { candidatas[it].second }
                    ?.let { out += it }
            }
            return out.toList()
        }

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
