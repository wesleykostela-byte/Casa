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
            // o teste de verdade: grava o estado agora (com o carro desligado, vai o último que o app tem)
            val e = build(app, offAt = if (CarBubble.carIsOn) null else cfg.fbOffAt.takeIf { it > 0L })
            f.put(EstadoCarro.PATH, e.toJson())
            if (f.dbUrl != cfg.fbUrl) {
                cfg.fbUrl = f.dbUrl
                fbId = cfg.fbUrl + "|" + cfg.fbKey
            }
            lastSent = SystemClock.elapsedRealtime()
            Registro.i("celular", "conectado ao Firebase e o banco recebeu o estado")
            cfg.fbStatus = "conectado às " + clock.format(Date())
            "Conectado: o banco recebeu o estado do carro. Com o carro ligado, ele vai para o celular a cada minuto."
        } catch (e: Firebase.Erro) {
            cfg.fbStatus = "não conectou: ${e.motivo}"
            Registro.w("celular", "não conectou: ${e.motivo}")
            "Não conectou: ${e.motivo}."
        } catch (e: Exception) {
            cfg.fbStatus = "não conectou: sem internet (${e.javaClass.simpleName})"
            "Não conectou: sem internet agora (${e.javaClass.simpleName})."
        }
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
            send(app, offAt = cfg.fbOffAt.takeIf { it > 0L } ?: System.currentTimeMillis(), why = "desligado (bateria mudou)")
        }
    }

    /** O carro desligou: manda já (a BYD fecha o app uns 2 s depois). */
    fun onCarOff(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!configured(cfg)) return
        val at = System.currentTimeMillis()
        cfg.fbOffAt = at
        send(app, offAt = at, why = "desligou", force = true)
    }

    /** O carro ligou: o "desligado às" anterior não vale mais. */
    fun onCarOn(ctx: Context) {
        Config(ctx.applicationContext).fbOffAt = 0L
    }

    private fun send(app: Context, offAt: Long?, why: String, force: Boolean = false) {
        if (sending && !force) return
        sending = true
        lastSent = SystemClock.elapsedRealtime()
        worker.execute {
            val cfg = Config(app)
            try {
                val e = build(app, offAt)
                val f = client(app) ?: return@execute
                f.put(EstadoCarro.PATH, e.toJson())
                // o banco indicou outro endereço (outra região): fica o novo
                if (f.dbUrl != cfg.fbUrl) {
                    cfg.fbUrl = f.dbUrl
                    fbId = cfg.fbUrl + "|" + cfg.fbKey
                }
                lastBattery = e.bateria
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

    /** O estado de agora, montado com as últimas leituras do carro, a posição, a viagem e o placar. */
    internal fun build(app: Context, offAt: Long?): EstadoCarro {
        val reads = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).sortedByDescending { it.gotAt }
        return build(app, reads, offAt)
    }

    internal fun build(app: Context, reads: List<CarState>, offAt: Long?): EstadoCarro {
        val now = System.currentTimeMillis()
        val fuel = pick(reads) { it.fuel }
        val evRange = pick(reads) { it.evRange }
        val real = try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        val calc = try { Autonomia.calc(app, fuel, evRange, real, withHome = false) } catch (e: Exception) { null }
        val fix = try { CarLocation.lastFix(app) } catch (e: Exception) { null }
        val trip = try { Viagem.current(app) } catch (e: Exception) { null }
        val placar = try { Placar.resumo(app, now) } catch (e: Exception) { null }
        val tyres = pickList(reads) { it.tyres }
        val alerts = pickList(reads) { s ->
            List(4) { i ->
                val state = s.tyreStates.getOrNull(i)
                val leak = s.leaks.getOrNull(i)
                if (state == null && leak == null) null else state == 2 || leak == 1 || leak == 2
            }
        }
        val on = if (offAt != null) false else pick(reads) { it.on }
        return EstadoCarro(
            em = now,
            ligado = on,
            desligadoEm = if (on == false) offAt else null,
            marcha = pick(reads) { it.gear },
            velocidade = pick(reads) { it.speed }?.roundToInt(),
            bateria = pick(reads) { it.battery }?.roundToInt(),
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
            lat = fix?.lat?.let { Math.round(it * 1e5) / 1e5 },
            lon = fix?.lon?.let { Math.round(it * 1e5) / 1e5 },
            localEm = fix?.let { now - it.ageMs },
            viagemKm = trip?.km?.roundToInt(),
            viagemLitros = trip?.liters?.let { Math.round(it * 10.0) / 10.0 },
            viagemEvPct = trip?.evShare?.let { (it * 100).roundToInt() },
            placarHoje = placar?.today?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            placarSemana = placar?.week?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            placarMes = placar?.month?.takeIf { it.km >= 0.5 }?.saved?.let { Math.round(it * 100.0) / 100.0 },
            versao = try { Abertura.markOf(app) } catch (e: Exception) { 0 },
        )
    }
}
