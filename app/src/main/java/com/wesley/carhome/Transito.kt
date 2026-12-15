package com.wesley.carhome

import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * O trânsito e a curva da via à frente, usados pelo mapa da aba Estrada.
 *
 * v95 (15/12) consultava o TomTom trecho a trecho (Flow Segment Data); em 15/12, perto do fim de uma avenida, a consulta
 * disparou (de 6 para 166 em pouco mais de um minuto). v96: as ruas e o trânsito vêm em pedaços ([MapaRuas]); aqui ficam
 * só os níveis, a curva e os textos.
 */
object Transito {
    enum class Nivel { LIVRE, LENTO, PARADO, FECHADO }

    /** De que metro a que metro (contando do carro, ao longo da via) e qual nível; null = o TomTom não sabe. */
    data class Marca(val de: Double, val ate: Double, val nivel: Nivel?)

    /** A próxima curva: para que lado e a quantos metros. */
    data class Curva(val direita: Boolean, val emM: Double)

    /** Verde com 75% ou mais da velocidade de via livre, laranja de 45% a 75%, vermelho abaixo disso. */
    internal fun nivel(atual: Int?, livre: Int?, fechada: Boolean): Nivel? = when {
        fechada -> Nivel.FECHADO
        atual == null || livre == null || livre <= 0 -> null
        atual.toDouble() / livre >= 0.75 -> Nivel.LIVRE
        atual.toDouble() / livre >= 0.45 -> Nivel.LENTO
        else -> Nivel.PARADO
    }

    /**
     * A próxima curva da linha [xs], [zs] (no referencial do carro: x para a direita, z para a frente; o primeiro ponto é
     * o carro): o primeiro ponto em que a via vira mais de 30 graus em relação ao começo dela (dos primeiros 40 m), com a
     * via a cada 10 m e o rumo olhando 30 m à frente, entre 30 m e 900 m. Conta de onde ela começa a virar (8 graus).
     * Arredondada para 50 m.
     */
    internal fun curva(xs: DoubleArray, zs: DoubleArray): Curva? {
        if (xs.isEmpty()) return null
        // a via em pontos a cada 10 m (os pontos do mapa vêm com espaços diferentes e com degraus entre os pedaços)
        val px = mutableListOf(xs[0])
        val pz = mutableListOf(zs[0])
        var carry = 0.0
        for (i in 1 until xs.size) {
            val dx = xs[i] - xs[i - 1]
            val dz = zs[i] - zs[i - 1]
            val len = hypot(dx, dz)
            if (len < 1e-6) continue
            var at = PASSO_M - carry
            while (at <= len) {
                px += xs[i - 1] + dx * at / len
                pz += zs[i - 1] + dz * at / len
                at += PASSO_M
            }
            carry = len - (at - PASSO_M)
        }
        val n = px.size
        // o rumo de cada ponto olhando 30 m à frente; o do começo, pelos primeiros 40 m
        val janela = 3
        if (n < 4 + janela + 2) return null
        fun rumo(i: Int): Double = Math.toDegrees(atan2(px[i + janela] - px[i], pz[i + janela] - pz[i]))
        val dir0 = Math.toDegrees(atan2(px[4] - px[0], pz[4] - pz[0]))
        for (i in 3 until n - janela - 1) {
            val t1 = dif(rumo(i), dir0)
            val t2 = dif(rumo(i + 1), dir0)
            // a curva de verdade continua no ponto seguinte (um degrau entre dois pedaços, não)
            if (abs(t1) > 30.0 && abs(t2) > 30.0 && (t1 > 0) == (t2 > 0)) {
                // a curva começa antes de passar dos 30 graus: volta até onde ela começa a virar (8 graus)
                var j = i
                while (j > 3) {
                    val t0 = dif(rumo(j - 1), dir0)
                    if (abs(t0) <= 8.0 || (t0 > 0) != (t1 > 0)) break
                    j--
                }
                val d = j * PASSO_M
                if (d < 30.0 || d > 900.0) return null
                return Curva(t1 > 0, (d / 50.0).roundToInt() * 50.0)
            }
        }
        return null
    }

    private const val PASSO_M = 10.0

    /** "400 m" ou "1,1 km". */
    internal fun metros(m: Double): String =
        if (m < 1_000) "${((m / 50.0).roundToInt() * 50)} m" else String.format(Locale("pt", "BR"), "%.1f km", m / 1_000.0)

    /** De [b] para [a], de -180 a 180 graus (positivo = [a] mais para a direita). */
    internal fun dif(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }
}
