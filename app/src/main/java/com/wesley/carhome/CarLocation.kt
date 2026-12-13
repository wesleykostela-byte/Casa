package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Onde o carro está AGORA.
 *
 * O app acompanha o GPS em segundo plano (enquanto o serviço fixo roda), então a posição quase
 * sempre já está pronta quando você pergunta algo. Se não estiver, pede uma posição nova a todos os
 * provedores ao mesmo tempo e espera pouco (por padrão até 3 s); por fim usa a última conhecida,
 * se for recente. O nome da cidade é guardado para não consultar de novo a cada pergunta.
 * Guarda em Config.lastLocation o que aconteceu.
 */
object CarLocation {
    data class Here(val lat: Double, val lon: Double, val city: String?, val region: String?, val street: String?)

    @Volatile private var latest: Location? = null
    @Volatile private var tracking = false
    @Volatile private var lastHere: Here? = null
    @Volatile private var lastHereAt = 0L
    @Volatile private var lastFailAt = 0L
    @Volatile private var naming = false
    @Volatile private var appCtx: Context? = null
    /** Quando chegou a última posição (relógio desde que a central ligou), por qualquer caminho. */
    @Volatile private var lastOfferAt = 0L
    @Volatile private var lastRestartAt = 0L
    @Volatile private var misses = 0
    @Volatile private var freshening = false

    /**
     * Esperando a primeira posição desde que o app abriu ou o carro ligou (relógio desde que a central ligou; 0 = não
     * está esperando). Até a v73 o registro dizia "sem posição nova há 63144 s" quando o app ainda não tinha recebido
     * nenhuma: era o tempo desde que a central ligou, não desde a última posição (13/12, 09:54).
     */
    @Volatile private var waitingSince = 0L
    @Volatile private var waitingFor = "o app abrir"
    private val exec = Executors.newCachedThreadPool()
    @Volatile private var cfg: Config? = null

    /** Ritmo pedido agora ao GPS, em ms (0 = ainda não pediu). */
    @Volatile private var gpsMs = 0L

    /** O ritmo pela distância de casa ([rateFor]), sem a pressa da plaquinha de velocidade (0 = ainda não calculado). */
    @Volatile private var baseMs = 0L

    /**
     * v79: com a plaquinha de velocidade na tela (aba Estrada ou pop-up, carro andando), o GPS entrega a posição a cada
     * 2 s mesmo longe de casa ([Limite]); fora disso, volta ao ritmo de sempre.
     */
    const val FAST_MS = 2_000L
    @Volatile private var fast = false

    /** Perto de casa o GPS entrega a posição a cada segundo; longe, a cada 5 s. */
    const val NEAR_HOME_M = 1500f
    /** Volta ao ritmo de longe só depois desta distância (folga para não ficar trocando na divisa). */
    const val FAR_AGAIN_M = 1800f
    const val NEAR_MS = 1_000L
    const val FAR_MS = 5_000L

    /**
     * Viagem (pedido do Wesley, 12/12): a 50 km de casa ou mais, uma posição a cada 10 minutos; a 200 km ou mais, a
     * cada hora. A hora só começa em 200 km para a chegada nunca ser pulada: a 130 km/h, em uma hora o carro anda
     * 130 km e ainda fica a mais de 60 km de casa, onde já vale o ritmo de 10 minutos (e, em 10 minutos, uns 22 km).
     * Na volta, com 2 km e 5 km de folga para não ficar trocando na divisa.
     */
    const val TRIP_M = 50_000f
    const val TRIP_BACK_M = 48_000f
    const val LONG_TRIP_M = 200_000f
    const val LONG_TRIP_BACK_M = 195_000f
    const val TRIP_MS = 10 * 60_000L
    const val LONG_TRIP_MS = 60 * 60_000L

    /**
     * A tela se inscreve aqui para atualizar a distância de casa assim que chega posição nova
     * (antes ela só relia a cada 30 s, e a distância pulava de 400 em 400 m).
     */
    @Volatile var onMove: (() -> Unit)? = null

    /**
     * O ritmo do GPS para esta distância de casa: a cada segundo até 1,5 km; a cada 5 s a partir de 1,8 km; a cada
     * 10 minutos a partir de 50 km; a cada hora a partir de 200 km. Nas folgas (1,5 a 1,8 km, 48 a 50 km, 195 a
     * 200 km) mantém o ritmo de antes.
     */
    internal fun rateFor(distanceM: Float?, current: Long): Long = when {
        distanceM == null -> FAR_MS
        distanceM <= NEAR_HOME_M -> NEAR_MS
        distanceM >= LONG_TRIP_M -> LONG_TRIP_MS
        distanceM >= LONG_TRIP_BACK_M && current == LONG_TRIP_MS -> LONG_TRIP_MS
        distanceM >= TRIP_M -> TRIP_MS
        distanceM >= TRIP_BACK_M && current >= TRIP_MS -> TRIP_MS
        distanceM >= FAR_AGAIN_M -> FAR_MS
        current == NEAR_MS -> NEAR_MS
        else -> FAR_MS
    }

    /** Quando a última posição foi usada para as contas (relógio desde que a central ligou). */
    @Volatile private var lastUsedAt = 0L

    /**
     * Esta posição entra nas contas (portão, distância na tela, nome da cidade)? Sempre, até 50 km de casa. Mais longe,
     * só uma a cada 10 minutos (ou a cada hora): as do Waze continuam chegando de graça a cada segundo, e só ficam
     * guardadas como a mais nova, para o "onde estou" e o portão.
     */
    internal fun useNow(rateMs: Long, sinceLastUseMs: Long): Boolean = rateMs < TRIP_MS || sinceLastUseMs >= rateMs - 5_000L

    /** Distância de casa desta posição (null = casa não salva). */
    private fun homeDistance(l: Location): Float? {
        val c = cfg ?: appCtx?.let { Config(it) }?.also { cfg = it } ?: return null
        val home = c.home() ?: return null
        return distanceM(home.first, home.second, l.latitude, l.longitude)
    }

    private val tracker = object : LocationListener {
        override fun onLocationChanged(location: Location) { offer(location) }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Idade da posição, pelo relógio desde que a central ligou (não depende do horário do carro). */
    private fun ageMs(l: Location): Long =
        (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000

    private fun offer(l: Location) {
        val now = SystemClock.elapsedRealtime()
        lastOfferAt = now
        misses = 0
        // a primeira posição depois de abrir ou de ligar o carro: só vai para o registro quando demorou (10 s ou mais)
        val since = waitingSince
        if (since != 0L) {
            waitingSince = 0L
            val secs = (now - since) / 1000
            if (secs >= 10) Registro.i("localização", "primeira posição $secs s depois de $waitingFor")
        }
        val cur = latest
        if (cur == null || ageMs(l) <= ageMs(cur) || (ageMs(l) - ageMs(cur) < 5_000 && l.accuracy < cur.accuracy)) latest = l
        // a posição boa mais nova fica guardada com o hodômetro, para a trava do portão sem GPS (v77)
        if (ageMs(l) < 60_000L) remember(l)
        // v79: a plaquinha de velocidade usa toda posição (ela mesma não faz nada sem a tela aparecendo)
        appCtx?.let { c -> try { Limite.onLocation(c, l) } catch (e: Exception) { } }
        // viagem (50 km ou mais de casa): as contas só a cada 10 minutos ou a cada hora
        if (lastUsedAt != 0L && !useNow(if (baseMs != 0L) baseMs else gpsMs, now - lastUsedAt)) return
        lastUsedAt = now
        // chegando ou saindo de casa: o vigia decide se pergunta algo sobre o portão
        appCtx?.let { c ->
            try {
                HomeWatch.onLocation(c, l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else 100f)
            } catch (e: Exception) { }
            // perto de casa, GPS a cada segundo; longe, a cada 5 s; em viagem, a cada 10 minutos ou a cada hora
            try {
                val base = rateFor(homeDistance(l), if (baseMs != 0L) baseMs else gpsMs)
                baseMs = base
                val want = if (fast) minOf(base, FAST_MS) else base
                if (tracking && gpsMs != 0L && want != gpsMs) setGpsRate(c, want)
            } catch (e: Exception) { }
        }
        try { onMove?.invoke() } catch (e: Exception) { }
        // andou mais de 1 km desde o último nome de cidade: atualiza o nome em segundo plano
        val prev = lastHere
        val ctx = appCtx
        if (ctx != null && (prev == null || distanceM(prev.lat, prev.lon, l.latitude, l.longitude) > 1000)) refreshName(ctx, l)
    }

    /** Descobre o nome do lugar sem ninguém esperar (o próximo pedido já sai com a cidade certa). */
    private fun refreshName(ctx: Context, l: Location) {
        if (naming) return
        naming = true
        exec.execute {
            try {
                val h = geocode(ctx, l)
                if (h.city != null) { lastHere = h; lastHereAt = System.currentTimeMillis() }
            } finally {
                naming = false
            }
        }
    }

    /**
     * Começa a acompanhar a posição: GPS a cada segundo perto de casa (até 1,5 km) e a cada 5 s longe dela,
     * e de graça o que outros apps, como o Waze, pedirem. O GPS do carro já calcula a posição a cada segundo
     * de qualquer jeito: aqui só muda quantas vezes ela é entregue ao app (uma conta de distância por posição).
     */
    @SuppressLint("MissingPermission")
    fun startTracking(ctx: Context) {
        appCtx = ctx.applicationContext
        if (tracking || !hasPermission(ctx)) return
        if (lastOfferAt == 0L && waitingSince == 0L) {
            waitingSince = try { android.os.Process.getStartElapsedRealtime() } catch (e: Throwable) { SystemClock.elapsedRealtime() }
            waitingFor = "o app abrir"
        }
        val lm = ctx.applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        Handler(Looper.getMainLooper()).post {
            if (tracking) return@post
            val base = rateFor(latest?.let { homeDistance(it) }, 0L)
            baseMs = base
            val gps = if (fast) minOf(base, FAST_MS) else base
            var any = false
            for ((provider, minMs, minM) in listOf(
                Triple(LocationManager.PASSIVE_PROVIDER, 0L, 0f),
                Triple(LocationManager.GPS_PROVIDER, gps, 0f),
                Triple(LocationManager.NETWORK_PROVIDER, 60_000L, 100f),
            )) {
                try {
                    if (provider in lm.allProviders) {
                        lm.requestLocationUpdates(provider, minMs, minM, tracker, Looper.getMainLooper())
                        if (provider == LocationManager.GPS_PROVIDER) gpsMs = gps
                        any = true
                    }
                } catch (e: Exception) { }
            }
            tracking = any
        }
    }

    /** Troca o ritmo do GPS (o pedido novo substitui o antigo só do GPS; o passivo e o da rede ficam). */
    @SuppressLint("MissingPermission")
    private fun setGpsRate(ctx: Context, ms: Long) {
        gpsMs = ms
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        Handler(Looper.getMainLooper()).post {
            if (!tracking || gpsMs != ms) return@post
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, ms, 0f, tracker, Looper.getMainLooper())
                Registro.i("localização", rateText(ms))
            } catch (e: Exception) {
                Registro.w("localização", "não consegui trocar o ritmo do GPS: ${e.message}")
            }
        }
    }

    /**
     * Liga ou desliga a pressa da plaquinha de velocidade (v79): GPS a cada 2 s (ou o ritmo de perto de casa, se for
     * mais rápido). Desligando, volta ao ritmo pela distância de casa.
     */
    fun setFast(ctx: Context, on: Boolean) {
        if (fast == on) return
        fast = on
        if (!tracking || gpsMs == 0L) return
        val base = if (baseMs != 0L) baseMs else FAR_MS
        val want = if (on) minOf(base, FAST_MS) else base
        if (want != gpsMs) setGpsRate(ctx.applicationContext, want)
    }

    /** A frase do registro para cada ritmo. */
    internal fun rateText(ms: Long): String = when {
        ms == FAST_MS -> "plaquinha de velocidade na tela: GPS a cada 2 s"
        ms == NEAR_MS -> "perto de casa: GPS a cada segundo"
        ms >= LONG_TRIP_MS -> "a 200 km de casa ou mais: posição a cada hora"
        ms >= TRIP_MS -> "a 50 km de casa ou mais: posição a cada 10 minutos"
        else -> "longe de casa: GPS a cada ${ms / 1000} s"
    }

    /**
     * Chamado a cada minuto pelo serviço fixo. Se nenhuma posição chegou no último minuto e meio (o
     * Android cortou o GPS do app em segundo plano, ou a central dormiu e o pedido antigo morreu), pede
     * uma posição nova na hora; se três seguidas não vierem, registra o acompanhamento de novo.
     * Assim o vigia de casa (portão na chegada e na saída) não fica sem saber onde o carro está.
     * Esperando a primeira posição depois de abrir ou de ligar o carro, religa já na primeira falta, 45 s depois.
     */
    @SuppressLint("MissingPermission")
    fun keepFresh(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (!hasPermission(app) || freshening) return
        val now = SystemClock.elapsedRealtime()
        // sem nenhuma posição desde que o app abriu ou o carro ligou: dá 45 s ao GPS e, se não vier, religa já na primeira
        // falta (até a v73 eram 3 faltas, uns 3 minutos: em 13/12 a primeira posição da partida das 09:51 só veio às 09:54)
        val waiting = waitingSince != 0L || lastOfferAt == 0L
        val since = when {
            waitingSince != 0L -> waitingSince
            lastOfferAt != 0L -> lastOfferAt
            else -> try { android.os.Process.getStartElapsedRealtime() } catch (e: Throwable) { now }
        }
        if (waiting) {
            if (now - since < 45_000L) return
        } else {
            // em viagem a posição vem a cada 10 minutos ou a cada hora: só estranha depois desse tempo
            val expected = if (gpsMs >= TRIP_MS) gpsMs + 90_000L else 90_000L
            if (now - lastOfferAt < expected) return
        }
        if (!tracking) startTracking(app)
        freshening = true
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        exec.execute {
            try {
                val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
                val fresh = current(lm, providers, 10_000L)
                val at = SystemClock.elapsedRealtime()
                // esperando a primeira: religa uma vez já; depois, no máximo a cada 10 minutos (numa garagem sem sinal, em
                // 12/12, o registro ganhou uma linha a cada 10 minutos por mais de uma hora; não precisa de mais que isso)
                val restartOk = at - lastRestartAt > 10 * 60_000L || (waiting && lastRestartAt < since)
                if (fresh != null) {
                    offer(fresh)
                } else if (++misses >= (if (waiting) 1 else 3) && restartOk) {
                    lastRestartAt = at
                    val what = if (waiting) {
                        "nenhuma posição ${(at - since) / 1000} s depois de " + (if (waitingSince != 0L) waitingFor else "o app abrir")
                    } else {
                        "sem posição nova há ${(at - lastOfferAt) / 1000} s"
                    }
                    Registro.w("localização", "$what; religando o GPS (${status(app)})")
                    Handler(Looper.getMainLooper()).post {
                        try { lm.removeUpdates(tracker) } catch (e: Exception) { }
                        tracking = false
                        gpsMs = 0L
                        startTracking(app)
                    }
                }
            } finally {
                freshening = false
            }
        }
    }

    /**
     * O carro ligou (v74): pede uma posição na hora e deixa a próxima entrar nas contas, mesmo em viagem (lá elas
     * entram uma vez por hora). Com o volante destravado ainda com o carro desligado, o Jarvis não fecha mais na partida,
     * e sem isto a distância de casa e o vigia do portão ficariam com a posição da parada até a próxima hora.
     */
    @SuppressLint("MissingPermission")
    fun onCarStart(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        lastUsedAt = 0L
        if (!hasPermission(app)) return
        waitingSince = SystemClock.elapsedRealtime()
        waitingFor = "o carro ligar"
        if (!tracking) startTracking(app)
        if (freshening) return
        freshening = true
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        exec.execute {
            try {
                val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
                current(lm, providers, 20_000L)?.let { offer(it) }
            } catch (e: Throwable) {
            } finally {
                freshening = false
            }
        }
    }

    /** Para o registro: se o app pode ver a posição com o Jarvis atrás de outro app, e quando chegou a última. */
    fun status(ctx: Context): String {
        val app = ctx.applicationContext
        val bg = if (Build.VERSION.SDK_INT >= 29) {
            app.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else true
        val mode = try {
            val ops = app.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val m = if (Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_FINE_LOCATION, android.os.Process.myUid(), app.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_FINE_LOCATION, android.os.Process.myUid(), app.packageName)
            }
            when (m) {
                android.app.AppOpsManager.MODE_ALLOWED -> "sempre"
                4 -> "só com o app na frente"
                android.app.AppOpsManager.MODE_IGNORED -> "negada"
                else -> "modo $m"
            }
        } catch (e: Throwable) {
            "?"
        }
        val age = if (lastOfferAt == 0L) "nenhuma ainda" else "${(SystemClock.elapsedRealtime() - lastOfferAt) / 1000} s atrás"
        return "localização ${if (hasPermission(app)) "liberada" else "SEM PERMISSÃO"}, em segundo plano ${if (bg) "liberada" else "NÃO liberada"}, " +
            "acesso $mode, acompanhando ${if (tracking) "sim (GPS a cada ${if (gpsMs == 0L) "?" else "${gpsMs / 1000} s"})" else "não"}, última posição $age, serviço fixo em primeiro plano: " +
            when (KeepAliveService.foreground) { true -> "sim"; false -> "NÃO"; null -> "?" }
    }

    /**
     * O último lugar com nome (sem esperar nada), se tiver até 10 minutos; em viagem, até o ritmo da posição mais 5
     * minutos (lá o nome só é atualizado a cada 10 minutos ou a cada hora). Para buscas de lugar e a barra de cima.
     */
    fun recent(): Here? = lastHere?.takeIf { System.currentTimeMillis() - lastHereAt < maxOf(10 * 60_000L, gpsMs + 5 * 60_000L) }

    /** Posição com precisão (metros), idade e provedor: para decidir se o portão pode ser acionado. */
    data class Fix(val lat: Double, val lon: Double, val accuracy: Float, val ageMs: Long, val provider: String)

    // ---------- trava do portão sem GPS (v77) ----------

    /**
     * Posição nova o bastante para o portão: até 2 minutos. Mais velha que isso (garagem coberta, estacionamento sem
     * sinal), só vale a guardada com o hodômetro ([stillHere]). Em 13/12, num estacionamento coberto a 700 km de casa,
     * o app sem nenhuma posição liberou os botões do portão na tela.
     */
    const val FRESH_GATE_MS = 120_000L

    /** Quanto o carro pode ter andado, pelo hodômetro, desde a posição guardada (a leitura do hodômetro vem a cada minuto). */
    const val STILL_KM = 2

    /** Uma posição guardada no aparelho, com o hodômetro daquela hora (null = não lido). */
    data class Saved(val lat: Double, val lon: Double, val accuracy: Float, val at: Long, val odo: Int?)

    internal fun formatSaved(x: Saved): String = "${x.lat},${x.lon},${x.accuracy},${x.at},${x.odo ?: ""}"

    internal fun parseSaved(s: String): Saved? {
        val p = s.split(',')
        if (p.size < 5) return null
        val lat = p[0].toDoubleOrNull() ?: return null
        val lon = p[1].toDoubleOrNull() ?: return null
        return Saved(lat, lon, p[2].toFloatOrNull() ?: -1f, p[3].toLongOrNull() ?: 0L, p[4].toIntOrNull())
    }

    /** Dá para confiar na posição guardada: o hodômetro de agora está até [STILL_KM] acima do daquela hora. */
    internal fun trust(saved: Saved?, odoNow: Int?): Boolean {
        val odoFix = saved?.odo ?: return false
        val now = odoNow ?: return false
        return now >= odoFix && now - odoFix <= STILL_KM
    }

    @Volatile private var savedMono = 0L
    @Volatile private var savedLat = 0.0
    @Volatile private var savedLon = 0.0

    /** O hodômetro de agora: a leitura completa dos últimos 10 minutos ou, sem ela, o último lido (guardado). */
    private fun currentOdo(): Int? {
        val mono = SystemClock.elapsedRealtime()
        CarLink.full?.takeIf { mono - it.gotAt < 10 * 60_000L }?.odometer?.let { return it }
        return appCtx?.let { Config(it).lastOdo.takeIf { o -> o >= 0 } }
    }

    /** Guarda a posição boa (até 100 m de precisão) com o hodômetro: no máximo a cada 30 s, ou quando andou 100 m. */
    private fun remember(l: Location) {
        if (l.hasAccuracy() && l.accuracy > 100f) return
        val c = appCtx ?: return
        val now = SystemClock.elapsedRealtime()
        if (savedMono != 0L && now - savedMono < 30_000L && distanceM(savedLat, savedLon, l.latitude, l.longitude) < 100f) return
        savedMono = now
        savedLat = l.latitude
        savedLon = l.longitude
        try {
            Config(c).savedFix = formatSaved(Saved(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else -1f, System.currentTimeMillis(), currentOdo()))
        } catch (e: Exception) { }
    }

    /**
     * A última posição guardada, se o carro não andou desde ela pelo hodômetro (até [STILL_KM]). Serve para a garagem
     * coberta de casa, onde o GPS não pega: o carro chegou com GPS e não saiu do lugar. Null = não dá para confiar.
     */
    fun stillHere(ctx: Context): Fix? {
        val app = ctx.applicationContext
        appCtx = app
        val saved = parseSaved(Config(app).savedFix) ?: return null
        if (!trust(saved, currentOdo())) return null
        return Fix(saved.lat, saved.lon, saved.accuracy, (System.currentTimeMillis() - saved.at).coerceAtLeast(0L), "guardada (carro parado desde então)")
    }

    /**
     * A posição para a trava do portão (v77): a nova (até 2 minutos) vale sempre; sem ela, a guardada, só se o carro não
     * andou desde então ([stillHere]). Null = sem sinal e sem como confiar: o portão fica travado.
     */
    fun gateFix(ctx: Context, maxWaitMs: Long): Fix? {
        val f = fix(ctx, maxWaitMs, freshMs = 10_000L)
        if (f != null && f.ageMs <= FRESH_GATE_MS) return f
        return stillHere(ctx)
    }

    private fun toFix(l: Location) =
        Fix(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else -1f, ageMs(l), l.provider ?: "?")

    /** A mais nova entre a acompanhada e as últimas conhecidas de cada provedor (não espera nada). */
    @SuppressLint("MissingPermission")
    private fun newest(lm: LocationManager, providers: List<String>): Location? {
        var best = latest
        for (p in providers) {
            val l = try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } ?: continue
            if (best == null || ageMs(l) < ageMs(best)) best = l
        }
        return best
    }

    /**
     * Posição para o portão. Usa a que já se conhece se tiver até [freshMs]; senão pede uma nova
     * (espera até [maxWaitMs]) e, se não vier, fica com a última conhecida (o carro não anda desligado).
     * Null = sem permissão ou nenhuma posição.
     */
    @SuppressLint("MissingPermission")
    fun fix(ctx: Context, maxWaitMs: Long, freshMs: Long = 60_000L): Fix? {
        val app = ctx.applicationContext
        if (!hasPermission(app)) return null
        startTracking(app)
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
        var best = newest(lm, providers)
        if (best == null || ageMs(best) > freshMs) {
            val fresh = current(lm, providers, maxWaitMs)
            if (fresh != null) { offer(fresh); best = fresh }
        }
        return best?.let { toFix(it) }
    }

    /** A posição mais nova que já se conhece, sem esperar nada (para a tela). */
    @SuppressLint("MissingPermission")
    fun lastFix(ctx: Context): Fix? {
        val app = ctx.applicationContext
        if (!hasPermission(app)) return null
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
        return newest(lm, providers)?.let { toFix(it) }
    }

    @SuppressLint("MissingPermission")
    fun get(ctx: Context, maxWaitMs: Long = 3000): Here? {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!hasPermission(app)) {
            cfg.lastLocation = "sem permissão de localização (toque em Liberar pelo ADB)"
            return null
        }
        startTracking(app)
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }

        // 1) a mais nova entre a acompanhada e as últimas conhecidas de cada provedor
        var best = newest(lm, providers)
        // 2) velha (mais de 2 min) ou nenhuma: pede uma nova a todos os provedores ao mesmo tempo
        //    (se acabou de falhar, por exemplo na garagem sem sinal de GPS, não faz esperar de novo)
        if ((best == null || ageMs(best) > 2 * 60_000L) && System.currentTimeMillis() - lastFailAt > 60_000L) {
            val fresh = current(lm, providers, maxWaitMs)
            if (fresh != null) { offer(fresh); best = fresh } else lastFailAt = System.currentTimeMillis()
        }
        if (best == null || ageMs(best) > 15 * 60_000L) {
            val age = best?.let { ageMs(it) / 60_000 }
            cfg.lastLocation = "GPS sem posição (provedores ligados: ${providers.joinToString().ifBlank { "nenhum" }}" +
                (age?.let { "; última de $it min atrás" } ?: "") + ")"
            return null
        }
        val l = best ?: return null
        val here = name(app, l)
        lastHere = here
        lastHereAt = System.currentTimeMillis()
        val time = java.text.SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")).format(java.util.Date())
        val age = ageMs(l) / 1000
        val tail = " (de ${if (age < 60) "$age s" else "${age / 60} min"} atrás, ${l.provider})" +
            (here.city?.let { " em $it" } ?: " (sem nome da cidade)")
        // o registro de cada leitura leva a distância de casa, não as coordenadas (v70: mais curto e sem a posição)
        val fromHome = cfg.home()?.let { h -> distanceM(h.first, h.second, l.latitude, l.longitude) }
        cfg.saveLocation(
            "$time: " + "%.5f, %.5f".format(Locale.US, l.latitude, l.longitude) + tail,
            "posição$tail" + (fromHome?.let { " · ${Fmt.shortDistance(it)} de casa" } ?: ""),
        )
        return here
    }

    /**
     * Sem posição nova (garagem, estacionamento coberto): a última conhecida, de qualquer idade, com o nome do lugar e
     * de quando é (v80). Em 13/12, num estacionamento coberto em Cuiabá, "me leva ao Shopping Estação" sem dizer a cidade
     * foi procurado no Brasil todo, porque a posição tinha mais de 15 minutos e o Jarvis ficava sem nenhuma. Usa a mais
     * nova entre a do sistema e a guardada pelo app (que sobrevive ao app fechado). Null = nenhuma posição desde sempre.
     */
    @SuppressLint("MissingPermission")
    fun lastKnown(ctx: Context): Pair<Here, Long>? {
        lastHere?.let { return it to lastHereAt }
        val app = ctx.applicationContext
        if (!hasPermission(app)) return null
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
        val l = try { newest(lm, providers) } catch (e: Exception) { null }
        val saved = parseSaved(Config(app).savedFix)
        val now = System.currentTimeMillis()
        val lAt = l?.let { now - ageMs(it) }
        val loc: Location
        val at: Long
        if (l != null && lAt != null && (saved == null || lAt >= saved.at)) {
            loc = l
            at = lAt
        } else if (saved != null) {
            loc = Location("guardada").apply { latitude = saved.lat; longitude = saved.lon }
            at = saved.at
        } else {
            return null
        }
        val h = try { name(app, loc) } catch (e: Exception) { Here(loc.latitude, loc.longitude, null, null, null) }
        if (h.city != null && lastHere == null) {
            lastHere = h
            lastHereAt = at
        }
        return h to at
    }

    /** O último lugar com nome, de qualquer idade (para preferir resultados por perto numa busca); null = nenhum. */
    fun lastNamed(): Here? = lastHere

    /**
     * Cidade, estado e rua da posição. Reaproveita o nome se o carro andou menos de ~1 km; até ~5 km usa
     * o nome anterior e atualiza em segundo plano; mais longe, espera o nome por no máximo 2,5 s.
     */
    private fun name(ctx: Context, l: Location): Here {
        val prev = lastHere
        val dist = prev?.let { distanceM(it.lat, it.lon, l.latitude, l.longitude) } ?: Float.MAX_VALUE
        if (prev != null && dist < 1000) return prev.copy(lat = l.latitude, lon = l.longitude)
        if (prev != null && dist < 5000) {
            refreshName(ctx, l)
            return prev.copy(lat = l.latitude, lon = l.longitude, street = null)
        }
        val future = exec.submit<Here> { geocode(ctx, l) }
        return try {
            future.get(2500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            future.cancel(true)
            // sem resposta do Geocoder: fica com a cidade anterior se ainda estiver perto
            val near = prev != null && dist < 20_000
            Here(l.latitude, l.longitude, if (near) prev?.city else null, if (near) prev?.region else null, null)
        }
    }

    private fun geocode(ctx: Context, l: Location): Here {
        var city: String? = null
        var region: String? = null
        var street: String? = null
        try {
            if (Geocoder.isPresent()) {
                @Suppress("DEPRECATION")
                val a = Geocoder(ctx, Locale("pt", "BR")).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()
                if (a != null) {
                    city = a.subAdminArea ?: a.locality
                    region = a.adminArea
                    street = listOfNotNull(a.thoroughfare, a.subLocality).joinToString(", ").ifBlank { null }
                }
            }
        } catch (e: Exception) { }
        return Here(l.latitude, l.longitude, city, region, street)
    }

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val r = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, r)
        return r[0]
    }

    /** Pede uma posição nova a todos os provedores ao mesmo tempo; devolve a primeira que chegar. */
    @SuppressLint("MissingPermission")
    private fun current(lm: LocationManager, providers: List<String>, timeoutMs: Long): Location? {
        val wanted = providers.filter { it != LocationManager.PASSIVE_PROVIDER }
        if (wanted.isEmpty()) return null
        val latch = CountDownLatch(1)
        var result: Location? = null
        val listeners = mutableListOf<LocationListener>()
        val main = Handler(Looper.getMainLooper())
        for (provider in wanted) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    lm.getCurrentLocation(provider, null, exec) { loc ->
                        if (loc != null && result == null) { result = loc; latch.countDown() }
                    }
                } else {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (result == null) { result = location; latch.countDown() }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                        override fun onProviderEnabled(p: String) {}
                        override fun onProviderDisabled(p: String) {}
                    }
                    listeners.add(listener)
                    main.post {
                        try {
                            @Suppress("DEPRECATION")
                            lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                        } catch (e: Exception) { }
                    }
                }
            } catch (e: Exception) { }
        }
        try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { }
        if (listeners.isNotEmpty()) main.post { for (x in listeners) try { lm.removeUpdates(x) } catch (e: Exception) { } }
        return result
    }
}
