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
                s.battery?.let { b ->
                    if (t.startBattery == null) t.startBattery = b
                    t.battery = b
                }
            }
            changed = true
            save(t, force = full)
        }
        if (changed) listener?.invoke()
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
