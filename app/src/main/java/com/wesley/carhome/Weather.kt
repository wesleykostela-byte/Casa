package com.wesley.carhome

import okhttp3.Request
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Tempo agora e previsão das próximas horas e dias, pelo Open-Meteo (grátis e sem chave para uso
 * pessoal), na posição do carro ou numa cidade. A previsão do carro vale 30 minutos (ou até o carro andar 20 km) e
 * fica guardada no aparelho: a central reabre o app várias vezes por dia e cada abertura buscava de novo (v70).
 */
object Weather {

    class Now(val temp: Double, val feels: Double, val code: Int, val isDay: Boolean, val humidity: Int, val windKmh: Double)
    class Hour(val time: Long, val temp: Double, val rainChance: Int, val code: Int)
    class Day(val time: Long, val max: Double, val min: Double, val rainChance: Int, val rainMm: Double, val code: Int)
    class Forecast(
        val lat: Double,
        val lon: Double,
        val place: String?,
        val at: Long,
        val now: Now,
        val hours: List<Hour>,
        val days: List<Day>,
    )

    private val http = Net.client(10)
    @Volatile private var carCache: Forecast? = null
    @Volatile private var dir: java.io.File? = null
    @Volatile private var savedRead = false

    /** Quanto tempo a previsão do carro vale e quanto o carro pode andar antes de buscar outra. */
    const val MAX_AGE_MS = 30 * 60_000L
    const val MAX_MOVE_M = 20_000f
    private const val FILE = "tempo-do-carro.json"

    /** Onde guardar a previsão (chamado quando o app abre). */
    fun init(ctx: android.content.Context) {
        dir = try { ctx.applicationContext.filesDir } catch (e: Throwable) { dir }
    }

    /** A última previsão de onde o carro está, se houver (não busca nada; a guardada no aparelho vale até 3 horas). */
    fun cached(): Forecast? = carCache ?: loadSaved()?.also { carCache = it }

    /** A previsão guardada ainda serve para [lat], [lon]? (até 30 minutos e 20 km) */
    fun stillGood(c: Forecast?, lat: Double, lon: Double, now: Long = System.currentTimeMillis()): Boolean =
        c != null && now - c.at in 0 until MAX_AGE_MS && CarLocation.distanceM(c.lat, c.lon, lat, lon) < MAX_MOVE_M

    /** Previsão onde o carro está. Reaproveita a guardada se tiver menos de [maxAgeMs] e for a menos de 20 km. */
    fun forCar(lat: Double, lon: Double, place: String?, maxAgeMs: Long = MAX_AGE_MS): Forecast {
        val c = cached()
        val now = System.currentTimeMillis()
        // (v85: idade negativa, do relógio que voltou, não conta como nova)
        if (c != null && stillGood(c, lat, lon, now) && now - c.at in 0 until maxAgeMs) return c
        // o nome do lugar só é reaproveitado bem perto (a 20 km já pode ser outra cidade)
        val near = c != null && CarLocation.distanceM(c.lat, c.lon, lat, lon) < 5000f
        return keep(download(lat, lon), lat, lon, place ?: (if (near) c?.place else null))
    }

    /** Lê a resposta do serviço, passa a usar e guarda no aparelho. */
    internal fun keep(raw: JSONObject, lat: Double, lon: Double, place: String?): Forecast {
        val f = parse(raw, lat, lon, place)
        carCache = f
        save(raw, f)
        return f
    }

    /** Esquece a previsão da memória (como o app reaberto); a guardada no aparelho continua. Para os testes. */
    internal fun dropMemory() {
        carCache = null
        savedRead = false
    }

    private fun save(raw: JSONObject, f: Forecast) {
        val d = dir ?: return
        try {
            val o = JSONObject().put("at", f.at).put("lat", f.lat).put("lon", f.lon).put("place", f.place ?: "").put("body", raw)
            val tmp = java.io.File(d, "$FILE.tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(java.io.File(d, FILE))
        } catch (e: Exception) { }
    }

    private fun loadSaved(): Forecast? {
        if (savedRead) return null
        savedRead = true
        val d = dir ?: return null
        return try {
            val file = java.io.File(d, FILE)
            if (!file.exists()) return null
            val o = JSONObject(file.readText())
            val at = o.getLong("at")
            val now = System.currentTimeMillis()
            if (now - at !in 0 until 3 * 60 * 60_000L) return null
            val f = parse(o.getJSONObject("body"), o.getDouble("lat"), o.getDouble("lon"), o.optString("place").ifBlank { null }, now)
            Forecast(f.lat, f.lon, f.place, at, f.now, f.hours, f.days)
        } catch (e: Exception) {
            null
        }
    }

    /** Busca a previsão para um ponto (sem guardar). */
    fun fetch(lat: Double, lon: Double, place: String?): Forecast = parse(download(lat, lon, place), lat, lon, place)

    /**
     * O endereço do pedido (separado para os testes). v85: a posição vai com 2 casas (uns 1 km, o bastante para o tempo)
     * e o fuso é o da central, não o do lugar ("auto"): os dias da previsão começam à meia-noite do fuso de quem lê, e
     * "Hoje" na tela é o hoje da central.
     */
    internal fun url(lat: Double, lon: Double, zone: String = java.util.TimeZone.getDefault().id): String = String.format(
        Locale.US,
        "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,is_day,weather_code,wind_speed_10m" +
            "&hourly=temperature_2m,precipitation_probability,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum" +
            "&timezone=%s&timeformat=unixtime&forecast_days=7",
        lat, lon, java.net.URLEncoder.encode(zone.ifBlank { "auto" }, "UTF-8"),
    )

    private fun download(lat: Double, lon: Double, place: String? = null): JSONObject {
        val req = Request.Builder().url(url(lat, lon)).header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)").build()
        // v85: a duração pelo relógio desde que a central ligou (o comum pulou uma hora no meio de um pedido em 13/12:
        // "3596100 ms" numa chamada que leva no máximo 10 s)
        val started = android.os.SystemClock.elapsedRealtime()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw java.io.IOException("o serviço do tempo respondeu ${resp.code}")
            val o = JSONObject(body)
            val c = o.optJSONObject("current")
            Registro.i(
                "tempo",
                "previsão de ${place ?: "onde o carro está"}: " +
                    (if (c != null) "${temp(c.optDouble("temperature_2m"))}, ${describe(c.optInt("weather_code", -1))} " else "") +
                    "(${android.os.SystemClock.elapsedRealtime() - started} ms)",
            )
            return o
        }
    }

    /** Lê a resposta do Open-Meteo (pedida com timeformat=unixtime). */
    fun parse(o: JSONObject, lat: Double, lon: Double, place: String?, now: Long = System.currentTimeMillis()): Forecast {
        val c = o.getJSONObject("current")
        val current = Now(
            temp = c.optDouble("temperature_2m"),
            feels = c.optDouble("apparent_temperature", c.optDouble("temperature_2m")),
            code = c.optInt("weather_code", -1),
            isDay = c.optInt("is_day", 1) == 1,
            humidity = c.optInt("relative_humidity_2m", -1),
            windKmh = c.optDouble("wind_speed_10m", 0.0),
        )
        val hours = ArrayList<Hour>()
        o.optJSONObject("hourly")?.let { h ->
            val time = h.getJSONArray("time")
            val temp = h.optJSONArray("temperature_2m")
            val rain = h.optJSONArray("precipitation_probability")
            val code = h.optJSONArray("weather_code")
            for (i in 0 until time.length()) {
                val t = time.getLong(i) * 1000
                if (t <= now - 3_600_000L) continue   // a hora em andamento entra
                hours += Hour(t, temp?.optDouble(i) ?: Double.NaN, rain?.optInt(i, 0) ?: 0, code?.optInt(i, -1) ?: -1)
                if (hours.size >= 24) break
            }
        }
        val days = ArrayList<Day>()
        o.optJSONObject("daily")?.let { d ->
            val time = d.getJSONArray("time")
            val max = d.optJSONArray("temperature_2m_max")
            val min = d.optJSONArray("temperature_2m_min")
            val rain = d.optJSONArray("precipitation_probability_max")
            val mm = d.optJSONArray("precipitation_sum")
            val code = d.optJSONArray("weather_code")
            for (i in 0 until time.length()) {
                days += Day(
                    time.getLong(i) * 1000,
                    max?.optDouble(i) ?: Double.NaN,
                    min?.optDouble(i) ?: Double.NaN,
                    rain?.optInt(i, 0) ?: 0,
                    mm?.optDouble(i, 0.0) ?: 0.0,
                    code?.optInt(i, -1) ?: -1,
                )
            }
        }
        return Forecast(lat, lon, place, now, current, hours, days)
    }

    /** Código do tempo (padrão da OMM, usado pelo Open-Meteo) em português. */
    fun describe(code: Int): String = when (code) {
        0 -> "céu limpo"
        1 -> "quase sem nuvens"
        2 -> "parcialmente nublado"
        3 -> "nublado"
        45, 48 -> "neblina"
        51, 53, 55 -> "garoa"
        56, 57 -> "garoa gelada"
        61 -> "chuva fraca"
        63 -> "chuva"
        65 -> "chuva forte"
        66, 67 -> "chuva gelada"
        71, 73, 75, 77, 85, 86 -> "neve"
        80 -> "pancadas de chuva fracas"
        81 -> "pancadas de chuva"
        82 -> "temporal"
        95 -> "trovoada"
        96, 99 -> "trovoada com granizo"
        else -> "tempo indefinido"
    }

    /** Versão curta, para a barra de cima. */
    fun shortDescribe(code: Int): String = when (code) {
        0, 1 -> "céu limpo"
        2 -> "poucas nuvens"
        3 -> "nublado"
        45, 48 -> "neblina"
        51, 53, 55, 56, 57 -> "garoa"
        65, 82 -> "chuva forte"
        61, 63, 66, 67, 80, 81 -> "chuva"
        95, 96, 99 -> "trovoada"
        71, 73, 75, 77, 85, 86 -> "neve"
        else -> "tempo"
    }

    /** "27°" */
    fun temp(v: Double): String = if (v.isNaN()) "–" else "${Math.round(v)}°"

    /** "27°, nublado", para a barra de cima. */
    fun chip(f: Forecast): String = "${temp(f.now.temp)}, ${shortDescribe(f.now.code)}"

    private val WEEKDAY = arrayOf("domingo", "segunda", "terça", "quarta", "quinta", "sexta", "sábado")

    /** "Hoje", "Amanhã", "Sábado" (pelo dia da previsão). */
    fun dayName(time: Long, now: Long = System.currentTimeMillis()): String {
        val d = Calendar.getInstance().apply { timeInMillis = time }
        val t = Calendar.getInstance().apply { timeInMillis = now }
        if (sameDay(d, t)) return "Hoje"
        t.add(Calendar.DAY_OF_YEAR, 1)
        if (sameDay(d, t)) return "Amanhã"
        return WEEKDAY[d.get(Calendar.DAY_OF_WEEK) - 1].replaceFirstChar { it.uppercase() }
    }

    private fun sameDay(a: Calendar, b: Calendar) =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    /** "14h" */
    fun hourName(time: Long): String = "${Calendar.getInstance().apply { timeInMillis = time }.get(Calendar.HOUR_OF_DAY)}h"

    /** Resumo para o Claude responder qualquer pergunta de tempo (agora, nas próximas horas, nos próximos dias). */
    fun summary(f: Forecast, now: Long = System.currentTimeMillis()): String {
        val br = Locale("pt", "BR")
        val sb = StringBuilder()
        val where = f.place ?: "onde o carro está"
        sb.append("Tempo em ").append(where).append(" agora (").append(Fmt.clock(f.at)).append("): ")
            .append(temp(f.now.temp)).append("C, ").append(describe(f.now.code))
            .append(", sensação ").append(temp(f.now.feels)).append("C")
        if (f.now.humidity >= 0) sb.append(", umidade ").append(f.now.humidity).append('%')
        sb.append(", vento ").append(Math.round(f.now.windKmh)).append(" km/h.\n")
        if (f.hours.isNotEmpty()) {
            sb.append("Próximas horas: ")
                .append(
                    f.hours.take(12).joinToString("; ") {
                        "${hourName(it.time)} ${temp(it.temp)}C, ${shortDescribe(it.code)} (chance de chuva ${it.rainChance}%)"
                    },
                )
                .append(".\n")
        }
        for (d in f.days) {
            val date = java.text.SimpleDateFormat("dd/MM", br).format(java.util.Date(d.time))
            sb.append(dayName(d.time, now)).append(" (").append(date).append("): ").append(describe(d.code))
                .append(", máxima ").append(temp(d.max)).append("C, mínima ").append(temp(d.min)).append("C, chance de chuva ")
                .append(d.rainChance).append('%')
            if (d.rainMm >= 0.5) sb.append(", ").append(String.format(br, "%.0f", d.rainMm)).append(" mm")
            sb.append(".\n")
        }
        return sb.toString().trim()
    }
}
