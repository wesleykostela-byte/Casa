package com.wesley.carhome

import android.content.Context
import android.location.Location
import android.os.SystemClock
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A velocidade máxima da via (v79, pedido do Wesley em 13/12: o King dele não lê placas), por duas fontes:
 *  - o Waze: com o pop-up da Estrada por cima do Waze, lê o limite que o próprio Waze mostra na tela (pelo serviço de
 *    acessibilidade). Com a aba Estrada aberta, o Waze fica por baixo e não dá para ler;
 *  - o mapa aberto (OpenStreetMap, pela Overpass API): pela posição do carro, acha a via em que ele está (a mais perto,
 *    no sentido em que ele anda) e o limite cadastrado nela. Baixa as vias em volta de uma vez (de 600 m a 2 km, conforme
 *    a velocidade) e só baixa de novo perto da borda.
 * O do Waze vale primeiro, quando é novo. Sem limite cadastrado na via, a plaquinha some (melhor que um número errado).
 * Só trabalha com o carro ligado e a aba Estrada ou o pop-up aparecendo; aí pede o GPS a cada 2 s ([CarLocation.setFast]).
 * A posição vai para o servidor do mapa, como já vai para o da previsão do tempo; o registro não guarda posição nem nome de rua.
 */
object Limite {
    /** O limite para mostrar e de onde veio ("Waze" ou "mapa"). */
    class Sign(val kmh: Int, val source: String)

    /** Uma via do mapa: o limite (geral e por sentido), mão única (1 = no sentido do desenho, -1 = contra) e os pontos. */
    class Way(
        val id: Long,
        val highway: String,
        val maxspeed: Int?,
        val forward: Int?,
        val backward: Int?,
        val oneway: Int,
        val lat: DoubleArray,
        val lon: DoubleArray,
    )

    /** As vias baixadas em volta de um ponto, com os pontos já em metros a partir do centro (para as contas rápidas). */
    class Area(val lat: Double, val lon: Double, val radiusM: Int, val ways: List<Way>, val at: Long) {
        private val kx = 111_320.0 * cos(Math.toRadians(lat))
        private val ky = 110_540.0
        internal val xs: List<DoubleArray> = ways.map { w -> DoubleArray(w.lon.size) { (w.lon[it] - lon) * kx } }
        internal val ys: List<DoubleArray> = ways.map { w -> DoubleArray(w.lat.size) { (w.lat[it] - lat) * ky } }
        /** minX, minY, maxX, maxY de cada via. */
        internal val boxes: List<DoubleArray> = xs.indices.map { i ->
            doubleArrayOf(xs[i].minOrNull() ?: 0.0, ys[i].minOrNull() ?: 0.0, xs[i].maxOrNull() ?: 0.0, ys[i].maxOrNull() ?: 0.0)
        }

        fun x(lonP: Double) = (lonP - lon) * kx
        fun y(latP: Double) = (latP - lat) * ky

        /** Distância do ponto até o centro, em metros. */
        fun fromCenter(latP: Double, lonP: Double): Double = hypot(x(lonP), y(latP))
    }

    /** A via achada para a posição: a distância, o sentido e o limite que vale nesse sentido (null = não cadastrado). */
    class Match(val way: Way, val distM: Double, val forward: Boolean?, val limit: Int?)

    // ---------- as contas (sem Android: testadas no V79Test) ----------

    /** "80", "80 km/h", "50 mph"; null para "BR:urban", "none", "signals" e números fora de 5 a 150. */
    internal fun parseMaxspeed(s: String?): Int? {
        val t = s?.trim()?.lowercase(Locale.ROOT) ?: return null
        val m = Regex("^(\\d{1,3})(?:\\s*(km/h|kmh|kph|mph))?$").find(t) ?: return null
        var v = m.groupValues[1].toInt()
        if (m.groupValues[2] == "mph") v = (v * 1.609344).roundToInt()
        return v.takeIf { it in 5..150 }
    }

    /** As vias da resposta da Overpass ("out tags geom"). */
    internal fun parseWays(json: String): List<Way> {
        val els = JSONObject(json).optJSONArray("elements") ?: return emptyList()
        val out = ArrayList<Way>(els.length())
        for (i in 0 until els.length()) {
            val o = els.optJSONObject(i) ?: continue
            if (o.optString("type") != "way") continue
            val geom = o.optJSONArray("geometry") ?: continue
            val lat = ArrayList<Double>(geom.length())
            val lon = ArrayList<Double>(geom.length())
            for (k in 0 until geom.length()) {
                val p = geom.optJSONObject(k) ?: continue
                if (!p.has("lat") || !p.has("lon")) continue
                lat += p.optDouble("lat")
                lon += p.optDouble("lon")
            }
            if (lat.size < 2) continue
            val tags = o.optJSONObject("tags") ?: JSONObject()
            val highway = tags.optString("highway")
            val ow = tags.optString("oneway").lowercase(Locale.ROOT)
            val oneway = when {
                ow == "yes" || ow == "1" || ow == "true" -> 1
                ow == "-1" || ow == "reverse" -> -1
                ow == "no" || ow == "false" || ow == "0" -> 0
                tags.optString("junction") == "roundabout" || tags.optString("junction") == "circular" -> 1
                highway == "motorway" -> 1
                else -> 0
            }
            out += Way(
                o.optLong("id"), highway, parseMaxspeed(tags.optString("maxspeed")),
                parseMaxspeed(tags.optString("maxspeed:forward")), parseMaxspeed(tags.optString("maxspeed:backward")),
                oneway, lat.toDoubleArray(), lon.toDoubleArray(),
            )
        }
        return out
    }

    /**
     * v85: a Overpass avisa tempo esgotado ou falta de memória com HTTP 200 e um "remark" ("runtime error: Query timed
     * out..."), com as vias faltando ou pela metade. Devolve o motivo (sem nada da consulta) ou null se a resposta vale.
     */
    internal fun overpassError(json: String): String? {
        val remark = try { JSONObject(json).optString("remark") } catch (e: Exception) { return null }
        val r = remark.lowercase(Locale.ROOT)
        return when {
            r.isBlank() -> null
            r.contains("timeout") || r.contains("timed out") -> "Overpass: tempo esgotado no servidor"
            r.contains("error") || r.contains("out of memory") -> "Overpass: erro no servidor"
            else -> null
        }
    }

    /** Rumo de A para B em graus (0 = norte, 90 = leste), com x para o leste e y para o norte. */
    private fun bearing(ax: Double, ay: Double, bx: Double, by: Double): Double {
        val b = Math.toDegrees(atan2(bx - ax, by - ay))
        return if (b < 0) b + 360.0 else b
    }

    /** Diferença entre dois rumos, de 0 a 180 graus. */
    internal fun angleDiff(a: Double, b: Double): Double = abs(((a - b) % 360.0 + 540.0) % 360.0 - 180.0)

    private fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 <= 1e-9) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** Folga para continuar na via de antes (não fica pulando entre duas vias quase à mesma distância). */
    private const val STICKY_M = 10.0
    /**
     * Quanto o custo pode passar da distância máxima (v81): uma via no sentido certo vale até a distância máxima mais
     * 15 m; uma atravessada (rumo 60° a 100° diferente) só bem perto; a contramão de mão única, nunca. Antes, num
     * cruzamento, a rua de lado podia dar o número dela por alguns segundos.
     */
    private const val ACCEPT_EXTRA_M = 15.0

    /**
     * A via em que o carro está: a mais perto (até [maxDistM]), com um custo a mais quando o rumo do carro ([heading];
     * null = parado ou sem rumo) não bate com o da via. Mão única contra o sentido quase não vale (é a outra pista da
     * rodovia). A de antes ([currentId]) fica, se estiver quase tão boa quanto a melhor.
     */
    internal fun match(a: Area, lat: Double, lon: Double, heading: Double?, maxDistM: Double, currentId: Long?): Match? {
        val px = a.x(lon)
        val py = a.y(lat)
        var best: Match? = null
        var bestCost = Double.MAX_VALUE
        var cur: Match? = null
        var curCost = Double.MAX_VALUE
        for (wi in a.ways.indices) {
            val bb = a.boxes[wi]
            if (px < bb[0] - maxDistM || px > bb[2] + maxDistM || py < bb[1] - maxDistM || py > bb[3] + maxDistM) continue
            val xs = a.xs[wi]
            val ys = a.ys[wi]
            var d = Double.MAX_VALUE
            var segBearing = 0.0
            for (i in 0 until xs.size - 1) {
                // v85: dois pontos iguais seguidos (a Overpass às vezes manda) não têm rumo: davam "norte"
                val sx = xs[i + 1] - xs[i]
                val sy = ys[i + 1] - ys[i]
                if (sx * sx + sy * sy <= 1e-6) continue
                val di = segDist(px, py, xs[i], ys[i], xs[i + 1], ys[i + 1])
                if (di < d) {
                    d = di
                    segBearing = bearing(xs[i], ys[i], xs[i + 1], ys[i + 1])
                }
            }
            if (d > maxDistM) continue
            val w = a.ways[wi]
            val raw = heading?.let { angleDiff(it, segBearing) }
            val dirDiff = when {
                raw == null -> 0.0
                w.oneway == 1 -> raw
                w.oneway == -1 -> 180.0 - raw
                else -> min(raw, 180.0 - raw)
            }
            val penalty = when {
                dirDiff < 30.0 -> 0.0
                dirDiff < 60.0 -> 10.0
                dirDiff < 100.0 -> 30.0
                else -> 80.0
            }
            val forward = raw?.let { it < 90.0 }
            val limit = when (forward) {
                true -> w.forward ?: w.maxspeed
                false -> w.backward ?: w.maxspeed
                // sem rumo: só o limite que vale nos dois sentidos
                null -> w.maxspeed ?: w.forward?.takeIf { it == w.backward }
            }
            val m = Match(w, d, forward, limit)
            val cost = d + penalty
            if (cost < bestCost) {
                bestCost = cost
                best = m
            }
            if (w.id == currentId) {
                cur = m
                curCost = cost
            }
        }
        if (cur != null && curCost <= bestCost + STICKY_M && curCost <= maxDistM + ACCEPT_EXTRA_M) return cur
        return best?.takeIf { bestCost <= maxDistM + ACCEPT_EXTRA_M }
    }

    /** Um texto da tela do Waze, com os ids da view e dos pais ("speedometer/limit_value"). */
    class Node(val ids: String, val text: String, val desc: String)

    /** v85: um texto que é só a velocidade ("80", "80 km/h"). */
    private val SPEED_ONLY = Regex("^\\s*(\\d{2,3})\\s*(?:km/?h|kph)?\\s*$", RegexOption.IGNORE_CASE)
    /** v85: o número logo depois da palavra ("limite 80", "Speed limit: 60"), não o primeiro número do texto. */
    private val AFTER_WORD = Regex("(?i)(?:limite?|velocidade m[aá]xima|max(?:imum)? speed)\\D{0,25}(\\d{2,3})(?!\\d)")

    /**
     * O limite na tela do Waze, nesta ordem:
     *  1. uma view cujo PRÓPRIO id fala de limite ("speedLimitText") com o texto só de número;
     *  2. uma view dentro de um pai cujo id fala de limite ("speed_limit/value") com o texto só de número;
     *  3. uma descrição de acessibilidade (ou texto) com "limite"/"limit": o número logo depois da palavra.
     * v85 (auditoria de 13/12): antes valia o primeiro número de qualquer texto debaixo de um id com "limit" e o primeiro
     * número de uma descrição com "limite" ("Velocidade 72 km/h, limite 80" dava 72, a velocidade do carro; "Radar a
     * 100 m, limite 60" dava 100). Null = não achou (o Waze pode mostrar só quando passa do limite).
     */
    internal fun wazeLimit(nodes: List<Node>): Int? {
        fun speedOf(s: String): Int? = SPEED_ONLY.find(s)?.groupValues?.get(1)?.toInt()?.takeIf { it in 10..150 }
        fun afterWord(s: String): Int? = AFTER_WORD.find(s)?.groupValues?.get(1)?.toInt()?.takeIf { it in 10..150 }
        for (n in nodes) {
            val own = n.ids.substringAfterLast('/').lowercase(Locale.ROOT)
            if (own.contains("limit")) (speedOf(n.text) ?: speedOf(n.desc))?.let { return it }
        }
        for (n in nodes) {
            val parents = n.ids.lowercase(Locale.ROOT).split('/').dropLast(1)
            if (parents.any { it.contains("limit") }) (speedOf(n.text) ?: speedOf(n.desc))?.let { return it }
        }
        for (n in nodes) {
            afterWord(n.desc)?.let { return it }
            afterWord(n.text)?.let { return it }
        }
        return null
    }

    /** Para o registro: só ids e números (nada de nome de rua), para entender a tela do Waze depois. */
    internal fun wazeSample(nodes: List<Node>): String = nodes.mapNotNull { n ->
        val id = n.ids.split('/').takeLast(2).joinToString("/")
        val t = n.text.trim()
        val d = n.desc.trim()
        when {
            Regex("^\\d{1,3}$").matches(t) -> "${id.ifBlank { "?" }}=$t"
            id.lowercase(Locale.ROOT).let { it.contains("speed") || it.contains("limit") } -> "$id=${(t.ifBlank { d }).take(20)}"
            else -> null
        }
    }.distinct().take(16).joinToString(", ").ifBlank { "nenhum" }

    /** Passou do limite? (a velocidade do painel do carro marca uns 2 a 3 km/h acima da real: folga de 2 km/h). */
    fun over(speed: Int?, limit: Int?): Boolean = speed != null && limit != null && speed > limit + 2

    /** O raio das vias baixadas pela velocidade: 600 m parado ou na cidade, até 2 km na estrada. */
    internal fun radiusFor(speedKmh: Double): Int = (speedKmh * 15.0).roundToInt().coerceIn(600, 2_000)

    /** Baixar de novo? Sem área, ou com o carro perto da borda (a folga cresce com a velocidade). */
    internal fun needsFetch(a: Area?, lat: Double, lon: Double, speedKmh: Double): Boolean {
        if (a == null) return true
        val margin = maxOf(300.0, speedKmh / 3.6 * 25.0)
        return a.fromCenter(lat, lon) > a.radiusM - margin
    }

    // ---------- o estado (com o carro ligado e a tela aparecendo) ----------

    private const val WAZE = "com.waze"
    private const val WAZE_FRESH_MS = 8_000L
    private const val MAP_FRESH_MS = 20_000L
    private const val WAZE_EVERY_MS = 2_000L
    private const val STATS_MS = 10 * 60_000L

    /** Uma thread para baixar o mapa (pode levar segundos) e outra para ler o Waze (a cada 2 s), sem uma esperar a outra. */
    private val fetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "limite-mapa").apply { isDaemon = true } }
    private val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "limite-waze").apply { isDaemon = true } }
    private val http = Net.client(25)
    private val ENDPOINTS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")

    @Volatile private var area: Area? = null
    @Volatile private var fetching = false
    @Volatile private var nextFetchAt = 0L
    @Volatile private var failures = 0
    @Volatile private var currentWay: Long? = null

    @Volatile private var mapKmh: Int? = null
    @Volatile private var mapAt = 0L
    @Volatile private var wazeKmh: Int? = null
    @Volatile private var wazeAt = 0L
    @Volatile private var wazeBusy = false
    @Volatile private var wazeLastTry = 0L

    @Volatile private var movingUntil = 0L

    /**
     * v85: espera um pouco antes de trocar o ritmo do GPS (liga depois de 2 s, desliga depois de 20 s): trocar de aba,
     * o pop-up abrir e fechar e o anda-e-para da cidade davam umas 56 linhas por dia no registro, cada uma pedindo o GPS
     * de novo.
     */
    internal class Hysteresis(private val onAfterMs: Long, private val offAfterMs: Long) {
        var on = false
            private set
        private var since = -1L

        @Synchronized
        fun feed(want: Boolean, now: Long): Boolean {
            if (want == on) {
                since = -1L
                return on
            }
            if (since < 0L || now < since) since = now
            if (now - since >= (if (want) onAfterMs else offAfterMs)) {
                on = want
                since = -1L
            }
            return on
        }

        @Synchronized
        fun reset() {
            on = false
            since = -1L
        }
    }

    private val fastGate = Hysteresis(onAfterMs = 2_000L, offAfterMs = 20_000L)

    // estatística para o registro (a cada 10 minutos de uso)
    @Volatile private var statsAt = 0L
    private var fetches = 0
    private var fetchBytes = 0L
    private var fetchMs = 0L
    private var fetchErrors = 0
    private var positions = 0
    private var withLimit = 0
    private var wazeReads = 0
    private var tilesBefore = 0
    private var tileBytesBefore = 0L
    private var wazeFound = 0
    @Volatile private var wazeProbe: String? = null
    @Volatile private var fetchError: String? = null

    /** A aba Estrada ou o pop-up está aparecendo, com o carro ligado (só aí vale o trabalho). */
    fun wanted(): Boolean = CarLive.carOn &&
        ((KeepAlive.screenVisible && Abas.current == Abas.ESTRADA) || (CarBubble.popupShowing && !KeepAlive.screenVisible))

    /** O limite para mostrar agora (null = sem limite conhecido). */
    fun sign(): Sign? {
        val now = SystemClock.elapsedRealtime()
        wazeKmh?.takeIf { now - wazeAt < WAZE_FRESH_MS }?.let { return Sign(it, "Waze") }
        mapKmh?.takeIf { now - mapAt < MAP_FRESH_MS }?.let { return Sign(it, "mapa") }
        return null
    }

    /**
     * v85: a posição serve para achar a via? Só com a precisão informada e de até 50 m (a da rede, de centenas de metros,
     * caía na rua do lado), e só se for nova: o GPS passivo entrega de novo as posições que o próprio app pediu.
     * [nanos] = a hora da posição pelo relógio desde que a central ligou (0 = não informada).
     */
    internal fun usableFix(hasAccuracy: Boolean, accuracy: Float, nanos: Long, lastNanos: Long): Boolean =
        hasAccuracy && accuracy in 0f..MAX_ACCURACY_M && (nanos <= 0L || nanos > lastNanos)

    private const val MAX_ACCURACY_M = 50f

    /**
     * v85: o rumo do carro para escolher a via. O do GPS, andando a mais de 2 m/s; senão, o do caminho desde a posição
     * anterior, só com o carro andando (5 km/h ou mais pelo painel; sem painel, pelo GPS), de uma posição de até 10 s
     * atrás e a 8 m ou mais (a anterior fica até o carro andar 8 m). Parado, vale o último rumo bom por 20 s. Antes,
     * parado no semáforo, o GPS pulando 8 m dava um rumo qualquer, e a rua atravessada podia ganhar da via do carro.
     */
    internal class HeadingTracker {
        private var pLat = Double.NaN
        private var pLon = Double.NaN
        private var pAt = 0L
        private var last: Double? = null
        private var lastAt = 0L

        /** [carKmh] = a velocidade do painel (null = sem leitura); [gpsSpeedMs] = a do GPS, em m/s (null = não veio). */
        @Synchronized
        fun update(lat: Double, lon: Double, now: Long, gpsBearing: Double?, gpsSpeedMs: Double?, carKmh: Double?): Double? {
            val moving: Boolean? = carKmh?.let { it >= MOVING_KMH } ?: gpsSpeedMs?.let { it * 3.6 >= MOVING_KMH }
            var h: Double? = null
            if (moving != false && gpsBearing != null && gpsSpeedMs != null && gpsSpeedMs > GPS_BEARING_MS) h = gpsBearing
            if (!pLat.isNaN() && (now - pAt > PREV_MAX_MS || now < pAt)) pLat = Double.NaN
            if (pLat.isNaN()) {
                pLat = lat
                pLon = lon
                pAt = now
            } else {
                val dx = (lon - pLon) * 111_320.0 * cos(Math.toRadians(lat))
                val dy = (lat - pLat) * 110_540.0
                if (hypot(dx, dy) >= STEP_M) {
                    if (h == null && moving != false) h = Math.toDegrees(atan2(dx, dy)).let { if (it < 0) it + 360.0 else it }
                    pLat = lat
                    pLon = lon
                    pAt = now
                }
            }
            if (h != null) {
                last = h
                lastAt = now
                return h
            }
            val l = last ?: return null
            return if (now - lastAt in 0..KEEP_MS) l else null
        }

        @Synchronized
        fun reset() {
            pLat = Double.NaN
            pLon = Double.NaN
            pAt = 0L
            last = null
            lastAt = 0L
        }

        companion object {
            const val MOVING_KMH = 5.0
            const val GPS_BEARING_MS = 2.0
            const val PREV_MAX_MS = 10_000L
            const val STEP_M = 8.0
            const val KEEP_MS = 20_000L
        }
    }

    private val headings = HeadingTracker()
    @Volatile private var lastNanos = 0L

    /** Uma posição nova (do [CarLocation], a cada 1 ou 2 s com a plaquinha na tela). Chamado na thread da tela. */
    fun onLocation(ctx: Context, l: Location) {
        if (!wanted()) return
        // v85: posição imprecisa (rede) ou repetida não serve
        val nanos = l.elapsedRealtimeNanos
        if (!usableFix(l.hasAccuracy(), l.accuracy, nanos, lastNanos)) return
        if (nanos > 0L) lastNanos = nanos
        val now = SystemClock.elapsedRealtime()
        val lat = l.latitude
        val lon = l.longitude
        // a velocidade: a maior entre a do GPS e a do painel (a do passivo, vinda do Waze, às vezes vem sem velocidade)
        val carKmh = CarLink.live?.takeIf { now - it.gotAt < 5_000L }?.speed
        val gpsMs = if (l.hasSpeed()) l.speed.toDouble() else null
        val speedKmh = maxOf((gpsMs ?: 0.0) * 3.6, carKmh ?: 0.0)
        val heading = headings.update(lat, lon, now, if (l.hasBearing()) l.bearing.toDouble() else null, gpsMs, carKmh)
        // v96: o mapa 3D da aba Estrada (as ruas por perto e o trânsito, pelo TomTom) usa a mesma posição e o mesmo rumo
        try { MapaRuas.onLocation(ctx, lat, lon, heading, speedKmh) } catch (e: Exception) { }
        // v81: o mapa guardado no carro primeiro; sem ele agora (sem internet na primeira passagem), o servidor de antes
        val off = try { MapaLimites.area(ctx, lat, lon) } catch (e: Exception) { null }
        val a: Area?
        when (off?.status) {
            MapaLimites.Status.READY -> {
                a = off.area
                if (a == null) {
                    // nenhuma via do mapa por aqui
                    currentWay = null
                    mapKmh = null
                    mapAt = now
                    return
                }
            }
            // o quadradinho está chegando (alguns segundos): a plaquinha de antes continua até ele chegar
            MapaLimites.Status.LOADING -> return
            else -> {
                a = area
                if (needsFetch(a, lat, lon, speedKmh) && !fetching && now >= nextFetchAt) fetch(lat, lon, radiusFor(speedKmh))
                if (a == null || a.fromCenter(lat, lon) > a.radiusM + 100) return
            }
        }
        val ready = a ?: return
        val acc = if (l.hasAccuracy()) l.accuracy.toDouble() else 20.0
        val m = match(ready, lat, lon, heading, (acc * 1.5).coerceIn(20.0, 45.0), currentWay)
        currentWay = m?.way?.id
        mapKmh = m?.limit
        mapAt = now
        synchronized(this) {
            positions++
            if (m?.limit != null) withLimit++
        }
    }

    private fun fetch(lat: Double, lon: Double, radius: Int) {
        fetching = true
        fetcher.execute {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val q = String.format(
                    Locale.US,
                    "[out:json][timeout:20];way(around:%d,%.5f,%.5f)[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|" +
                        "unclassified|residential|living_street|road|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)$\"];" +
                        "out tags geom qt;",
                    radius, lat, lon,
                )
                var body: String? = null
                var lastErr = ""
                for (url in ENDPOINTS) {
                    try {
                        val req = Request.Builder().url(url + "?data=" + URLEncoder.encode(q, "UTF-8"))
                            .header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)").build()
                        http.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val t = resp.body?.string()
                                // v85: tempo esgotado no servidor vem com 200 e um aviso: a resposta vem vazia ou pela metade
                                val err = t?.let { overpassError(it) }
                                if (err != null) lastErr = err else body = t
                            } else {
                                lastErr = "HTTP ${resp.code}"
                            }
                            Unit
                        }
                    } catch (e: Exception) {
                        lastErr = e.javaClass.simpleName
                    }
                    if (body != null) break
                }
                val text = body ?: throw java.io.IOException(lastErr)
                val ways = parseWays(text)
                area = Area(lat, lon, radius, ways, System.currentTimeMillis())
                failures = 0
                nextFetchAt = SystemClock.elapsedRealtime() + 10_000L
                synchronized(this) {
                    fetches++
                    fetchBytes += text.length
                    fetchMs += SystemClock.elapsedRealtime() - t0
                }
            } catch (e: Exception) {
                failures++
                fetchError = e.message ?: e.javaClass.simpleName
                // servidor ocupado ou sem internet: espera mais a cada falha (até 5 minutos)
                nextFetchAt = SystemClock.elapsedRealtime() + min(300_000L, 30_000L * (1L shl min(failures - 1, 4)))
                synchronized(this) { fetchErrors++ }
            } finally {
                fetching = false
            }
        }
    }

    /**
     * A cada leitura do painel (do [CarLive], meio segundo ou um segundo): liga ou desliga o GPS rápido, lê o Waze a cada
     * 2 s quando ele está na frente com o pop-up por cima, e escreve o resumo no registro a cada 10 minutos.
     */
    fun tick(ctx: Context, speed: Double?) {
        val app = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        val want = wanted()
        if ((speed ?: 0.0) >= 5.0) movingUntil = now + 60_000L
        // v85: com folga para ligar e desligar (o registro não enche de trocas de ritmo do GPS)
        CarLocation.setFast(app, fastGate.feed(want && now < movingUntil, now))
        if (!want) return
        if (CarBubble.popupShowing && !KeepAlive.screenVisible && !wazeBusy && now - wazeLastTry >= WAZE_EVERY_MS) {
            wazeLastTry = now
            wazeBusy = true
            reader.execute {
                try { readWaze() } catch (e: Exception) { } finally { wazeBusy = false }
            }
        }
        statsLine(now)?.let { Registro.i("limite", it) }
    }

    /** Lê o limite na tela do Waze, se ele estiver na frente. */
    private fun readWaze() {
        if (!WhatsAppSender.isRunning()) return
        val nodes = WhatsAppSender.frontNodes(WAZE) ?: return
        val v = wazeLimit(nodes)
        synchronized(this) {
            wazeReads++
            if (v != null) wazeFound++
        }
        if (v != null) {
            wazeKmh = v
            wazeAt = SystemClock.elapsedRealtime()
        } else if (wazeProbe == null) {
            // a primeira leitura sem limite fica no registro (ids e números), para ajustar a leitura depois
            wazeProbe = wazeSample(nodes)
        }
    }

    /** A linha para o registro, a cada 10 minutos de uso (null = ainda não é hora). */
    private fun statsLine(now: Long): String? {
        synchronized(this) {
            if (statsAt == 0L) {
                statsAt = now
                return null
            }
            if (now - statsAt < STATS_MS) return null
            statsAt = now
            val tiles = MapaLimites.downloadedTiles - tilesBefore
            val tileKb = (MapaLimites.downloadedBytes - tileBytesBefore) / 1024
            tilesBefore = MapaLimites.downloadedTiles
            tileBytesBefore = MapaLimites.downloadedBytes
            val line = "últimos 10 min: mapa guardado: $tiles quadradinho(s) baixado(s) ($tileKb KB)" +
                (MapaLimites.lastError?.let { ", último erro $it" } ?: "") +
                "; servidor do mapa: $fetches vez(es) (${fetchBytes / 1024} KB" +
                (if (fetchErrors > 0) ", $fetchErrors falha(s)" + (fetchError?.let { ": $it" } ?: "") else "") +
                "); via com limite em $withLimit de $positions posições; " +
                "Waze lido $wazeReads vez(es), limite achado em $wazeFound" + (wazeProbe?.let { "; tela do Waze sem o limite: $it" } ?: "")
            fetches = 0
            fetchBytes = 0
            fetchMs = 0
            fetchErrors = 0
            positions = 0
            withLimit = 0
            wazeReads = 0
            wazeFound = 0
            wazeProbe = null
            return line
        }
    }

    /** A leitura rápida parou (tela fechada ou carro desligado): GPS no ritmo de sempre. */
    fun idle(ctx: Context) {
        fastGate.reset()
        CarLocation.setFast(ctx.applicationContext, false)
    }

    /** Para os testes: esquece tudo. */
    internal fun reset() {
        area = null
        currentWay = null
        mapKmh = null
        wazeKmh = null
        mapAt = 0L
        wazeAt = 0L
        lastNanos = 0L
        headings.reset()
        fastGate.reset()
    }

    /** Para os testes: o limite do mapa e do Waze, como se tivessem acabado de ser lidos. */
    internal fun setForTest(map: Int?, waze: Int?) {
        val now = SystemClock.elapsedRealtime()
        mapKmh = map
        mapAt = if (map != null) now else 0L
        wazeKmh = waze
        wazeAt = if (waze != null) now else 0L
    }
}
