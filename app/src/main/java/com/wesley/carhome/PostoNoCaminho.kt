package com.wesley.carhome

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * O destino da rota que o Jarvis abriu no Waze (v100): para o [PostoNoCaminho] saber até onde a autonomia tem de chegar.
 * Sem destino, vale a casa. Fica só no aparelho (nunca no registro), por 12 horas ou até chegar perto dele.
 */
object Destino {
    class D(val name: String, val lat: Double, val lon: Double, val at: Long)

    private const val VALID_MS = 12 * 60 * 60_000L

    /** A rota foi aberta para este lugar (o [Brain] chama ao abrir o Waze com as coordenadas). */
    fun set(ctx: Context, name: String, lat: Double, lon: Double) {
        val clean = name.replace('|', ' ').take(80)
        Config(ctx.applicationContext).routeDest = String.format(Locale.US, "%s|%.5f|%.5f|%d", clean, lat, lon, System.currentTimeMillis())
    }

    fun clear(ctx: Context) {
        Config(ctx.applicationContext).routeDest = ""
    }

    internal fun parse(text: String, now: Long): D? {
        val p = text.split('|')
        if (p.size < 4) return null
        val lat = p[1].toDoubleOrNull() ?: return null
        val lon = p[2].toDoubleOrNull() ?: return null
        val at = p[3].toLongOrNull() ?: return null
        if (now - at !in 0..VALID_MS) return null
        return D(p[0], lat, lon, at)
    }

    /** O destino de agora; null = nenhum (ou vencido). */
    fun current(ctx: Context, now: Long = System.currentTimeMillis()): D? = parse(Config(ctx.applicationContext).routeDest, now)
}

/**
 * O posto no caminho (v100, o Mark 100): andando, quando a autonomia (tanque e bateria) não chega com folga até o destino
 * (a rota aberta pelo Jarvis ou, sem ela, a casa), o Jarvis avisa sozinho e já diz o próximo posto na rota e o último que
 * dá para alcançar com folga, e oferece colocar o próximo no Waze.
 *
 * Como: a rota de verdade vem do serviço de rotas do mapa aberto (OSRM, o mesmo da casa); os postos na rota, da busca do
 * TomTom ao longo da rota (com a chave que já está em Configurações), com no máximo 5 minutos de desvio. Sem a chave, o
 * aviso sai sem o nome do posto e a oferta é mostrar os postos perto no Waze. Confere no máximo a cada 2 minutos e só
 * pergunta a rota quando a autonomia está perto da distância. Avisa uma vez no limite e outra se passar a não dar; um
 * abastecimento (a autonomia voltando a sobrar) zera.
 *
 * Privacidade: as pontas da rota vão arredondadas a uns 100 m para o serviço de rotas; nada de posição, nome do destino ou
 * do posto no registro.
 */
object PostoNoCaminho {
    private const val CHECK_MS = 2 * 60_000L
    private const val ROUTE_EVERY_MS = 10 * 60_000L
    private const val ROUTE_EVERY_KM = 15.0
    /** A reserva que o "último com folga" deixa no tanque. */
    const val RESERVE_KM = 25
    /** No máximo isto de desvio até o posto (o TomTom aceita até 1 hora). */
    private const val MAX_DETOUR_S = 300
    /** Pontos da rota mandados ao TomTom (a rota simplificada do OSRM é afinada até isto). */
    private const val MAX_POINTS = 300
    private const val CATEGORY_PETROL = "7311"

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "posto-no-caminho").apply { isDaemon = true } }
    private val http by lazy { Net.client(15) }

    @Volatile private var lastCheck = 0L
    @Volatile private var busy = false
    /** A última rota pedida: onde, quando e o que veio. */
    private class Rota(val lat: Double, val lon: Double, val mono: Long, val km: Double, val points: List<Pair<Double, Double>>, val key: String)
    @Volatile private var rota: Rota? = null
    /** O nível já avisado para o destino (1 = no limite, 2 = não dá). */
    @Volatile private var warnedKey = ""
    @Volatile private var warnedLevel = 0

    /** Um posto na rota: o nome e a distância pela rota desde o carro (detourOffset do TomTom). */
    class Posto(val name: String, val lat: Double, val lon: Double, val offsetM: Int, val detourS: Int)

    /** O próximo posto à frente (pelo menos 1 km) e o último que dá com folga (null = nenhum). */
    internal fun pick(postos: List<Posto>, rangeKm: Int): Pair<Posto?, Posto?> {
        val ahead = postos.filter { it.offsetM >= 1_000 }.sortedBy { it.offsetM }
        val usable = (rangeKm - RESERVE_KM) * 1000
        val next = ahead.firstOrNull()
        val last = ahead.lastOrNull { it.offsetM <= usable }
        return next to last
    }

    /** O nível de agora: 0 = dá com folga, 1 = no limite, 2 = não dá. */
    internal fun level(rangeKm: Int, roadKm: Int): Int = when (Autonomia.state(rangeKm, roadKm)) {
        Autonomia.State.OK -> 0
        Autonomia.State.TIGHT -> 1
        Autonomia.State.SHORT -> 2
    }

    /** O aviso falado (termina com a pergunta). [home] = o destino é a casa. */
    internal fun message(
        level: Int, home: Boolean, rangeKm: Int, roadKm: Int, next: Posto?, last: Posto?, tomtom: Boolean, aqui: Boolean = false,
    ): String {
        val where = if (home) "em casa" else "no destino"
        val until = if (home) "casa" else "o destino"
        val head = if (level >= 2)
            "Atenção: com a autonomia de agora, uns ${CarState.num(rangeKm)} km, não dá para chegar $where: são uns ${CarState.num(roadKm)} km pela estrada."
        else
            "Atenção: até $until são uns ${CarState.num(roadKm)} km pela estrada e a autonomia é de uns ${CarState.num(rangeKm)}: está no limite."
        if (next == null) {
            return head + if (tomtom) " Não achei posto na rota com até 5 minutos de desvio. Quer que eu mostre os postos perto no Waze?"
            else " Quer que eu mostre os postos perto no Waze?"
        }
        val nextKm = (next.offsetM / 1000.0).roundToInt().coerceAtLeast(1)
        val sb = StringBuilder(head)
        sb.append(" O próximo posto na rota é o ").append(next.name).append(", daqui a uns ").append(CarState.num(nextKm)).append(" km.")
        if (last != null && last !== next && last.offsetM - next.offsetM >= 30_000) {
            sb.append(" O último que dá com folga é o ").append(last.name).append(", a uns ")
                .append(CarState.num((last.offsetM / 1000.0).roundToInt())).append(" km.")
        } else if (last == null) {
            sb.append(" Ele fica além da autonomia com folga: vá devagar até lá.")
        }
        // v130: com a rota aberta no próprio Jarvis, o posto entra nela
        sb.append(if (aqui) " Quer que eu leve você até o próximo?" else " Quer que eu coloque o próximo no Waze?")
        return sb.toString()
    }

    /** Chamado pelo vigia do carro a cada leitura completa (uma por minuto) com o carro ligado. */
    fun onReading(ctx: Context, cfg: Config, s: CarState) {
        if (!cfg.warnRoute || busy || s.on != true) return
        val now = SystemClock.elapsedRealtime()
        if (KeepAlive.recentWithin(lastCheck, now, CHECK_MS)) return
        lastCheck = now
        val app = ctx.applicationContext
        val fix = CarLocation.lastFix(app)?.takeIf { it.ageMs <= Autonomia.FRESH_FIX_MS } ?: return
        val dest = Destino.current(app)
        val home = cfg.home()
        val (dLat, dLon) = when {
            dest != null -> dest.lat to dest.lon
            home != null -> home
            else -> return
        }
        val straightKm = CarLocation.distanceM(fix.lat, fix.lon, dLat, dLon) / 1000.0
        if (dest != null && straightKm < 0.3) {
            // chegou: o destino da rota acabou (volta a valer a casa)
            Destino.clear(app)
            return
        }
        if (straightKm < 10.0) return
        val real = try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        val range = Autonomia.calc(app, s.fuel, s.evRange, real, withHome = false).range ?: return
        val key = if (dest != null) "d${dest.at}" else "casa"
        // folga de sobra mesmo pela pior estrada (o dobro da linha reta e mais 40 km): nem pergunta a rota
        if (range > straightKm * 2.0 + 40) {
            if (warnedKey == key && warnedLevel > 0) {
                Registro.i("posto no caminho", "a autonomia voltou a sobrar (${CarState.num(range)} km): avisos zerados")
                warnedLevel = 0
            }
            return
        }
        busy = true
        worker.execute {
            try {
                evaluate(app, cfg, fix, dLat, dLon, dest == null, key, range)
            } catch (e: Exception) {
                Registro.w("posto no caminho", "a conta falhou: ${e.javaClass.simpleName}")
            } finally {
                busy = false
            }
        }
    }

    private fun evaluate(app: Context, cfg: Config, fix: CarLocation.Fix, dLat: Double, dLon: Double, home: Boolean, key: String, range: Int) {
        val now = SystemClock.elapsedRealtime()
        var r = rota?.takeIf {
            it.key == key && now - it.mono < ROUTE_EVERY_MS && CarLocation.distanceM(it.lat, it.lon, fix.lat, fix.lon) / 1000.0 < ROUTE_EVERY_KM
        }
        if (r == null) {
            r = askRoute(fix.lat, fix.lon, dLat, dLon, key) ?: return
            rota = r
        }
        // a rota foi pedida de onde o carro estava: desconta o que ele andou desde então
        val moved = CarLocation.distanceM(r.lat, r.lon, fix.lat, fix.lon) / 1000.0
        val roadKm = (r.km - moved).roundToInt().coerceAtLeast(0)
        val lvl = level(range, roadKm)
        if (warnedKey != key) {
            warnedKey = key
            warnedLevel = 0
        }
        if (lvl == 0) {
            if (warnedLevel > 0) Registro.i("posto no caminho", "dá para chegar de novo (sobram ${CarState.num(range - roadKm)} km): avisos zerados")
            warnedLevel = 0
            return
        }
        if (lvl <= warnedLevel) return
        warnedLevel = lvl
        val tomtom = cfg.tomtomKey.isNotBlank()
        val postos = if (tomtom) try { searchAlong(cfg.tomtomKey, r.points) } catch (e: Exception) {
            Registro.w("posto no caminho", "a busca de postos do TomTom falhou: ${e.javaClass.simpleName}")
            null
        } else null
        val (next, last) = pick(postos.orEmpty(), range)
        val text = message(lvl, home, range, roadKm, next, last, tomtom && postos != null, aqui = Navegador.ativo)
        Registro.i(
            "posto no caminho",
            (if (lvl >= 2) "não dá" else "no limite") + ": autonomia ${CarState.num(range)} km, ${if (home) "casa" else "destino"} a ${CarState.num(roadKm)} km pela estrada; " +
                (postos?.let { "${it.size} postos na rota" + (next?.let { n -> ", o próximo a ${(n.offsetM / 1000.0).roundToInt()} km" } ?: "") } ?: "sem a busca de postos"),
        )
        Brain.reload(app)
        val target = next
        if (target != null) {
            Brain.askConfirm(text, close = false) { openWaze(app, target) }
        } else {
            Brain.askConfirm(text, close = false) { Brain.doShowOnMap("posto de combustível") }
        }
        Handler(Looper.getMainLooper()).post { OverlayService.ask(app, text) }
    }

    /** Leva até o posto: pela rota do Jarvis, se ela está aberta (v130), ou pelo Waze. */
    private fun openWaze(app: Context, p: Posto): String {
        if (Navegador.ativo) {
            val r = Navegador.iniciar(app, Navegador.Alvo(p.name, p.lat, p.lon), "posto no caminho")
            if (r.ok) return "${r.frase} Depois de abastecer, é só pedir a rota de novo."
        }
        return noWaze(app, p)
    }

    private fun noWaze(app: Context, p: Posto): String = try {
        val uri = String.format(Locale.US, "waze://?ll=%.6f,%.6f&navigate=yes", p.lat, p.lon)
        app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.waze").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Registro.i("posto no caminho", "posto colocado no Waze")
        "Coloquei o ${p.name} no Waze. Depois de abastecer, é só pedir a rota de novo."
    } catch (e: Exception) {
        "Não consegui abrir o Waze: ${e.javaClass.simpleName}."
    }

    private fun round3(v: Double) = Math.round(v * 1000.0) / 1000.0

    /** A rota de verdade (OSRM): os km e os pontos (simplificados). null = sem resposta. */
    private fun askRoute(lat: Double, lon: Double, dLat: Double, dLon: Double, key: String): Rota? {
        val path = String.format(
            Locale.US, "%.3f,%.3f;%.3f,%.3f?overview=simplified&geometries=geojson&alternatives=false&steps=false",
            round3(lon), round3(lat), round3(dLon), round3(dLat),
        )
        for (base in ROUTES) {
            try {
                val req = Request.Builder().url(base + path).header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)").build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = parseRoute(resp.body?.string().orEmpty())
                        if (parsed != null) return Rota(lat, lon, SystemClock.elapsedRealtime(), parsed.first / 1000.0, parsed.second, key)
                    }
                }
            } catch (e: Exception) { }
        }
        Registro.w("posto no caminho", "sem resposta do serviço de rotas")
        return null
    }

    private val ROUTES = listOf(
        "https://router.project-osrm.org/route/v1/driving/",
        "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
    )

    /** Os metros e os pontos (lat, lon) da primeira rota da resposta do OSRM; null = sem rota. */
    internal fun parseRoute(json: String): Pair<Double, List<Pair<Double, Double>>>? = try {
        val o = JSONObject(json)
        if (o.optString("code") != "Ok") null else {
            val route = o.optJSONArray("routes")?.optJSONObject(0)
            val meters = route?.optDouble("distance")?.takeIf { !it.isNaN() && it > 0 }
            val coords = route?.optJSONObject("geometry")?.optJSONArray("coordinates")
            if (meters == null || coords == null || coords.length() < 2) null
            else meters to List(coords.length()) { i -> coords.getJSONArray(i).let { it.getDouble(1) to it.getDouble(0) } }
        }
    } catch (e: Exception) {
        null
    }

    /** No máximo [max] pontos, sempre com o primeiro e o último. */
    internal fun thin(points: List<Pair<Double, Double>>, max: Int = MAX_POINTS): List<Pair<Double, Double>> {
        if (points.size <= max) return points
        val step = (points.size - 1).toDouble() / (max - 1)
        return List(max) { i -> points[(i * step).roundToInt().coerceIn(0, points.size - 1)] }
    }

    /** O corpo da busca ao longo da rota. */
    internal fun body(points: List<Pair<Double, Double>>): String {
        val a = JSONArray()
        for ((lat, lon) in thin(points)) a.put(JSONObject().put("lat", lat).put("lon", lon))
        return JSONObject().put("route", JSONObject().put("points", a)).toString()
    }

    /** Os postos da resposta do TomTom (nome, posição, distância pela rota). */
    internal fun parsePostos(json: String): List<Posto> {
        val out = ArrayList<Posto>()
        val results = JSONObject(json).optJSONArray("results") ?: return out
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val pos = r.optJSONObject("position") ?: continue
            val poi = r.optJSONObject("poi")
            val brand = poi?.optJSONArray("brands")?.optJSONObject(0)?.optString("name").orEmpty()
            val name = poi?.optString("name").orEmpty().ifBlank { brand }.ifBlank { "posto" }
            if (!r.has("detourOffset")) continue
            out += Posto(name.trim(), pos.optDouble("lat"), pos.optDouble("lon"), r.optInt("detourOffset"), r.optInt("detourTime"))
        }
        return out
    }

    /** Os postos ao longo da rota (TomTom), em ordem pela rota. A URL (com a chave) nunca vai para o registro. */
    private fun searchAlong(key: String, points: List<Pair<Double, Double>>): List<Posto> {
        val url = "https://api.tomtom.com/search/2/searchAlongRoute/petrol%20station.json?key=" + Uri.encode(key) +
            "&maxDetourTime=$MAX_DETOUR_S&limit=20&categorySet=$CATEGORY_PETROL&detourOffset=true&sortBy=detourOffset"
        val req = Request.Builder().url(url)
            .post(body(points).toRequestBody("application/json".toMediaType()))
            .header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code}")
            return parsePostos(resp.body?.string().orEmpty())
        }
    }

    /** Para os testes. */
    internal fun resetForTest() {
        lastCheck = 0L
        busy = false
        rota = null
        warnedKey = ""
        warnedLevel = 0
    }
}
