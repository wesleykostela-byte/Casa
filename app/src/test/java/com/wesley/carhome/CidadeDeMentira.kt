package com.wesley.carhome

import org.json.JSONArray
import org.json.JSONObject
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v130: uma cidade de ruas em quadrados de 100 m, com um serviço de rotas igual ao OSRM na resposta (mesmo formato e mesma
 * regra do rumo) e um motorista que dirige por ela, com o GPS balançando. Serve para rodar viagens inteiras com a rota do
 * Jarvis sem internet e sem carro. O lugar é inventado (no meio do mar).
 */
internal object Cidade {
    const val LAT0 = 1.5
    const val LON0 = 2.5
    private val kx = 111_320.0 * cos(Math.toRadians(LAT0))
    private const val KY = 110_574.0

    /** De metros (leste, norte) para latitude e longitude. */
    fun lat(n: Double) = LAT0 + n / KY
    fun lon(e: Double) = LON0 + e / kx
    fun leste(lon: Double) = (lon - LON0) * kx
    fun norte(lat: Double) = (lat - LAT0) * KY

    fun alvo(e: Double, n: Double, casa: Boolean = false) = Navegador.Alvo("Praça de Mentira, Centro", lat(n), lon(e), casa = casa)

    /** O nome da rua que passa em [x] (norte-sul) ou em [y] (leste-oeste). */
    private fun nome(ns: Boolean, i: Int) = if (ns) "Rua ${i + 100}" else "Avenida ${i + 200}"

    /** Quantos pedidos vieram e se o último dizia o rumo. */
    @Volatile var pedidos = 0
    @Volatile var ultimoComRumo = false

    /** A resposta do serviço para uma URL do [Navegador]. */
    fun responde(url: String): Navegador.Resposta {
        pedidos++
        val c = url.substringAfter("/driving/").substringBefore('?').split(';').map { p -> p.split(',').map { it.toDouble() } }
        val rumo = Regex("bearings=(\\d+),").find(url)?.groupValues?.get(1)?.toDouble()
        ultimoComRumo = rumo != null
        return Navegador.Resposta(200, rota(leste(c[0][0]), norte(c[0][1]), rumo, leste(c[1][0]), norte(c[1][1])))
    }

    /** Uma rota de (e0, n0) até (e1, n1) pelas ruas, no formato do OSRM. O destino fica numa rua norte-sul. */
    fun rota(e0: Double, n0: Double, rumo: Double?, e1: Double, n1: Double): String {
        val pts = ArrayList<DoubleArray>()
        // a rua em que o carro está: a do rumo dele ou, parado, a mais perto
        val h = rumo ?: if (abs(e0 / 100 - (e0 / 100).roundToInt()) < abs(n0 / 100 - (n0 / 100).roundToInt())) (if (n1 >= n0) 0.0 else 180.0) else (if (e1 >= e0) 90.0 else 270.0)
        val ns = abs(cos(Math.toRadians(h))) > 0.7
        val dx = if (ns) 0 else if (sin(Math.toRadians(h)) > 0) 1 else -1
        val dy = if (!ns) 0 else if (cos(Math.toRadians(h)) > 0) 1 else -1
        var x = if (ns) (e0 / 100).roundToInt() * 100.0 else e0
        var y = if (ns) n0 else (n0 / 100).roundToInt() * 100.0
        pts += doubleArrayOf(x, y)
        val ex = (e1 / 100).roundToInt() * 100.0
        // segue até a esquina seguinte (a mais de 25 m), sem dar meia-volta
        fun proxima(v: Double, d: Int): Double = if (d > 0) Math.ceil((v + 25) / 100) * 100 else Math.floor((v - 25) / 100) * 100
        if (ns) {
            val direto = abs(x - ex) < 1 && (n1 - y) * dy > 0
            if (!direto) {
                y = proxima(y, dy)
                pts += doubleArrayOf(x, y)
                if (abs(x - ex) < 1) { x += 100; pts += doubleArrayOf(x, y); y = if (n1 > y) y + 100 else y - 100; pts += doubleArrayOf(x, y) }
                x = ex
                pts += doubleArrayOf(x, y)
            }
        } else {
            if ((ex - x) * dx <= 25) { x = proxima(x, dx); pts += doubleArrayOf(x, y); y += if (n1 > y) 100 else -100; pts += doubleArrayOf(x, y) }
            x = ex
            pts += doubleArrayOf(x, y)
        }
        pts += doubleArrayOf(ex, n1)
        return osrm(pts.filterIndexed { i, p -> i == 0 || Math.hypot(p[0] - pts[i - 1][0], p[1] - pts[i - 1][1]) > 0.5 })
    }

    /** O JSON do OSRM de um caminho de cantos retos (steps=true, polyline6). */
    fun osrm(pts: List<DoubleArray>, kmh: Double = 40.0): String {
        val passos = JSONArray()
        fun rumo(a: DoubleArray, b: DoubleArray) = (Math.toDegrees(Math.atan2(b[0] - a[0], b[1] - a[1])) + 360) % 360
        var total = 0.0
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val len = Math.hypot(b[0] - a[0], b[1] - a[1])
            total += len
            val r = rumo(a, b)
            val antes = if (i == 0) 0.0 else rumo(pts[i - 1], a)
            val vira = Transito.dif(r, antes)
            val m = JSONObject().put("bearing_before", antes.roundToInt()).put("bearing_after", r.roundToInt())
                .put("location", JSONArray().put(lon(a[0])).put(lat(a[1])))
            if (i == 0) m.put("type", "depart") else m.put("type", "turn").put(
                "modifier", when { abs(vira) > 160 -> "uturn"; vira > 30 -> "right"; vira < -30 -> "left"; else -> "straight" },
            )
            val n = max(1, (len / 45).toInt())
            val g = (0..n).map { k -> doubleArrayOf(lat(a[1] + (b[1] - a[1]) * k / n), lon(a[0] + (b[0] - a[0]) * k / n)) }
            val ns = abs(b[0] - a[0]) < 1
            passos.put(
                JSONObject().put("maneuver", m).put("name", nome(ns, ((if (ns) a[0] else a[1]) / 100).roundToInt())).put("ref", JSONObject.NULL)
                    .put("mode", "driving").put("distance", len).put("duration", len / (kmh / 3.6)).put("geometry", codifica(g)),
            )
        }
        val f = pts.last()
        passos.put(
            JSONObject().put("maneuver", JSONObject().put("type", "arrive").put("modifier", "right").put("bearing_before", 0).put("bearing_after", 0))
                .put("name", "").put("mode", "driving").put("distance", 0).put("duration", 0)
                .put("geometry", codifica(listOf(doubleArrayOf(lat(f[1]), lon(f[0])), doubleArrayOf(lat(f[1]), lon(f[0]))))),
        )
        return JSONObject().put("code", "Ok")
            .put("routes", JSONArray().put(JSONObject().put("distance", total).put("legs", JSONArray().put(JSONObject().put("steps", passos)))))
            .put("waypoints", JSONArray().put(JSONObject().put("distance", 3.0)).put(JSONObject().put("distance", 12.0))).toString()
    }

    /** Polyline com 6 casas. */
    fun codifica(g: List<DoubleArray>): String {
        val sb = StringBuilder()
        var la = 0L
        var lo = 0L
        fun poe(v0: Long) {
            var v = if (v0 < 0) (v0 shl 1).inv() else v0 shl 1
            while (v >= 0x20) { sb.append(((0x20 or (v and 0x1F).toInt()) + 63).toChar()); v = v shr 5 }
            sb.append((v.toInt() + 63).toChar())
        }
        for (p in g) {
            val a = Math.round(p[0] * 1e6)
            val b = Math.round(p[1] * 1e6)
            poe(a - la)
            poe(b - lo)
            la = a
            lo = b
        }
        return sb.toString()
    }
}

/**
 * Dirige por uma linha de pontos a uma velocidade de gente (freia nas curvas) e devolve as posições do GPS, com um erro que
 * anda devagar, como o de verdade. [novo] troca o caminho a partir de onde o carro está.
 */
internal class Motorista(var lat: DoubleArray, var lon: DoubleArray, private val kmhMax: (Double) -> Double, semente: Long, private val erroM: Double = 3.5) {
    private var ac = soma()
    private val r = Random(semente)
    private var ex = 0.0
    private var ey = 0.0
    var s = 0.0
    var v = 0.0
    val total: Double get() = ac.last()

    private fun soma() = DoubleArray(lat.size).also { for (i in 1 until it.size) it[i] = it[i - 1] + Rota.dist(lat[i - 1], lon[i - 1], lat[i], lon[i]) }

    fun novo(a: DoubleArray, b: DoubleArray) {
        lat = a
        lon = b
        ac = soma()
        s = 0.0
    }

    private fun seg(m: Double): Int {
        var a = 0
        var b = ac.size - 1
        while (b - a > 1) { val c = (a + b) / 2; if (ac[c] <= m) a = c else b = c }
        return a
    }

    fun ponto(m0: Double = s): DoubleArray {
        val m = m0.coerceIn(0.0, total)
        val i = seg(m)
        val l = ac[i + 1] - ac[i]
        val f = if (l < 1e-6) 0.0 else ((m - ac[i]) / l).coerceIn(0.0, 1.0)
        return doubleArrayOf(lat[i] + f * (lat[i + 1] - lat[i]), lon[i] + f * (lon[i + 1] - lon[i]))
    }

    fun rumo(m: Double = s): Double {
        val a = ponto((m - 4).coerceAtLeast(0.0))
        val b = ponto((m + 6).coerceAtMost(total))
        return Rota.rumo(a[0], a[1], b[0], b[1])
    }

    private fun limite(m: Double): Double {
        var best = kmhMax(m) / 3.6
        var d = 0.0
        while (d < 220 && m + d < total) {
            val dif = abs(Transito.dif(rumo((m + d + 12).coerceAtMost(total)), rumo((m + d - 12).coerceAtLeast(0.0))))
            val vc = if (dif > 60) 5.5 else if (dif > 35) 8.5 else if (dif > 20) 12.0 else 99.0
            best = min(best, sqrt(vc * vc + 2 * 1.8 * d))
            d += 10
        }
        return min(best, sqrt(2 * 1.5 * (total - m).coerceAtLeast(0.0)) + 1.0)
    }

    fun anda(dt: Double) {
        val alvo = limite(s)
        v = if (v < alvo) min(alvo, v + 1.6 * dt) else max(alvo, v - 2.5 * dt)
        s = min(total, s + v * dt)
    }

    fun fix(ms: Long): Guia.Fix {
        ex = 0.9 * ex + sqrt(1 - 0.81) * erroM * r.nextGaussian()
        ey = 0.9 * ey + sqrt(1 - 0.81) * erroM * r.nextGaussian()
        val q = ponto()
        val kmh = max(0.0, v * 3.6 + r.nextGaussian() * 0.8)
        return Guia.Fix(
            q[0] + ey / 110_574.0, q[1] + ex / (111_320.0 * cos(Math.toRadians(q[0]))),
            if (kmh > 6) (rumo() + r.nextGaussian() * 4 + 360) % 360 else null, kmh, 4.0, ms,
        )
    }
}
