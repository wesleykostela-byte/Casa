package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * O app do celular (v101, pedido do Wesley em 15/12): o Jarvis da central manda o estado do carro para o Firebase dele, e
 * o app "Jarvis Celular" lê de lá. Com o carro ligado, a cada minuto; ao desligar, na hora (a BYD fecha o app uns 2 s
 * depois, então às vezes não dá tempo: aí vale o do último minuto); desligado e com a central acordada (carregando na
 * tomada), a cada 10 minutos se a bateria mudou.
 *
 * Vai: ligado, marcha, velocidade, bateria, tanque, autonomias, hodômetro, temperatura lá fora, janelas, portas, travas,
 * pneus, ar, onde o carro está, a viagem e o placar. Só para o banco dele (com login); nada no registro além de "enviado".
 */
object Celular {
    private const val EVERY_ON_MS = 60_000L
    private const val EVERY_OFF_MS = 10 * 60_000L
    private const val LOG_EVERY_MS = 30 * 60_000L
    private const val TRIPS_EVERY_MS = 10 * 60_000L
    @Volatile private var lastTripsAt = 0L
    @Volatile private var configSent = false

    /** v104: as últimas 10 viagens (as guardadas e a de agora), da mais nova para a mais velha. */
    internal fun trips(app: Context, now: Long = System.currentTimeMillis()): List<EstadoCarro.Viagem> =
        Semana.recsSince(app, now - 30L * 24 * 60 * 60_000L, now)
            .filter { it.km >= 0.5 }
            .sortedByDescending { it.endedAt }
            .take(10)
            .map { r ->
                EstadoCarro.Viagem(
                    r.startedAt, r.endedAt, Math.round(r.km * 10.0) / 10.0,
                    if (r.km >= 0.5) (r.evKm / r.km * 100).roundToInt().coerceIn(0, 100) else null,
                    Math.round(r.liters * 10.0) / 10.0,
                )
            }

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "celular").apply { isDaemon = true } }
    @Volatile private var lastSent = 0L
    @Volatile private var sending = false
    @Volatile private var lastLogAt = 0L
    @Volatile private var lastBattery: Int? = null
    @Volatile private var fb: Firebase? = null
    @Volatile private var fbId = ""
    private val clock = SimpleDateFormat("HH:mm:ss", Locale("pt", "BR"))

    private class Prefs(private val cfg: Config) : Firebase.Tokens {
        override var refreshToken: String
            get() = cfg.fbRefresh
            set(v) { cfg.fbRefresh = v }
        override var uid: String
            get() = cfg.fbUid
            set(v) { cfg.fbUid = v }
    }

    /** Entrou no Firebase (endereço, chave e login guardados). */
    fun configured(cfg: Config): Boolean =
        cfg.fbUrl.isNotBlank() && cfg.fbKey.isNotBlank() && cfg.fbRefresh.isNotBlank() && cfg.fbUid.isNotBlank()

    private fun client(app: Context): Firebase? {
        val cfg = Config(app)
        if (cfg.fbUrl.isBlank() || cfg.fbKey.isBlank()) return null
        val id = cfg.fbUrl + "|" + cfg.fbKey
        fb?.takeIf { fbId == id }?.let { return it }
        return Firebase(Net.client(15), cfg.fbUrl, cfg.fbKey, Prefs(cfg)).also { fb = it; fbId = id }
    }

    /**
     * Configurações > Conectar: entra com o e-mail e a senha e já grava o estado do carro no banco, para o teste valer de
     * verdade (fora da thread da tela). Devolve a frase do resultado. v102: o endereço vale como for colado (até o link
     * do console); se o banco indicar outro (outra região), o novo fica guardado.
     */
    fun connect(ctx: Context, email: String, password: String): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!Firebase.urlOk(cfg.fbUrl)) return "Falta o endereço do banco (o que aparece no topo da página do Realtime Database)."
        if (cfg.fbKey.isBlank()) return "Falta a chave de API da Web (engrenagem > Configurações do projeto > Geral)."
        if (email.isBlank() || password.isBlank()) return "Falta o e-mail ou a senha do usuário que você criou no Firebase."
        val f = client(app) ?: return "Falta o endereço do banco ou a chave."
        return try {
            f.signIn(email, password)
            cfg.fbEmail = email.trim()
            configSent = false
            // o teste de verdade: grava o estado agora (com o carro desligado, vai o último que o app tem)
            val e = build(app, offAt = if (CarBubble.carIsOn) null else cfg.fbOffAt.takeIf { it > 0L })
            f.put(EstadoCarro.PATH, e.toJson())
            try {
                if (cfg.tomtomKey.isNotBlank()) {
                    f.put(EstadoCarro.CONFIG_PATH, org.json.JSONObject().put("tomtom", cfg.tomtomKey))
                    configSent = true
                }
                f.put(EstadoCarro.Viagem.PATH, EstadoCarro.Viagem.listJson(trips(app)))
                lastTripsAt = SystemClock.elapsedRealtime()
            } catch (x: Exception) { }
            if (f.dbUrl != cfg.fbUrl) {
                cfg.fbUrl = f.dbUrl
                fbId = cfg.fbUrl + "|" + cfg.fbKey
            }
            lastSent = SystemClock.elapsedRealtime()
            Registro.i("celular", "conectado ao Firebase e o banco recebeu o estado")
            cfg.fbStatus = "conectado às " + clock.format(Date())
            // v106 (auditoria SEG-06): confere se as regras do banco estão fechadas (sem elas, qualquer um lê o carro)
            val aberto = f.regrasFechadas() == false
            if (aberto) Registro.w("celular", "as regras do banco estão ABERTAS: qualquer pessoa com o endereço lê o carro")
            "Conectado: o banco recebeu o estado do carro. Com o carro ligado, ele vai para o celular a cada minuto." +
                if (aberto) "\n\nATENÇÃO: as regras do banco estão abertas, e qualquer pessoa com o endereço consegue ler o carro. " +
                    "No Firebase, em Realtime Database > Regras, cole as regras que estão no LEIA-ME e publique." else ""
        } catch (e: Firebase.Erro) {
            cfg.fbStatus = "não conectou: ${e.motivo}"
            Registro.w("celular", "não conectou: ${e.motivo}")
            "Não conectou: ${e.motivo}."
        } catch (e: Exception) {
            cfg.fbStatus = "não conectou: sem internet (${e.javaClass.simpleName})"
            "Não conectou: sem internet agora (${e.javaClass.simpleName})."
        }
    }

    /**
     * v117 (segunda auditoria, CEL2-02): antes de desconectar, um último estado com o aviso "o Jarvis do carro foi
     * desconectado do celular", para o dono saber (antes o celular só parava de receber, em silêncio). Faz rede: fora da
     * linha da tela.
     */
    fun disconnectNotifying(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (configured(cfg)) {
            try {
                cfg.noteSecurity("o Jarvis do carro foi desconectado do celular", send = false)
                val off = if (CarNow.latest()?.on == false) cfg.fbOffAt.takeIf { it > 0L } else null
                client(app)?.put(EstadoCarro.PATH, withServerTime(build(app, off)))
            } catch (e: Exception) {
                Registro.w("celular", "o último estado antes de desconectar não foi: ${e.javaClass.simpleName}")
            }
        }
        disconnect(app)
    }

    /** Desconecta (o carro para de mandar). */
    fun disconnect(ctx: Context) {
        val cfg = Config(ctx.applicationContext)
        cfg.fbRefresh = ""
        cfg.fbUid = ""
        cfg.fbStatus = "desconectado"
        fb = null
        Registro.i("celular", "desconectado do Firebase")
    }

    /** O vigia do carro, a cada leitura: manda a cada minuto ligado; desligado (central acordada), se a bateria mudou. */
    fun onReading(ctx: Context, s: CarState) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!configured(cfg)) return
        val now = SystemClock.elapsedRealtime()
        if (s.on == true) {
            if (KeepAlive.recentWithin(lastSent, now, EVERY_ON_MS)) return
            send(app, offAt = null, why = "ligado")
        } else if (s.on == false) {
            if (KeepAlive.recentWithin(lastSent, now, EVERY_OFF_MS)) return
            val bat = s.battery?.roundToInt() ?: return
            if (bat == lastBattery) return
            // v106 (auditoria CEL-02): sem a hora de desligar guardada (o app reaberto com o carro já desligado), fica a hora
            // desta primeira leitura desligada, marcada como aproximada, e não a de cada envio (cada envio virava um
            // "desligou agora": a hora errada, as travas nunca valiam e o aviso de janela aberta se repetia)
            val off = cfg.fbOffAt.takeIf { it > 0L } ?: System.currentTimeMillis().also {
                cfg.fbOffAt = it
                cfg.fbOffApprox = true
            }
            send(app, offAt = off, why = "desligado (bateria mudou)")
        }
    }

    /** O carro desligou: manda já (a BYD fecha o app uns 2 s depois). */
    fun onCarOff(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!configured(cfg)) return
        val at = System.currentTimeMillis()
        cfg.fbOffAt = at
        cfg.fbOffApprox = false
        // v104: a bateria na hora de desligar (subindo depois = carregando na tomada)
        cfg.fbOffBattery = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt }?.battery?.roundToInt() ?: -1
        send(app, offAt = at, why = "desligou", force = true)
    }

    /**
     * v109 (auditoria SEG-03): a casa, o raio ou o PIN do portão mudou no carro: manda já, para o celular avisar o dono (se
     * não foi ele, ele fica sabendo).
     */
    /** v117 (auditoria CEL2-06): perto de casa, até esta distância, a posição e a rua não vão para a nuvem. */
    const val NEAR_HOME_PRIVATE_M = 500

    /** v117: a distância de casa que vai para a nuvem: 0 em casa (até 100 m), de 100 em 100 m até 1 km, depois de km em km. */
    internal fun roundHomeM(m: Int): Int = when {
        m <= 100 -> 0
        m < 1_000 -> ((m + 99) / 100) * 100
        else -> ((m + 500) / 1_000) * 1_000
    }

    fun gateAreaChanged(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!configured(cfg)) return
        val off = if (CarNow.latest()?.on == false) cfg.fbOffAt.takeIf { it > 0L } else null
        send(app, offAt = off, why = "o portão mudou", force = true)
    }

    /** O carro ligou: o "desligado às" anterior não vale mais. */
    fun onCarOn(ctx: Context) {
        val cfg = Config(ctx.applicationContext)
        cfg.fbOffAt = 0L
        cfg.fbOffApprox = false
    }

    private fun send(app: Context, offAt: Long?, why: String, force: Boolean = false) {
        if (sending && !force) return
        sending = true
        lastSent = SystemClock.elapsedRealtime()
        worker.execute {
            val cfg = Config(app)
            try {
                val f = client(app) ?: return@execute
                // v106 (auditoria CEL-03): no desligar, primeiro o essencial (desligado, janelas, portas, travas), já pronto,
                // e só depois o resto (estatísticas, placar, revisão): a BYD fecha o app uns 2 s depois de desligar
                if (why == "desligou") {
                    // v117 (auditoria CEL2-04): o curto com PATCH (só os campos do desligar), sem apagar o resto do último completo
                    try {
                        f.patch(EstadoCarro.PATH, withServerTime(build(app, offAt, light = true)))
                    } catch (x: Exception) {
                        Registro.w("celular", "o estado curto do desligar não foi: ${x.javaClass.simpleName}")
                    }
                }
                val e = build(app, offAt)
                f.put(EstadoCarro.PATH, withServerTime(e))
                // o banco indicou outro endereço (outra região): fica o novo
                if (f.dbUrl != cfg.fbUrl) {
                    cfg.fbUrl = f.dbUrl
                    fbId = cfg.fbUrl + "|" + cfg.fbKey
                }
                lastBattery = e.bateria
                // v104: a chave do TomTom para o mapa de satélite do celular (uma vez; só o usuário lê no banco)
                if (!configSent && cfg.tomtomKey.isNotBlank()) {
                    try {
                        f.put(EstadoCarro.CONFIG_PATH, org.json.JSONObject().put("tomtom", cfg.tomtomKey))
                        configSent = true
                    } catch (x: Exception) { }
                }
                // v104: as últimas viagens (ao conectar, ao desligar e a cada 10 minutos)
                val mono = SystemClock.elapsedRealtime()
                if (why == "conectado" || why == "desligou" || !KeepAlive.recentWithin(lastTripsAt, mono, TRIPS_EVERY_MS)) {
                    try {
                        f.put(EstadoCarro.Viagem.PATH, EstadoCarro.Viagem.listJson(trips(app)))
                        lastTripsAt = mono
                    } catch (x: Exception) { }
                }
                cfg.fbStatus = "enviado às " + clock.format(Date()) + " ($why)"
                val now = SystemClock.elapsedRealtime()
                if (why != "ligado" || !KeepAlive.recentWithin(lastLogAt, now, LOG_EVERY_MS)) {
                    lastLogAt = now
                    Registro.i("celular", "estado enviado ao celular ($why)")
                }
            } catch (e: Firebase.Erro) {
                cfg.fbStatus = "não enviei: ${e.motivo}"
                Registro.w("celular", "não enviei ao celular: ${e.motivo}")
            } catch (e: Exception) {
                cfg.fbStatus = "não enviei: sem internet (${e.javaClass.simpleName})"
            } finally {
                sending = false
            }
        }
    }

    /** O mais novo de cada dado entre as leituras do carro (a rápida, a curta e a completa). */
    private fun <T> pick(list: List<CarState>, f: (CarState) -> T?): T? = list.firstNotNullOfOrNull(f)

    private fun <T> pickList(list: List<CarState>, f: (CarState) -> List<T?>): List<T?>? =
        list.map(f).firstOrNull { l -> l.any { it != null } }

    /**
     * v106 (auditoria CEL-04): o JSON do estado com a hora do servidor do Firebase ("srv"), que o celular usa para acertar
     * os horários quando o relógio da central pula.
     */
    private fun withServerTime(e: EstadoCarro): org.json.JSONObject =
        e.toJson().put("srv", org.json.JSONObject().put(".sv", "timestamp"))

    /** O estado de agora, montado com as últimas leituras do carro, a posição, a viagem e o placar. [light]: só o essencial. */
    internal fun build(app: Context, offAt: Long?, light: Boolean = false): EstadoCarro {
        val reads = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).sortedByDescending { it.gotAt }
        return build(app, reads, offAt, light)
    }

    internal fun build(app: Context, reads: List<CarState>, offAt: Long?, light: Boolean = false): EstadoCarro {
        val now = System.currentTimeMillis()
        val fuel = pick(reads) { it.fuel }
        val evRange = pick(reads) { it.evRange }
        val real = if (light) null else try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        val calc = if (light) null else try { Autonomia.calc(app, fuel, evRange, real, withHome = false) } catch (e: Exception) { null }
        val fix = try { CarLocation.lastFix(app) } catch (e: Exception) { null }
        val trip = if (light) null else try { Viagem.current(app) } catch (e: Exception) { null }
        val placar = if (light) null else try { Placar.resumo(app, now) } catch (e: Exception) { null }
        val cfg = Config(app)
        // v104: os km da semana e do mês (com ou sem o preço do litro) e o placar (só com o preço)
        val price = Viagem.price(cfg.fuelPrice)
        val stats = if (light) null else try {
            val recs = Semana.recsSince(app, minOf(Placar.startOfMonth(now), now - 7 * 24 * 60 * 60_000L), now)
            Placar.resumoOf(recs, now, price ?: 0.0, Placar.sedanOf(cfg), Placar.kwhOf(cfg.kwhPrice))
        } catch (e: Exception) { null }
        val home = cfg.home()
        val here = try { CarLocation.lastNamed() } catch (e: Exception) { null }
        val bat = pick(reads) { it.battery }?.roundToInt()
        val tyres = pickList(reads) { it.tyres }
        val alerts = pickList(reads) { s ->
            List(4) { i ->
                val state = s.tyreStates.getOrNull(i)
                val leak = s.leaks.getOrNull(i)
                if (state == null && leak == null) null else state == 2 || leak == 1 || leak == 2
            }
        }
        val on = if (offAt != null) false else pick(reads) { it.on }
        val realM = if (home != null && fix != null) CarLocation.distanceM(fix.lat, fix.lon, home.first, home.second).roundToInt() else null
        // v117 (segunda auditoria, CEL2-06): a distância arredondada (com três estados de lugares diferentes, os metros exatos
        // davam a casa com poucos metros de erro); perto de casa (até 500 m), nem a posição nem a rua vão
        val casaM = realM?.let { roundHomeM(it) }
        val nearHome = realM != null && realM <= NEAR_HOME_PRIVATE_M
        // v106 (auditoria SEG-10): em casa, a posição não vai para a nuvem (o celular mostra "Em casa")
        val showFix = fix?.takeIf { !nearHome }
        return EstadoCarro(
            em = now,
            ligado = on,
            desligadoEm = if (on == false) offAt else null,
            marcha = pick(reads) { it.gear },
            velocidade = pick(reads) { it.speed }?.roundToInt(),
            bateria = bat,
            tanque = fuel,
            autonomiaTotal = calc?.range,
            autonomiaEletrica = evRange,
            autonomiaTanque = calc?.tank?.km,
            hodometro = pick(reads) { it.odometer },
            fora = pick(reads) { it.outside },
            janelas = pickList(reads) { it.windows } ?: List(4) { null },
            portas = pickList(reads) { it.doors } ?: List(6) { null },
            travas = pickList(reads) { it.locks } ?: List(4) { null },
            pneusPsi = tyres?.map { k -> k?.let { CarState.psi(it) } } ?: List(4) { null },
            pneusAlerta = alerts?.map { it == true } ?: List(4) { false },
            arLigado = pick(reads) { it.acOn },
            arTemp = pick(reads) { it.acTemp },
            lat = showFix?.lat?.let { Math.round(it * 1e5) / 1e5 },
            lon = showFix?.lon?.let { Math.round(it * 1e5) / 1e5 },
            localEm = showFix?.let { now - it.ageMs },
            viagemKm = trip?.km?.roundToInt(),
            viagemLitros = trip?.liters?.let { Math.round(it * 10.0) / 10.0 },
            viagemEvPct = trip?.evShare?.let { (it * 100).roundToInt() },
            placarHoje = placar?.today?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            placarSemana = placar?.week?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            placarMes = placar?.month?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            versao = try { Abertura.markOf(app) } catch (e: Exception) { 0 },
            lugar = here?.let { listOfNotNull(it.street.takeIf { !nearHome }, it.city).filter { s -> s.isNotBlank() }.joinToString(", ") }?.ifBlank { null },
            casaM = casaM,
            carregando = if (on == false && bat != null && cfg.fbOffBattery >= 0) bat > cfg.fbOffBattery + 1 else null,
            kmL = real?.overallKmL?.let { Math.round(it * 10.0) / 10.0 },
            kmSemana = stats?.week?.km?.roundToInt(),
            kmMes = stats?.month?.km?.roundToInt(),
            evPctMes = stats?.month?.takeIf { it.km >= 1.0 }?.let { (it.evKm / it.km * 100).roundToInt().coerceIn(0, 100) },
            manutencao = if (light) null else try { Manutencao.nextLine(app) } catch (e: Exception) { null },
            desligadoAprox = if (on == false && cfg.fbOffApprox) true else null,
            portaoMudouEm = cfg.gateAreaChangedAt.takeIf { it > 0L },
            portaoMudou = cfg.gateAreaChangedText.ifBlank { null },
            segurancaEm = cfg.securityNoteAt.takeIf { it > 0L },
            seguranca = cfg.securityNote.ifBlank { null },
        )
    }
}
