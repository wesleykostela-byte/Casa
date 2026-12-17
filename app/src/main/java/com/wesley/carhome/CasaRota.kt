package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * A distância até em casa pela estrada de verdade (v81). Antes era a linha reta vezes 1,3, e em 13/12, em Cuiabá, essa
 * estimativa ajudou a dizer "280 km de sobra" quando não havia. Agora o Jarvis pergunta a rota até em casa a um serviço
 * gratuito de rotas do mapa aberto (OSRM) de vez em quando (a cada 15 km andados ou 20 minutos) e guarda a relação
 * estrada / linha reta; entre uma pergunta e outra, aplica essa relação à linha reta de agora. Sem internet, ou antes da
 * primeira resposta, volta para a linha reta vezes 1,3 (e a tela diz que é estimativa).
 *
 * Privacidade: as duas pontas vão arredondadas a uns 100 m; nada de posição no registro.
 */
object CasaRota {
    /** A estimativa de sempre: a estrada é uns 30% mais longa que a linha reta. */
    const val FALLBACK_FACTOR = 1.3
    /** Perto de casa não precisa perguntar (e a linha reta já serve). */
    private const val MIN_ASK_KM = 3.0
    private const val ASK_EVERY_KM = 15.0
    private const val ASK_EVERY_MS = 20 * 60_000L
    /** A relação vale até o carro andar isto desde a pergunta (depois, só como estimativa até a próxima resposta). */
    private const val VALID_KM = 60.0
    private const val FAIL_WAIT_MS = 5 * 60_000L

    private val ENDPOINTS = listOf(
        "https://router.project-osrm.org/route/v1/driving/",
        "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
    )

    /**
     * O que a tela mostra: os km até em casa e se vieram da rota de verdade. [staleMin] (v85) = a posição usada é velha
     * (de tantos minutos atrás): longe de casa o GPS entrega uma posição por hora, e a conta usava ela como se fosse agora.
     */
    class Est(val km: Int, val measured: Boolean, val staleMin: Int? = null)

    private class Answer(val ratio: Double, val lat: Double, val lon: Double, val mono: Long, val roadKm: Double)

    @Volatile private var last: Answer? = null
    @Volatile private var asking = false
    @Volatile private var failedAt = 0L
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "rota-casa").apply { isDaemon = true } }
    private val http by lazy { Net.client(15) }

    /**
     * Os km até em casa pela estrada, do carro em ([lat], [lon]) até a casa ([home]). Usa a última rota perguntada (se
     * o carro não andou demais desde ela) e pergunta de novo em segundo plano quando é hora. [canAsk] = false (v85): só
     * a conta, sem perguntar (a posição é velha; o serviço de rotas não recebe um lugar onde o carro já não está).
     */
    fun km(ctx: Context, home: Pair<Double, Double>, lat: Double, lon: Double, canAsk: Boolean = true): Est {
        val straightKm = CarLocation.distanceM(home.first, home.second, lat, lon) / 1000.0
        val a = last ?: loadSaved(ctx)
        val moved = a?.let { CarLocation.distanceM(it.lat, it.lon, lat, lon) / 1000.0 }
        val fresh = a != null && moved != null && moved <= VALID_KM
        if (canAsk && straightKm >= MIN_ASK_KM && due(a, moved)) ask(ctx.applicationContext, home, lat, lon, straightKm)
        return if (fresh && straightKm >= MIN_ASK_KM) Est((straightKm * a!!.ratio).roundToInt(), true)
        else Est((straightKm * FALLBACK_FACTOR).roundToInt(), false)
    }

    private fun due(a: Answer?, moved: Double?): Boolean {
        if (asking) return false
        val now = SystemClock.elapsedRealtime()
        if (failedAt != 0L && now - failedAt < FAIL_WAIT_MS) return false
        if (a == null || moved == null) return true
        return moved >= ASK_EVERY_KM || now - a.mono >= ASK_EVERY_MS
    }

    private fun round3(v: Double) = Math.round(v * 1000.0) / 1000.0

    private fun ask(app: Context, home: Pair<Double, Double>, lat: Double, lon: Double, straightKm: Double) {
        asking = true
        worker.execute {
            try {
                // v106 (auditoria SEG-10): a casa vai aos servidores públicos de rota com 2 casas (uns 1 km), não 3: para a
                // distância pela estrada até em casa isso não muda nada que importe
                val path = String.format(
                    Locale.US, "%.3f,%.3f;%.2f,%.2f?overview=false&alternatives=false&steps=false",
                    round3(lon), round3(lat), home.second, home.first,
                )
                var meters: Double? = null
                var err = ""
                for (base in ENDPOINTS) {
                    try {
                        val req = Request.Builder().url(base + path).header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)").build()
                        http.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) meters = parseMeters(resp.body?.string().orEmpty()) else err = "HTTP ${resp.code}"
                            Unit
                        }
                    } catch (e: Exception) {
                        err = e.javaClass.simpleName
                    }
                    if (meters != null) break
                }
                val m = meters
                if (m == null) {
                    failedAt = SystemClock.elapsedRealtime()
                    Registro.w("rota de casa", "sem resposta do serviço de rotas ($err); fica a estimativa")
                    return@execute
                }
                val ratio = ratioOf(m / 1000.0, straightKm)
                val a = Answer(ratio, lat, lon, SystemClock.elapsedRealtime(), m / 1000.0)
                last = a
                failedAt = 0L
                save(app, a)
                Registro.i("rota de casa", "${(m / 1000.0).roundToInt()} km pela estrada (${CarState.dec(ratio)} vezes a linha reta)")
            } finally {
                asking = false
            }
        }
    }

    /** Os metros da primeira rota na resposta do OSRM; null = sem rota. */
    internal fun parseMeters(json: String): Double? = try {
        val o = JSONObject(json)
        if (o.optString("code") != "Ok") null
        else o.optJSONArray("routes")?.optJSONObject(0)?.optDouble("distance")?.takeIf { !it.isNaN() && it > 0 }
    } catch (e: Exception) {
        null
    }

    /** Estrada / linha reta, dentro do razoável (de 1 a 3 vezes); perto de casa (linha reta curta), 1,3. */
    internal fun ratioOf(roadKm: Double, straightKm: Double): Double =
        if (straightKm < 0.5) FALLBACK_FACTOR else (roadKm / straightKm).coerceIn(1.0, 3.0)

    // a última resposta fica guardada (a central fecha o app a cada desligada): relação e onde foi perguntada, a uns 1 km
    private fun save(app: Context, a: Answer) {
        try {
            Config(app).homeRoute = String.format(Locale.US, "%.4f,%.2f,%.2f,%d", a.ratio, a.lat, a.lon, System.currentTimeMillis())
        } catch (e: Exception) { }
    }

    private fun loadSaved(ctx: Context): Answer? = try {
        val p = Config(ctx.applicationContext).homeRoute.split(',')
        if (p.size < 4) null else {
            val age = System.currentTimeMillis() - p[3].toLong()
            // guardada há mais de 6 horas: provavelmente outra viagem (v85: e o relógio que voltou não a faz "do futuro")
            if (age !in 0..6 * 60 * 60_000L) null
            else Answer(p[0].toDouble(), p[1].toDouble(), p[2].toDouble(), SystemClock.elapsedRealtime() - age, 0.0).also { last = it }
        }
    } catch (e: Exception) {
        null
    }

    /** Para os testes: esquece a última rota. */
    internal fun forget() {
        last = null
        failedAt = 0L
    }
}
