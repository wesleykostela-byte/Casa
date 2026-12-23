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
    /** v85: a posição boa mais nova (GPS, até [GATE_ACCURACY_M] de precisão): a do portão e a guardada. */
    @Volatile private var latestGood: Location? = null
    @Volatile private var tracking = false
    @Volatile private var lastHere: Here? = null
    /** Quando [lastHere] foi visto: o relógio comum (para "de X minutos atrás") e o desde que a central ligou (v85: para a idade). */
    @Volatile private var lastHereAt = 0L
    @Volatile private var lastHereMono = 0L
    /** v85: onde o nome da cidade de [lastHere] foi descoberto (ele vale até uns 10 km dali). */
    @Volatile private var namedLat = 0.0
    @Volatile private var namedLon = 0.0
    /** v85: a última consulta do nome ao Nominatim (relógio desde que a central ligou e onde foi). */
    @Volatile private var reverseMono = 0L
    @Volatile private var reverseLat = 0.0
    @Volatile private var reverseLon = 0.0
    /** Quando a última posição pedida não veio (relógio desde que a central ligou; v85: antes, o comum, que pula). */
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

    /** Ritmo pedido agora ao GPS, em ms (0 = ainda não pediu, ou parado com o carro desligado). */
    @Volatile private var gpsMs = 0L

    /**
     * v85: o GPS e a rede ficam parados com o carro desligado há 2 minutos (só o passivo continua): em 13/12 a central
     * ficou acordada mais de uma hora depois de desligar, religando o GPS a cada 10 minutos numa garagem sem sinal. Volta
     * na partida ([onCarStart]) ou na primeira leitura do carro ligado.
     */
    @Volatile private var paused = false
    /** Desde quando as leituras do carro dizem desligado (relógio desde que a central ligou; 0 = ligado ou sem saber). */
    @Volatile private var offSince = 0L
    const val PAUSE_AFTER_OFF_MS = 2 * 60_000L

    /** v85: a posição para o portão e a guardada só valem do GPS e com precisão de até isto. */
    const val GATE_ACCURACY_M = 50f

    /** v85: a última posição pedida em segundo plano por quem só tinha uma velha ([refreshSoon]). */
    @Volatile private var refreshAt = 0L

    /** v85: o nome do lugar continua valendo até esta distância de onde foi descoberto (sem nome novo). */
    private const val NAME_KEEP_M = 10_000f
    /** v85: o Nominatim é consultado no máximo a cada 10 minutos e 5 km (a regra de uso dele é de uma por segundo). */
    private const val REVERSE_EVERY_MS = 10 * 60_000L
    private const val REVERSE_EVERY_M = 5_000f

    /** v85: o carro andou sem posição boa desde a guardada (fica no aparelho: a central fecha o app ao desligar). */
    private const val MOVED_KEY = "v85_viagem_moved"

    /** O ritmo pela distância de casa ([rateFor]), sem a pressa da plaquinha de velocidade (0 = ainda não calculado). */
    @Volatile private var baseMs = 0L

    /**
     * v79: com a plaquinha de velocidade na tela (aba Estrada ou pop-up, carro andando), o GPS entrega a posição a cada
     * 2 s mesmo longe de casa ([Limite]); fora disso, volta ao ritmo de sempre.
     */
    const val FAST_MS = 2_000L
    @Volatile private var fast = false
    /** v130: com uma rota aberta no Jarvis ([Navegador]), uma posição por segundo, em qualquer distância de casa. */
    @Volatile private var nav = false

    /** O ritmo do GPS agora: o da distância de casa ([base]), ou mais rápido com a rota ou a plaquinha na tela. */
    private fun ritmoDe(base: Long): Long = if (nav) minOf(base, NEAR_MS) else if (fast) minOf(base, FAST_MS) else base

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

    private val main = Handler(Looper.getMainLooper())

    /**
     * Uma posição chegou (do acompanhamento ou de um pedido avulso). v85: tudo o que ela move (vigia de casa, plaquinha,
     * tela) é feito na thread da tela, como eles esperam: os pedidos avulsos chegam em outras threads. [force] = entra nas
     * contas mesmo em viagem (uma posição pedida de propósito).
     */
    private fun offer(l: Location, force: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) offerNow(l, force) else main.post { offerNow(l, force) }
    }

    private fun offerNow(l: Location, force: Boolean) {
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
        if (gateGood(l)) {
            val g = latestGood
            if (g == null || ageMs(l) <= ageMs(g)) latestGood = l
        }
        // a posição boa mais nova fica guardada com o hodômetro, para a trava do portão sem GPS (v77)
        if (ageMs(l) < 60_000L) remember(l)
        // v79: a plaquinha de velocidade usa toda posição (ela mesma não faz nada sem a tela aparecendo)
        appCtx?.let { c -> try { Limite.onLocation(c, l) } catch (e: Exception) { } }
        // v130: a rota aberta anda com toda posição
        parte("posição para a rota") { Navegador.onLocation(l) }
        // v85: o lugar de agora (para a cidade na tela, a busca e o tempo) acompanha toda posição, com ou sem nome
        try { noteHere(l) } catch (e: Exception) { }
        // viagem (50 km ou mais de casa): as contas só a cada 10 minutos ou a cada hora
        if (!force && lastUsedAt != 0L && !useNow(if (baseMs != 0L) baseMs else gpsMs, now - lastUsedAt)) return
        lastUsedAt = now
        // chegando ou saindo de casa: o vigia decide se pergunta algo sobre o portão
        appCtx?.let { c ->
            try {
                // v117 (auditoria SEG2-04): a posição falsa não faz o vigia achar que o carro chegou em casa
                if (isMock(l)) noteMock(c) else HomeWatch.onLocation(c, l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else 100f)
            } catch (e: Exception) { }
            // perto de casa, GPS a cada segundo; longe, a cada 5 s; em viagem, a cada 10 minutos ou a cada hora
            try {
                val base = rateFor(homeDistance(l), if (baseMs != 0L) baseMs else gpsMs)
                baseMs = base
                val want = ritmoDe(base)
                if (tracking && gpsMs != 0L && want != gpsMs) setGpsRate(c, want)
            } catch (e: Exception) { }
        }
        try { onMove?.invoke() } catch (e: Exception) { }
    }

    /**
     * v85: o lugar de agora acompanha a posição. Até a v84 ele só mudava quando o nome da cidade vinha, e nesta central o
     * nome nunca vem pelo Android (as 38 posições do registro de 13/12 estavam "sem nome da cidade"): a busca, a cidade na
     * tela e o tempo ficavam com o lugar do último pedido de voz, de até uma hora atrás. Parado no mesmo lugar, só renova a
     * hora; andou 1 km, guarda a posição (com o nome de antes enquanto estiver a até 10 km de onde ele foi descoberto) e
     * procura o nome em segundo plano.
     */
    private fun noteHere(l: Location) {
        // a da rede com erro de quilômetros faria o lugar pular para lá e para cá
        if (l.hasAccuracy() && l.accuracy > 200f) return
        val prev = lastHere
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        if (prev != null && distanceM(prev.lat, prev.lon, l.latitude, l.longitude) < 1000f) {
            lastHereAt = nowWall
            lastHereMono = nowMono
            return
        }
        val keep = keepsName(prev, l.latitude, l.longitude)
        lastHere = Here(l.latitude, l.longitude, if (keep) prev?.city else null, if (keep) prev?.region else null, null)
        lastHereAt = nowWall
        lastHereMono = nowMono
        appCtx?.let { refreshName(it, l) }
    }

    /** Descobre o nome do lugar sem ninguém esperar (o próximo pedido já sai com a cidade certa). */
    private fun refreshName(ctx: Context, l: Location) {
        if (naming) return
        naming = true
        exec.execute {
            try {
                val h = geocode(ctx, l)
                // só fica se ainda for o lugar de agora (o carro pode ter andado enquanto o nome vinha)
                val cur = lastHere
                if (h.city != null && (cur == null || distanceM(cur.lat, cur.lon, h.lat, h.lon) < 1000f)) setNamed(h)
            } catch (e: Exception) {
            } finally {
                naming = false
            }
        }
    }

    /** Guarda o lugar com nome (e onde o nome foi descoberto). */
    private fun setNamed(h: Here) {
        lastHere = h
        lastHereAt = System.currentTimeMillis()
        lastHereMono = SystemClock.elapsedRealtime()
        namedLat = h.lat
        namedLon = h.lon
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
            val gps = ritmoDe(base)
            var any = false
            // v85: com o carro desligado (GPS parado), só o passivo
            val wanted = if (paused) listOf(Triple(LocationManager.PASSIVE_PROVIDER, 0L, 0f)) else listOf(
                Triple(LocationManager.PASSIVE_PROVIDER, 0L, 0f),
                Triple(LocationManager.GPS_PROVIDER, gps, 0f),
                Triple(LocationManager.NETWORK_PROVIDER, 60_000L, 100f),
            )
            for ((provider, minMs, minM) in wanted) {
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
            if (!tracking || paused || gpsMs != ms) return@post
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, ms, 0f, tracker, Looper.getMainLooper())
                Registro.i("localização", if (nav) "rota aberta: GPS a cada segundo" else rateText(ms))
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
        aplicaRitmo(ctx)
    }

    /** v130: a rota aberta (ou encerrada) no Jarvis: uma posição por segundo enquanto ela durar. */
    fun setNav(ctx: Context, on: Boolean) {
        if (nav == on) return
        nav = on
        if (on) startTracking(ctx)
        aplicaRitmo(ctx)
    }

    private fun aplicaRitmo(ctx: Context) {
        if (!tracking || gpsMs == 0L) return
        val want = ritmoDe(if (baseMs != 0L) baseMs else FAR_MS)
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
        if (!hasPermission(app)) return
        val now = SystemClock.elapsedRealtime()
        // v85: andando sem posição boa, a guardada deixa de valer para o portão
        noteMoving(app)
        // v85: carro desligado há 2 minutos: o GPS para (e esta conferência também) até a partida
        if (carOffLong(now)) {
            pauseTracking(app)
            return
        }
        if (paused) resumeTracking(app, "o carro ligou")
        if (freshening) return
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
        offSince = 0L
        if (!hasPermission(app)) return
        // v85: o GPS parado com o carro desligado volta já
        if (paused) resumeTracking(app, "a partida")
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

    /**
     * v85: o carro está desligado há [PAUSE_AFTER_OFF_MS] ou mais? Pela leitura mais nova do carro, dos últimos 2 minutos;
     * sem leitura (ou com as funções do carro desligadas em Configurações) não dá para saber, e o GPS continua.
     */
    private fun carOffLong(now: Long): Boolean {
        val s = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt }
        if (s == null || now - s.gotAt !in 0 until 2 * 60_000L || s.on != false) {
            offSince = 0L
            return false
        }
        if (offSince == 0L) offSince = now
        return now - offSince >= PAUSE_AFTER_OFF_MS
    }

    /** v85: para o GPS e a rede com o carro desligado (o passivo fica: só recebe o que outros apps pedirem). */
    @SuppressLint("MissingPermission")
    private fun pauseTracking(app: Context) {
        if (paused) return
        paused = true
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        main.post {
            try { lm.removeUpdates(tracker) } catch (e: Exception) { }
            try {
                if (LocationManager.PASSIVE_PROVIDER in lm.allProviders) {
                    lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, tracker, Looper.getMainLooper())
                }
            } catch (e: Exception) { }
            gpsMs = 0L
        }
        Registro.i("localização", "carro desligado há 2 minutos: GPS parado até a partida")
    }

    /** v85: o GPS de volta (a partida, ou uma leitura do carro ligado), esperando a primeira posição como na partida. */
    private fun resumeTracking(app: Context, why: String) {
        if (!paused) return
        paused = false
        waitingSince = SystemClock.elapsedRealtime()
        waitingFor = why
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        main.post {
            try { lm.removeUpdates(tracker) } catch (e: Exception) { }
            tracking = false
            gpsMs = 0L
            startTracking(app)
        }
        Registro.i("localização", "GPS ligado de novo ($why)")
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
            "acesso $mode, acompanhando ${when {
                paused -> "só o passivo (GPS parado com o carro desligado)"
                tracking -> "sim (GPS a cada ${if (gpsMs == 0L) "?" else "${gpsMs / 1000} s"})"
                else -> "não"
            }}, última posição $age, serviço fixo em primeiro plano: " +
            when (KeepAliveService.foreground) { true -> "sim"; false -> "NÃO"; null -> "?" }
    }

    /**
     * O último lugar com nome (sem esperar nada), se tiver até 10 minutos; em viagem, até o ritmo da posição mais 5
     * minutos (lá o nome só é atualizado a cada 10 minutos ou a cada hora). Para buscas de lugar e a barra de cima.
     */
    fun recent(): Here? = lastHere?.takeIf {
        // v85: pela idade no relógio desde que a central ligou (o comum pula uma hora); com o carro desligado, gpsMs = 0
        SystemClock.elapsedRealtime() - lastHereMono < maxOf(10 * 60_000L, gpsMs + 5 * 60_000L)
    }

    /** Posição com precisão (metros), idade e provedor: para decidir se o portão pode ser acionado. */
    data class Fix(
        val lat: Double, val lon: Double, val accuracy: Float, val ageMs: Long, val provider: String,
        /** v127: a guardada, conferida pelo hodômetro ([stillHere]): o carro não saiu dali, então a idade não importa. */
        val parked: Boolean = false,
    )

    // ---------- trava do portão sem GPS (v77) ----------

    /**
     * Posição nova o bastante para o portão: até 2 minutos. Mais velha que isso (garagem coberta, estacionamento sem
     * sinal), só vale a guardada com o hodômetro ([stillHere]). Em 13/12, num estacionamento coberto a 700 km de casa,
     * o app sem nenhuma posição liberou os botões do portão na tela.
     */
    const val FRESH_GATE_MS = 120_000L

    /**
     * Quanto o carro pode ter andado, pelo hodômetro, desde a posição guardada (a leitura do hodômetro vem a cada minuto).
     * v85: continua 2 (o hodômetro guardado com a posição pode ser de até um minuto antes dela); o que fechou o buraco de
     * andar 1 a 3 km sem GPS foi a marca de "andou" ([MOVED_KEY]) e o hodômetro de agora ter que ser lido de verdade.
     */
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

    /** O hodômetro de agora, para guardar junto com a posição: a leitura completa dos últimos 10 minutos ou o último lido. */
    private fun currentOdo(): Int? {
        val mono = SystemClock.elapsedRealtime()
        CarLink.full?.takeIf { mono - it.gotAt < 10 * 60_000L }?.odometer?.let { return it }
        return appCtx?.let { Config(it).lastOdo.takeIf { o -> o >= 0 } }
    }

    /**
     * v85: o hodômetro lido de verdade nos últimos 2 minutos, para confiar na posição guardada. Sem ele, não dá: o último
     * guardado podia ser de antes de o carro andar.
     */
    private fun liveOdo(): Int? {
        val mono = SystemClock.elapsedRealtime()
        return CarLink.full?.takeIf { mono - it.gotAt in 0 until 2 * 60_000L }?.odometer
    }

    /**
     * v85: a posição serve para o portão e para guardar como a do carro parado? Só do GPS (a da rede, por Wi-Fi ou
     * antena, pode errar por quilômetros) e com a precisão informada de até [GATE_ACCURACY_M]. No registro, todas as
     * posições do portão foram do GPS com 4 m.
     */
    internal fun gateGood(l: Location): Boolean =
        l.hasAccuracy() && l.accuracy <= GATE_ACCURACY_M && l.provider != LocationManager.NETWORK_PROVIDER && !isMock(l)

    /**
     * v117 (segunda auditoria, SEG2-04): posição de um app de "GPS falso" (escolhido nas opções do desenvolvedor ou pelo
     * ADB, que fica ligado por causa do ajudante). Não vale para o portão nem para o vigia de casa, e o celular é avisado.
     */
    internal fun isMock(l: Location): Boolean = try {
        if (Build.VERSION.SDK_INT >= 31) l.isMock else @Suppress("DEPRECATION") l.isFromMockProvider
    } catch (e: Throwable) {
        false
    }

    /** Quando a última posição falsa foi avisada (relógio desde que a central ligou): no máximo um aviso a cada 6 horas. */
    @Volatile private var mockWarnedAt = 0L

    private fun noteMock(c: Context) {
        val now = SystemClock.elapsedRealtime()
        if (mockWarnedAt != 0L && now - mockWarnedAt in 0 until 6 * 60 * 60_000L) return
        mockWarnedAt = now
        try { Config(c).noteSecurity("apareceu uma posição falsa (de um app de GPS falso); o portão não a usa") } catch (e: Exception) { }
    }

    /** Velocidade do carro agora, pela leitura mais nova dos últimos 30 s (null = sem leitura). */
    private fun carSpeedNow(): Double? {
        val mono = SystemClock.elapsedRealtime()
        val s = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt } ?: return null
        return if (mono - s.gotAt in 0 until 30_000L) s.speed else null
    }

    /**
     * v85: o carro está andando (5 km/h ou mais) sem posição boa nos últimos 15 s: a guardada deixa de valer para o
     * portão até chegar uma posição boa nova ([remember] apaga a marca). Antes, sem GPS logo na partida (em 13/12 a
     * primeira posição levou 3 minutos), a tela dizia "a 0 m de casa" com o carro já a 1 ou 2 km.
     */
    private fun noteMoving(app: Context) {
        val now = SystemClock.elapsedRealtime()
        val fixAge = latestGood?.let { ageMs(it) }
        // posição boa recente: o GPS está funcionando, não há o que marcar
        if (fixAge != null && fixAge < 15_000L) {
            movingNoFixSince = 0L
            return
        }
        if (!movedWithoutFix(carSpeedNow(), fixAge)) return
        // v85: só depois de uns 45 s andando sem GPS (uns 300 m na rua de casa). Saindo da garagem coberta, o "fecha o
        // portão" logo depois da ré ainda vale pela guardada; o GPS da partida pode levar um minuto ou mais para voltar
        if (movingNoFixSince == 0L || now < movingNoFixSince) {
            movingNoFixSince = now
            return
        }
        if (now - movingNoFixSince < MOVED_AFTER_MS) return
        try {
            val p = Config.prefsOf(app)
            if (!p.getBoolean(MOVED_KEY, false)) p.edit().putBoolean(MOVED_KEY, true).commit()
        } catch (e: Exception) { }
    }

    /** Desde quando o carro anda sem posição boa (0 = não está; relógio desde que a central ligou). */
    @Volatile private var movingNoFixSince = 0L
    /** Andando sem posição boa por tanto tempo, a guardada deixa de valer para o portão. */
    private const val MOVED_AFTER_MS = 45_000L

    /** v85: a regra da marca de "andou" (separada para os testes): 5 km/h ou mais e nenhuma posição boa nos últimos 15 s. */
    internal fun movedWithoutFix(speedKmh: Double?, goodFixAgeMs: Long?): Boolean =
        speedKmh != null && speedKmh >= 5.0 && (goodFixAgeMs == null || goodFixAgeMs >= 15_000L)

    /**
     * Guarda a posição boa com o hodômetro (v85: só do GPS e com até 50 m, como a do portão). Andando, no máximo a cada
     * 30 s (com as posições do Waze, a cada segundo, ela era regravada a cada 100 m, uns 4 s na estrada); parado, quando
     * mudou 20 m ou a cada 30 s. Uma posição boa nova apaga a marca de "andou".
     */
    private fun remember(l: Location) {
        if (!gateGood(l)) return
        val c = appCtx ?: return
        val now = SystemClock.elapsedRealtime()
        if (savedMono != 0L && now - savedMono in 0 until 30_000L) {
            val moving = (l.hasSpeed() && l.speed > 2f) || (carSpeedNow() ?: 0.0) >= 7.0
            if (moving || distanceM(savedLat, savedLon, l.latitude, l.longitude) < 20f) return
        }
        savedMono = now
        savedLat = l.latitude
        savedLon = l.longitude
        try {
            Config(c).savedFix = formatSaved(Saved(l.latitude, l.longitude, l.accuracy, System.currentTimeMillis(), currentOdo()))
            val p = Config.prefsOf(c)
            if (p.getBoolean(MOVED_KEY, false)) p.edit().putBoolean(MOVED_KEY, false).apply()
        } catch (e: Exception) { }
    }

    /**
     * A última posição guardada, se o carro não andou desde ela: pelo hodômetro lido agora (até [STILL_KM]) e sem a marca
     * de "andou" (v85). Serve para a garagem coberta de casa, onde o GPS não pega: o carro chegou com GPS e não saiu do
     * lugar. Null = não dá para confiar.
     */
    fun stillHere(ctx: Context): Fix? {
        val app = ctx.applicationContext
        appCtx = app
        noteMoving(app)
        if (moved(app)) return null
        val saved = parseSaved(Config(app).savedFix) ?: return null
        if (!trust(saved, liveOdo())) return null
        return Fix(
            saved.lat, saved.lon, saved.accuracy, (System.currentTimeMillis() - saved.at).coerceAtLeast(0L),
            "guardada (carro parado desde então)", parked = true,
        )
    }

    /**
     * v121: a posição guardada precisa do hodômetro lido nos últimos 2 minutos ([stillHere]); logo depois de ligar, a
     * primeira leitura completa ainda não veio. Lê o carro agora (até [timeoutMs]) e confere de novo. Faz uma leitura:
     * fora da linha da tela.
     */
    fun stillHereNow(ctx: Context, timeoutMs: Int = 6_000): Fix? {
        stillHere(ctx)?.let { return it }
        val app = ctx.applicationContext
        if (liveOdo() != null || moved(app) || parseSaved(Config(app).savedFix) == null) return null
        try { CarLink.request(app, "ler", timeoutMs) } catch (e: Exception) { return null }
        return stillHere(app)
    }

    /** v127: a posição é de agora (perto de casa o GPS entrega uma por segundo); mais velha, o GPS pode ter parado. */
    const val NOW_MS = 10_000L

    /** v127: até esta velocidade o carro está parado ou manobrando (saindo da garagem), e a posição de há pouco ainda vale. */
    const val SLOW_KMH = 15.0

    internal fun slow(speedKmh: Double?): Boolean = speedKmh != null && speedKmh <= SLOW_KMH

    /**
     * v127: a velocidade do carro agora: a lida há até 3 s ou, sem ela, uma leitura nova. Null = não deu para ler. Faz uma
     * leitura: fora da linha da tela.
     */
    internal fun speedNow(app: Context): Double? = CarNow.fresh(3_000L)?.speed ?: CarNow.readNow(app)?.speed

    /** v85: a marca de que o carro andou sem posição boa desde a guardada. */
    internal fun moved(ctx: Context): Boolean = try {
        Config.prefsOf(ctx).getBoolean(MOVED_KEY, false)
    } catch (e: Exception) {
        false
    }

    /**
     * A posição para a trava do portão (v77): a nova (até 2 minutos) vale sempre; sem ela, a guardada, só se o carro não
     * andou desde então ([stillHere]). Null = sem sinal e sem como confiar: o portão fica travado. v85: só posição boa
     * ([gateGood]): a da rede, que responde primeiro e pode errar por quilômetros, não abre o portão.
     */
    @SuppressLint("MissingPermission")
    fun gateFix(ctx: Context, maxWaitMs: Long): Fix? {
        val app = ctx.applicationContext
        if (hasPermission(app)) {
            startTracking(app)
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
            var best = newestGood(lm, providers)
            if (best == null || ageMs(best) > NOW_MS) {
                // v127: na garagem coberta o GPS não vem, e cada comando do portão esperava 6 s por ele à toa. Parado ou
                // manobrando (a velocidade lida do carro agora), a posição boa de até 2 minutos, ou a guardada que o hodômetro
                // confirma, já responde; andando, espera o GPS como antes
                val known = if (best != null && ageMs(best) <= FRESH_GATE_MS) toFix(best) else stillHere(app)
                if (known != null && slow(speedNow(app))) return known
                val fresh = current(lm, providers.filter { it != LocationManager.NETWORK_PROVIDER }, maxWaitMs) { gateGood(it) }
                if (fresh != null) {
                    offer(fresh)
                    best = fresh
                }
            }
            if (best != null && ageMs(best) <= FRESH_GATE_MS) return toFix(best)
        }
        return stillHere(app)
    }

    /**
     * v85: a posição para o portão sem esperar nada (os botões da tela e o vigia do portão): a boa de até 2 minutos ou a
     * guardada com o carro parado desde ela. Null = o portão fica travado.
     */
    @SuppressLint("MissingPermission")
    fun gateNow(ctx: Context): Fix? {
        val app = ctx.applicationContext
        if (hasPermission(app)) {
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
            newestGood(lm, providers)?.takeIf { ageMs(it) <= FRESH_GATE_MS }?.let { return toFix(it) }
        }
        return stillHere(app)
    }

    /** A posição boa mais nova entre a acompanhada e as últimas conhecidas de cada provedor (não espera nada). */
    @SuppressLint("MissingPermission")
    private fun newestGood(lm: LocationManager, providers: List<String>): Location? {
        var best = latestGood
        for (p in providers) {
            if (p == LocationManager.NETWORK_PROVIDER) continue
            val l = try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } ?: continue
            if (!gateGood(l)) continue
            if (best == null || ageMs(l) < ageMs(best)) best = l
        }
        return best
    }

    /**
     * v85: pede uma posição nova em segundo plano (no máximo uma por minuto) para quem só tem uma velha: longe de casa o
     * GPS entrega uma posição a cada 10 minutos ou a cada hora, e a conta de "chega em casa?" usava ela. Não espera nada;
     * a posição que vier entra nas contas e a tela redesenha.
     */
    @SuppressLint("MissingPermission")
    fun refreshSoon(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (!hasPermission(app) || freshening) return
        val now = SystemClock.elapsedRealtime()
        if (refreshAt != 0L && now - refreshAt in 0 until 60_000L) return
        refreshAt = now
        freshening = true
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        exec.execute {
            try {
                val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
                current(lm, providers, 15_000L)?.let { offer(it, force = true) }
            } catch (e: Throwable) {
            } finally {
                freshening = false
            }
        }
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
        //    (v85: pelo relógio desde que a central ligou; o comum, voltando uma hora, segurava o pedido por uma hora)
        val sinceFail = SystemClock.elapsedRealtime() - lastFailAt
        if ((best == null || ageMs(best) > 2 * 60_000L) && (lastFailAt == 0L || sinceFail !in 0..60_000L)) {
            val fresh = current(lm, providers, maxWaitMs)
            if (fresh != null) { offer(fresh); best = fresh } else lastFailAt = SystemClock.elapsedRealtime()
        }
        if (best == null || ageMs(best) > 15 * 60_000L) {
            val age = best?.let { ageMs(it) / 60_000 }
            cfg.lastLocation = "GPS sem posição (provedores ligados: ${providers.joinToString().ifBlank { "nenhum" }}" +
                (age?.let { "; última de $it min atrás" } ?: "") + ")"
            return null
        }
        val l = best ?: return null
        val here = name(app, l)
        rememberHere(here)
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
     * de quando é (v80). Em 13/12, num estacionamento coberto numa viagem, "me leva ao shopping" sem dizer a cidade
     * foi procurado no Brasil todo, porque a posição tinha mais de 15 minutos e o Jarvis ficava sem nenhuma. Usa a mais
     * nova entre a do sistema e a guardada pelo app (que sobrevive ao app fechado). Null = nenhuma posição desde sempre.
     */
    @SuppressLint("MissingPermission")
    fun lastKnown(ctx: Context): Pair<Here, Long>? {
        val app = ctx.applicationContext
        // v85: o lugar da memória só com nome (sem nome, o daqui de baixo procura o nome)
        val mem = lastHere?.takeIf { it.city != null }?.let { it to lastHereAt }
        if (!hasPermission(app)) return mem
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
            return mem
        }
        // v85: o da memória vale se não for mais velho que a posição do sistema ou a guardada (um minuto de folga)
        if (mem != null && mem.second >= at - 60_000L) return mem
        val h = try { name(app, loc) } catch (e: Exception) { Here(loc.latitude, loc.longitude, null, null, null) }
        if (h.city != null && lastHere?.city == null) setNamedAt(h, at)
        return h to at
    }

    /** v85: guarda o lugar de um pedido; o nome conta como descoberto aqui só se ele mudou (ou nunca houve um). */
    private fun rememberHere(h: Here) {
        val prev = lastHere
        if (h.city != null && (prev?.city != h.city || (namedLat == 0.0 && namedLon == 0.0))) {
            setNamed(h)
        } else {
            lastHere = h
            lastHereAt = System.currentTimeMillis()
            lastHereMono = SystemClock.elapsedRealtime()
        }
    }

    /** v85: como [setNamed], com a hora de quando a posição foi vista ([at], relógio comum). */
    private fun setNamedAt(h: Here, at: Long) {
        val now = System.currentTimeMillis()
        lastHere = h
        lastHereAt = at
        lastHereMono = SystemClock.elapsedRealtime() - (now - at).coerceIn(0L, 24 * 60 * 60_000L)
        namedLat = h.lat
        namedLon = h.lon
    }

    /** v85: o nome de [prev] ainda vale para ([lat], [lon])? Até 10 km de onde ele foi descoberto. */
    private fun keepsName(prev: Here?, lat: Double, lon: Double): Boolean =
        prev?.city != null && !(namedLat == 0.0 && namedLon == 0.0) && distanceM(namedLat, namedLon, lat, lon) < NAME_KEEP_M

    /** O último lugar com nome, de qualquer idade (para preferir resultados por perto numa busca); null = nenhum. */
    fun lastNamed(): Here? = lastHere

    /**
     * Cidade, estado e rua da posição. Reaproveita o nome se o carro andou menos de ~1 km; até ~5 km usa
     * o nome anterior e atualiza em segundo plano; mais longe, espera o nome por no máximo 2,5 s.
     */
    private fun name(ctx: Context, l: Location): Here {
        val prev = lastHere
        val dist = prev?.let { distanceM(it.lat, it.lon, l.latitude, l.longitude) } ?: Float.MAX_VALUE
        // v85: o nome de antes só vale até 10 km de onde foi descoberto (senão a cidade ia "andando" junto com o carro)
        val keep = keepsName(prev, l.latitude, l.longitude)
        val city = if (keep) prev?.city else null
        val region = if (keep) prev?.region else null
        if (prev != null && dist < 1000) return prev.copy(lat = l.latitude, lon = l.longitude, city = city, region = region)
        if (prev != null && dist < 5000) {
            refreshName(ctx, l)
            return prev.copy(lat = l.latitude, lon = l.longitude, city = city, region = region, street = null)
        }
        val future = exec.submit<Here> { geocode(ctx, l) }
        return try {
            future.get(2500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            future.cancel(true)
            // sem resposta do nome: fica com a cidade anterior se ainda estiver perto de onde ela foi descoberta
            Here(l.latitude, l.longitude, city, region, null)
        }
    }

    /**
     * O nome do lugar: pelo Android e, sem ele (esta central não tem o serviço de nomes: em 13/12 nenhuma posição teve
     * nome), pelo Nominatim do mapa aberto (v85), no máximo a cada 10 minutos e 5 km, só a cidade e o estado.
     */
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
        if (city == null && netNames && claimReverse(l.latitude, l.longitude)) {
            try {
                Geo.reverse(l.latitude, l.longitude)?.let { r ->
                    city = r.city
                    region = r.region
                }
            } catch (e: Exception) { }
        }
        return Here(l.latitude, l.longitude, city, region, street)
    }

    /** v85: perguntar o nome ao Nominatim (nos testes, nunca: nada de internet neles). */
    @Volatile internal var netNames = android.os.Build.FINGERPRINT != "robolectric"

    /** Para os testes (v85): uma posição chegando, como a do GPS. */
    internal fun offerForTest(l: Location) = offerNow(l, force = false)

    /** Para os testes (v85): esquece o lugar e o nome (como o app reaberto). */
    internal fun forgetPlaceForTest() {
        lastHere = null
        lastHereAt = 0L
        lastHereMono = 0L
        namedLat = 0.0
        namedLon = 0.0
        reverseMono = 0L
        latest = null
        latestGood = null
    }

    /** v85: pode perguntar o nome ao Nominatim agora? (e marca a pergunta) */
    @Synchronized
    private fun claimReverse(lat: Double, lon: Double): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!reverseDue(reverseMono, reverseLat, reverseLon, now, lat, lon)) return false
        reverseMono = now
        reverseLat = lat
        reverseLon = lon
        return true
    }

    /**
     * v85: a regra do Nominatim (separada para os testes): a primeira vez sempre; depois, só com 10 minutos E 5 km desde a
     * última pergunta (parado no mesmo lugar, a cidade não muda; andando rápido, no máximo uma a cada 10 minutos).
     */
    internal fun reverseDue(lastMono: Long, lastLat: Double, lastLon: Double, now: Long, lat: Double, lon: Double): Boolean {
        if (lastMono == 0L) return true
        if (now - lastMono in 0 until REVERSE_EVERY_MS) return false
        return distanceM(lastLat, lastLon, lat, lon) >= REVERSE_EVERY_M
    }

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val r = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, r)
        return r[0]
    }

    /**
     * Pede uma posição nova a todos os provedores ao mesmo tempo; devolve a primeira que chegar. v85: [accept] escolhe as
     * que valem (o portão só aceita a do GPS com boa precisão).
     */
    @SuppressLint("MissingPermission")
    private fun current(lm: LocationManager, providers: List<String>, timeoutMs: Long, accept: (Location) -> Boolean = { true }): Location? {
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
                        if (loc != null && result == null && accept(loc)) { result = loc; latch.countDown() }
                    }
                } else {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (result == null && accept(location)) { result = location; latch.countDown() }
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
