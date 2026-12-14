package com.wesley.carhome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * A viagem (v71): começa na primeira partida do carro, continua pelas paradas e recomeça depois de 6 horas com o carro
 * desligado, ou no botão "Nova viagem". Conta pelas leituras do vigia do carro ([CarWatch]):
 * - a cada 5 s (leitura curta): tempo ligado, tempo com o motor a combustão ligado e a distância em cada modo (EV ou
 *   HEV), pela velocidade;
 * - a cada minuto (leitura completa): o hodômetro, o tanque (com os abastecimentos) e a bateria.
 * Os quilômetros vêm do hodômetro; a parte no EV é a proporção medida pela velocidade. Fica guardada no aparelho: a
 * central reabre o app várias vezes por dia.
 */
object Viagem {
    /** Sem o carro ligado por mais que isto, a próxima partida começa outra viagem. */
    const val RESET_MS = 6 * 60 * 60_000L
    /** O tanque subiu pelo menos isto (em pontos de %) de uma leitura para outra: foi abastecido. */
    const val REFUEL_PTS = 5
    /** Km por ponto de % da bateria até medir (King DM-i com 18,3 kWh, uns 15 kWh a cada 100 km). */
    const val DEFAULT_KM_PER_PCT = 1.2
    /** A reserva da bateria que a autonomia elétrica da BYD não conta (o HEV segura a carga perto disso). */
    const val BATTERY_RESERVE_PCT = 20.0
    /** Sem leitura com o carro ligado por mais que isto, a bateria recomeça a contar (pode ter ido para a tomada). */
    private const val BATTERY_GAP_MS = 5 * 60_000L
    /** Intervalo máximo entre duas leituras que ainda conta (sem leitura por mais tempo, o trecho não entra). */
    private const val MAX_GAP_MS = 30_000L
    private const val FILE = "viagem.json"

    class Refuel(val at: Long, val fromPct: Int, val toPct: Int)

    /** O estado da viagem. Os números só mudam pelo [Viagem] (com a trava dele). */
    class Trip(
        val startedAt: Long,
        var lastOnAt: Long,
        var startOdo: Int? = null,
        var odo: Int? = null,
        var startFuel: Int? = null,
        var fuel: Int? = null,
        var segStartFuel: Int? = null,
        var fuelUsedPct: Double = 0.0,
        var startBattery: Double? = null,
        var battery: Double? = null,
        var onMs: Long = 0L,
        var engineMs: Long = 0L,
        var engineKnownMs: Long = 0L,
        var evKm: Double = 0.0,
        var otherKm: Double = 0.0,
        val refuels: MutableList<Refuel> = mutableListOf(),
        /** Distância no modo HEV (o carro informou que não era EV), pela velocidade; parte de [otherKm] (v76). */
        var hevKm: Double = 0.0,
        /**
         * Pontos de % da bateria gastos com o carro ligado (v81): a soma das quedas menos as subidas entre leituras com
         * o carro ligado. O que a tomada põe com o carro desligado não entra. Negativo = o motor carregou a bateria.
         */
        var batUsedPct: Double = 0.0,
        /** A última leitura da bateria com o carro ligado (null = começar a contar na próxima). */
        var batPrev: Double? = null,
        /** Quantos km cada ponto de % da bateria dá, medido pela autonomia elétrica da BYD (null = ainda não medido). */
        var kmPerPct: Double? = null,
    ) {
        /** Quilômetros rodados: pelo hodômetro; sem ele, pela velocidade. */
        val km: Double get() {
            val a = startOdo
            val b = odo
            return if (a != null && b != null && b >= a) (b - a).toDouble() else evKm + otherKm
        }

        /** A parte da viagem no modo EV (0 a 1), pela distância medida em cada modo; null = ainda sem distância. */
        val evShare: Double? get() {
            val total = evKm + otherKm
            return if (total < 0.05) null else evKm / total
        }

        /** Pontos de % do tanque gastos (os abastecimentos não contam). */
        val usedPct: Double get() = fuelUsedPct + ((segStartFuel ?: 0) - (fuel ?: 0)).coerceAtLeast(0)

        /** Litros gastos, pelo tanque de 48 L. */
        val liters: Double get() = usedPct * CarState.TANK_L / 100.0

        /**
         * Quilômetros no modo HEV pelo hodômetro (v76): os quilômetros da viagem vezes a parte medida no HEV pela
         * velocidade (a velocidade perde os trechos em que o app estava fechado; o hodômetro não).
         */
        val hevOdoKm: Double get() {
            val total = evKm + otherKm
            return if (total < 0.05) 0.0 else km * (hevKm / total).coerceIn(0.0, 1.0)
        }

        /**
         * Os pontos de bateria que contam como gastos (v83): o maior entre a soma feita com o carro ligado ([batUsedPct])
         * e a queda desde o começo da viagem. A soma só existe desde a v81. Numa viagem que começou antes da atualização,
         * como a de 13/12, a queda da manhã (82% para 31%) ficava de fora, e o consumo da gasolina continuava inflado,
         * parecido com o da BYD. Com carga na tomada no meio da viagem, a soma é maior que a queda e vale a soma.
         */
        val batUsed: Double get() {
            val s = startBattery ?: return batUsedPct
            val b = battery ?: return batUsedPct
            return maxOf(batUsedPct, s - b)
        }

        /** Os km que a bateria pagou (v81): os pontos gastos vezes os km por ponto. Negativo = o motor guardou na bateria. */
        val batteryKm: Double get() = batUsed * (kmPerPct ?: DEFAULT_KM_PER_PCT)

        /**
         * Os km que a gasolina pagou (v81): todos menos os que a bateria pagou. É a base do consumo real: na viagem de
         * 13/12 a bateria saiu da tomada com 82% e pagou uns 60 km, que antes entravam como se fossem da gasolina.
         */
        val fuelKm: Double get() = (km - batteryKm).coerceAtLeast(0.0)

        /** Parte do tempo ligado com o motor a combustão funcionando (0 a 1); null = o carro não informou. */
        val engineShare: Double? get() = if (engineKnownMs < 60_000L) null else engineMs.toDouble() / engineKnownMs

        fun toJson(): JSONObject = JSONObject()
            .put("inicio", startedAt).put("ultimo_ligado", lastOnAt)
            .putOpt("hodometro_inicio", startOdo).putOpt("hodometro", odo)
            .putOpt("tanque_inicio", startFuel).putOpt("tanque", fuel).putOpt("tanque_trecho", segStartFuel)
            .put("tanque_gasto", fuelUsedPct)
            .putOpt("bateria_inicio", startBattery).putOpt("bateria", battery)
            .put("ligado_ms", onMs).put("motor_ms", engineMs).put("motor_conhecido_ms", engineKnownMs)
            .put("km_ev", evKm).put("km_outros", otherKm).put("km_hev", hevKm)
            .put("bateria_gasta", batUsedPct).putOpt("bateria_anterior", batPrev).putOpt("km_por_ponto", kmPerPct)
            .put("abastecimentos", JSONArray().apply {
                refuels.forEach { put(JSONObject().put("em", it.at).put("de", it.fromPct).put("para", it.toPct)) }
            })

        companion object {
            fun fromJson(o: JSONObject): Trip {
                fun int(k: String): Int? = if (o.has(k) && !o.isNull(k)) o.optInt(k) else null
                fun dbl(k: String): Double? = if (o.has(k) && !o.isNull(k)) o.optDouble(k).takeIf { !it.isNaN() } else null
                val refuels = mutableListOf<Refuel>()
                o.optJSONArray("abastecimentos")?.let { a ->
                    for (i in 0 until a.length()) a.optJSONObject(i)?.let { r -> refuels += Refuel(r.optLong("em"), r.optInt("de"), r.optInt("para")) }
                }
                return Trip(
                    startedAt = o.getLong("inicio"),
                    lastOnAt = o.optLong("ultimo_ligado", o.getLong("inicio")),
                    startOdo = int("hodometro_inicio"), odo = int("hodometro"),
                    startFuel = int("tanque_inicio"), fuel = int("tanque"), segStartFuel = int("tanque_trecho"),
                    fuelUsedPct = o.optDouble("tanque_gasto", 0.0),
                    startBattery = dbl("bateria_inicio"), battery = dbl("bateria"),
                    onMs = o.optLong("ligado_ms"), engineMs = o.optLong("motor_ms"), engineKnownMs = o.optLong("motor_conhecido_ms"),
                    evKm = o.optDouble("km_ev", 0.0), otherKm = o.optDouble("km_outros", 0.0),
                    refuels = refuels,
                    // viagens de antes da v76: o que não era EV era quase todo HEV
                    hevKm = o.optDouble("km_hev", o.optDouble("km_outros", 0.0)),
                    batUsedPct = o.optDouble("bateria_gasta", 0.0),
                    batPrev = dbl("bateria_anterior"),
                    kmPerPct = dbl("km_por_ponto"),
                )
            }
        }
    }

    /** A leitura anterior desta abertura do app (para medir o intervalo); null = começar a contar na próxima. */
    private class Sample(val mono: Long, val speed: Double?, val engineOn: Boolean?, val ev: Boolean?)

    private val lock = Any()
    private var trip: Trip? = null
    private var loaded = false
    private var prev: Sample? = null
    private var savedAt = 0L
    @Volatile private var dir: File? = null

    /** Avisada a cada mudança (a tela redesenha). */
    @Volatile var listener: (() -> Unit)? = null

    fun init(ctx: Context) {
        dir = try { ctx.applicationContext.filesDir } catch (e: Throwable) { dir }
        Consumo.init(ctx)
        Semana.init(ctx)
    }

    /** A viagem atual (uma cópia), ou null se nenhuma começou. */
    fun current(ctx: Context? = null): Trip? = synchronized(lock) {
        if (ctx != null) init(ctx)
        ensureLoaded()
        trip?.let { Trip.fromJson(it.toJson()) }
    }

    /** Botão "Nova viagem": apaga a atual; a próxima leitura com o carro ligado começa outra. */
    fun reset(ctx: Context) {
        init(ctx)
        synchronized(lock) {
            ensureLoaded()
            // a conta da viagem recomeça, mas o que ela mediu continua valendo para o consumo real (v76)
            trip?.let { Consumo.onTripEnd(it); Semana.onTripEnd(it) }
            trip = null
            prev = null
            try { dir?.let { File(it, FILE).delete() } } catch (e: Exception) { }
        }
        Registro.i("viagem", "viagem apagada pelo botão Nova viagem")
        listener?.invoke()
    }

    /**
     * Uma leitura do carro. [full] = a leitura completa (com hodômetro, tanque e bateria). [now] é o relógio comum (para
     * as 6 horas e a hora de saída); os intervalos vão pelo relógio desde que a central ligou ([CarState.gotAt]).
     */
    fun onReading(ctx: Context, s: CarState, full: Boolean, now: Long = System.currentTimeMillis()) {
        init(ctx)
        val on = s.on ?: return
        var changed = false
        synchronized(lock) {
            ensureLoaded()
            if (!on) {
                // desligado: o que a tomada puser na bateria até ligar de novo não entra na conta (v81)
                trip?.let { if (it.batPrev != null) { it.batPrev = null; save(it, force = true) } }
                if (prev != null) {
                    prev = null
                    trip?.let { save(it, force = true) }
                }
                return
            }
            var t = trip
            // (o relógio do carro às vezes volta uma hora: só um intervalo maior que 6 horas para a frente recomeça)
            if (t == null || now - t.lastOnAt > RESET_MS) {
                if (t != null) {
                    Registro.i("viagem", "viagem anterior encerrada: ${summaryLine(t)}")
                    // o consumo real junta as viagens (v76)
                    Consumo.onTripEnd(t)
                    // e o resumo da semana guarda cada viagem (v78)
                    Semana.onTripEnd(t)
                }
                t = Trip(startedAt = now, lastOnAt = now)
                trip = t
                prev = null
                Registro.i("viagem", "viagem nova (o carro ligou depois de mais de 6 horas desligado, ou a primeira)")
            }
            // mais de 5 minutos sem leitura ligada (o app fechado no carro desligado): a bateria recomeça a contar daqui,
            // para uma carga na tomada nesse meio tempo não entrar como gasto negativo
            if (now - t.lastOnAt > BATTERY_GAP_MS) t.batPrev = null
            val p = prev
            if (p != null) {
                val dt = s.gotAt - p.mono
                if (dt in 1..MAX_GAP_MS) {
                    t.onMs += dt
                    p.engineOn?.let { e ->
                        t.engineKnownMs += dt
                        if (e) t.engineMs += dt
                    }
                    val v1 = p.speed
                    val v2 = s.speed ?: v1
                    if (v1 != null && v2 != null) {
                        val km = (v1 + v2) / 2.0 * dt / 3_600_000.0
                        if (p.ev == true) t.evKm += km else t.otherKm += km
                        if (p.ev == false) t.hevKm += km
                    }
                }
            }
            prev = Sample(s.gotAt, s.speed, s.engineOn, s.evMode)
            t.lastOnAt = now
            if (full) {
                s.odometer?.let { o ->
                    // hodômetro que volta (outra leitura, outro carro?) não estraga a conta: recomeça dali
                    if (t.startOdo == null || (t.odo != null && o < t.odo!!)) t.startOdo = o - (t.km.roundToInt().takeIf { t.odo != null } ?: 0)
                    t.odo = o
                }
                s.fuel?.let { fuelStep(t, it, now) }
                s.battery?.let { b -> batteryStep(t, b, s.evRange) }
            }
            changed = true
            save(t, force = full)
        }
        if (changed) listener?.invoke()
    }

    /**
     * A bateria numa leitura completa com o carro ligado (v81): soma o que ela caiu (ou subiu) desde a anterior e mede
     * os km por ponto pela autonomia elétrica da BYD ([evRange]).
     */
    internal fun batteryStep(t: Trip, pct: Double, evRange: Int?) {
        if (t.startBattery == null) t.startBattery = pct
        t.batPrev?.let { t.batUsedPct += it - pct }
        t.batPrev = pct
        t.battery = pct
        kmPerPct(pct, evRange)?.let { k -> t.kmPerPct = t.kmPerPct?.let { it * 0.8 + k * 0.2 } ?: k }
    }

    /**
     * Km por ponto de % da bateria pela autonomia elétrica da BYD: ela conta só o que está acima da reserva (uns 20%).
     * Nas leituras de 11 a 13/12: 80 km com 82%, 33 km com 46% e 10 km com 31% dão de 0,9 a 1,3 km por ponto. Null =
     * bateria baixa demais (abaixo de 30%) ou número fora do razoável.
     */
    internal fun kmPerPct(pct: Double, evRange: Int?): Double? {
        val r = evRange ?: return null
        if (pct < 30.0 || r < 10) return null
        return (r / (pct - BATTERY_RESERVE_PCT)).takeIf { it in 0.6..2.0 }
    }

    /** O tanque numa leitura completa: soma o gasto e reconhece um abastecimento (subiu [REFUEL_PTS] pontos ou mais). */
    internal fun fuelStep(t: Trip, pct: Int, now: Long) {
        val last = t.fuel
        if (t.startFuel == null || last == null) {
            t.startFuel = t.startFuel ?: pct
            t.segStartFuel = pct
            t.fuel = pct
            return
        }
        if (pct >= last + REFUEL_PTS) {
            t.fuelUsedPct += ((t.segStartFuel ?: last) - last).coerceAtLeast(0)
            t.refuels += Refuel(now, last, pct)
            t.segStartFuel = pct
            Registro.i("viagem", "abastecimento: o tanque foi de $last% para $pct%")
        }
        t.fuel = pct
    }

    private fun ensureLoaded() {
        if (loaded) return
        val d = dir ?: return
        loaded = true
        trip = try {
            val f = File(d, FILE)
            if (f.exists()) Trip.fromJson(JSONObject(f.readText())) else null
        } catch (e: Exception) {
            null
        }
    }

    /** Grava no aparelho: na leitura completa (a cada minuto), ao desligar, ou a cada 30 s no máximo. */
    private fun save(t: Trip, force: Boolean) {
        val d = dir ?: return
        val mono = android.os.SystemClock.elapsedRealtime()
        if (!force && mono - savedAt < 30_000L) return
        savedAt = mono
        try {
            val tmp = File(d, "$FILE.tmp")
            tmp.writeText(t.toJson().toString())
            tmp.renameTo(File(d, FILE))
        } catch (e: Exception) { }
    }

    /** Para os testes: esquece a memória (como o app reaberto). */
    internal fun forgetMemory() = synchronized(lock) {
        trip = null
        loaded = false
        prev = null
        savedAt = 0L
    }

    fun summaryLine(t: Trip): String =
        "${t.km.roundToInt()} km, ${CarState.dec(t.liters)} L, EV ${t.evShare?.let { "${(it * 100).roundToInt()}%" } ?: "-"}, " +
            "${t.onMs / 60_000} min ligado"

    // ---------- contas para a tela ----------

    /** Quanto a estrada é mais longa que a linha reta, em média (estimativa para "chega em casa?"). */
    const val ROAD_FACTOR = 1.3

    /** Os quilômetros até em casa pela estrada (estimativa), da distância em linha reta em metros. */
    fun roadKm(straightM: Float): Int = (straightM / 1000.0 * ROAD_FACTOR).roundToInt()

    /** O preço do litro digitado em Configurações ("6,39" ou "6.39"); null = não preenchido. */
    fun price(text: String): Double? = text.trim().replace("R$", "").trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.5..50.0 }

    /** "9 h 12 min", "47 min". */
    fun duration(ms: Long): String {
        val min = (ms / 60_000L).toInt()
        return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    }

    /** "R$ 230", "R$ 12,50" (centavos só abaixo de R$ 100). */
    fun money(v: Double): String {
        val br = java.util.Locale("pt", "BR")
        return if (v >= 100) "R$ " + java.text.NumberFormat.getIntegerInstance(br).format(v.roundToInt())
        else "R$ " + String.format(br, "%.2f", v)
    }
}
