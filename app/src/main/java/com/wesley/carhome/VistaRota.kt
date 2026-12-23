package com.wesley.carhome

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * v130: a rota vista do carro, para o mapa da aba Estrada: x para a direita e z para a frente, em metros, com o carro em
 * (0, 0) olhando para z.
 */
class RotaNaVista(
    /** O caminho do carro para a frente. */
    val xs: DoubleArray,
    val zs: DoubleArray,
    /** O pedaço que já ficou para trás (apagado). */
    val feitoXs: DoubleArray,
    val feitoZs: DoubleArray,
    /** O pedaço do caminho em volta da próxima manobra (a seta branca no chão); null = longe, ou é a chegada. */
    val setaXs: DoubleArray?,
    val setaZs: DoubleArray?,
    /** Onde a rota acaba, se aparece na vista. */
    val fim: DoubleArray?,
    /** O quanto a câmera se afasta (1 = a do mapa sem rota; 2 = o dobro da distância na mesma tela). */
    val escala: Double,
    /** Como o carro segue até a próxima vista, para o mapa andar liso; null = a imagem fica parada. */
    val passeio: Passeio? = null,
)

/** De onde se olha o mapa: o ponto em metros de Mercator ([k] leva para metros do chão) e o rumo em graus. */
class Pose(val cx: Double, val cy: Double, val k: Double, val rumo: Double)

/**
 * Entre uma vista e a outra (meio segundo) o carro continua andando: aqui está de onde a vista foi montada ([base]), quando
 * ([em], no relógio do desenho) e a que velocidade ele ia. O desenho pergunta onde ele está a cada quadro.
 */
class Passeio internal constructor(val base: Pose, val kmh: Double, val em: Long, private val daqui: (Double) -> Pose) {
    /** Onde o carro está em [now], seguindo na velocidade de antes (até 1,5 s: depois disso ninguém sabe). */
    fun poseEm(now: Long): Pose = daqui(kmh / 3.6 * ((now - em).coerceIn(0L, 1_500L) / 1000.0))
}

/** Monta a vista da rota. Sem Android: os testes usam direto. */
internal class VistaRota(private val rota: Rota) {
    // os pontos da rota em metros de Mercator, no mesmo sistema das ruas (senão as duas linhas se separam ao longe)
    private val mx = DoubleArray(rota.lat.size) { MapaRuas.mercX(rota.lon[it]) }
    private val my = DoubleArray(rota.lat.size) { MapaRuas.mercY(rota.lat[it]) }

    /** De onde se olha: o ponto e o rumo. */
    class Olho(val lat: Double, val lon: Double, val rumo: Double) {
        internal val k = cos(Math.toRadians(lat))
        internal val cx = MapaRuas.mercX(lon)
        internal val cy = MapaRuas.mercY(lat)
        private val s = sin(Math.toRadians(rumo))
        private val c = cos(Math.toRadians(rumo))
        fun x(mx: Double, my: Double) = (mx - cx) * k * c - (my - cy) * k * s
        fun z(mx: Double, my: Double) = (mx - cx) * k * s + (my - cy) * k * c
        internal val pose get() = Pose(cx, cy, k, rumo)

        /** [metros] adiante, reto. */
        fun adiante(metros: Double) = Pose(cx + metros * s / k, cy + metros * c / k, k, rumo)
        fun andado(metros: Double) = Olho(lat + metros * c / 110_574.0, lon + metros * s / (111_320.0 * k), rumo)
    }

    /** O passeio de quem está na rota, a [m] metros: segue por ela, virando com as curvas. */
    fun passeioNaRota(m: Double, kmh: Double, em: Long) = Passeio(naRota(m).pose, kmh, em) { d -> naRota(m + d).pose }

    /** O passeio de quem está fora dela: reto para onde aponta. */
    fun passeioSolto(olho: Olho, kmh: Double, em: Long) = Passeio(olho.pose, kmh, em) { d -> olho.adiante(d) }

    /**
     * O olho na rota, a [m] metros: em cima da linha, na direção dela. O rumo vem de um pedaço de 30 m, para o mapa ir
     * virando com a curva em vez de pular na esquina.
     */
    fun naRota(m: Double): Olho {
        val p = rota.ponto(m)
        val ate = (m + 22.0).coerceAtMost(rota.totalM)
        val a = rota.ponto((ate - 30.0).coerceAtLeast(0.0))
        val b = rota.ponto(ate)
        return Olho(p[0], p[1], Rota.rumo(a[0], a[1], b[0], b[1]))
    }

    /** Os pontos da rota de [de] a [ate] metros, vistos do [olho]. */
    private fun fatia(olho: Olho, de: Double, ate: Double): Pair<DoubleArray, DoubleArray> {
        val a = de.coerceIn(0.0, rota.totalM)
        val b = ate.coerceIn(a, rota.totalM)
        val i0 = rota.segmento(a) + 1
        val i1 = rota.segmento(b)
        val n = (i1 - i0 + 1).coerceAtLeast(0) + 2
        val xs = DoubleArray(n)
        val zs = DoubleArray(n)
        fun poe(j: Int, x: Double, y: Double) {
            xs[j] = olho.x(x, y)
            zs[j] = olho.z(x, y)
        }
        fun ponta(j: Int, m: Double) {
            val i = rota.segmento(m)
            val len = rota.acum[i + 1] - rota.acum[i]
            val t = if (len < 1e-6) 0.0 else ((m - rota.acum[i]) / len).coerceIn(0.0, 1.0)
            poe(j, mx[i] + t * (mx[i + 1] - mx[i]), my[i] + t * (my[i + 1] - my[i]))
        }
        ponta(0, a)
        var j = 1
        for (i in i0..i1) poe(j++, mx[i], my[i])
        ponta(j, b)
        return if (j + 1 == n) xs to zs else xs.copyOf(j + 1) to zs.copyOf(j + 1)
    }

    /**
     * A vista: as [vias] e os [nomes] em volta, e a rota. [m] = onde o carro está nela; [prox] = a próxima manobra; [solto] =
     * o carro ainda não está na rota (ou saiu dela): ela aparece inteira, de onde estiver.
     */
    fun monta(
        olho: Olho, m: Double, prox: Manobra, solto: Boolean, vias: List<MapaRuas.Via>, nomes: List<MapaRuas.Via>, escala: Double = 1.0,
        passeio: Passeio? = null,
    ): MapaRuas.Vista {
        val frente = (MapaRuas.FRENTE_M + 150.0) * escala
        fun gira(l: List<MapaRuas.Via>) = MapaRuas.transformar(
            l, olho.cx, olho.cy, olho.k, olho.rumo, 0.0, frente, (MapaRuas.ATRAS_M + 60.0) * escala, (MapaRuas.LADO_M + 120.0) * escala,
        )
        // de muito longe (a estrada), as ruas pequenas são só um borrão
        val aparecem = if (escala > SEM_RUAS) vias.filter { it.classe <= 3 } else vias
        val (xs, zs) = fatia(olho, m, m + if (solto) 2 * frente else frente)
        val (fx, fz) = if (solto) VAZIO to VAZIO else fatia(olho, m - 130.0 * escala, m)
        var sx: DoubleArray? = null
        var sz: DoubleArray? = null
        val longe = prox.m - m
        if (!solto && prox.vira != Vira.CHEGADA && prox.vira != Vira.PARTIDA && longe in -15.0..SETA_ATE_M * escala) {
            val cabo = 24.0 * escala.pow(0.8)
            val (a, b) = fatia(olho, maxOf(prox.m - cabo, m + 5.0), prox.ateM + cabo)
            sx = a
            sz = b
        }
        val fim = if (rota.totalM - m <= frente) fatia(olho, rota.totalM, rota.totalM).let { (a, b) -> doubleArrayOf(a[0], b[0]) } else null
        return MapaRuas.Vista(null, gira(aparecem), rota = RotaNaVista(xs, zs, fx, fz, sx, sz, fim, escala, passeio), nomeadas = gira(if (escala > SEM_RUAS) nomes.filter { it.classe <= 3 } else nomes))
    }

    companion object {
        private val VAZIO = DoubleArray(0)
        /** A seta branca no chão aparece com a manobra a até isto. */
        const val SETA_ATE_M = 420.0
        private const val SEM_RUAS = 2.8

        /**
         * O quanto afastar a câmera: na cidade, uns 300 m bem visíveis à frente; na estrada, mais de 600. Perto da virada ela
         * chega mais perto, para ver a esquina.
         */
        fun escalaPara(kmh: Double, ateManobra: Double): Double {
            val v = (1.7 + (kmh - 40.0).coerceAtLeast(0.0) * 0.024).coerceAtMost(3.4)
            return if (ateManobra < 260.0) minOf(v, 1.25 + ateManobra / 260.0 * 0.6) else v
        }
    }
}
