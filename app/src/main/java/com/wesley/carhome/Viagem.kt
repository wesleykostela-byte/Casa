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

    /**
     * v85: o hodômetro não anda mais que isto por minuto entre duas leituras (300 km/h, com folga); mais que isso é
     * leitura errada. A folga fixa cobre a leitura em km inteiros, de minuto em minuto.
     */
    private const val ODO_KM_PER_MIN = 5.0
    private const val ODO_SLACK_KM = 2.0
    /** v85: leituras seguidas que precisam concordar para valer um hodômetro que voltou ou pulou. */
    private const val ODO_CONFIRM = 3
    /** v85: o tanque mudou tanto assim de uma leitura para a outra: só vale quando a seguinte confirmar. */
    private const val FUEL_CONFIRM_PTS = 2
    /** v85: abastecimentos com menos que isto entre eles são um só (o ponteiro subindo aos poucos com o carro ligado). */
    private const val REFUEL_MERGE_MS = 10 * 60_000L

    /**
     * v91: o tanque cheio. Depois de encher, o ponteiro fica parado em cima: em 14/12 ficou em 100% por uns 80 km de
     * estrada e chegou a 98% com uns 110 km (2 pontos, 1 L, para uns 110 km), e daí desceu no ritmo normal (9 pontos nos
     * 63 km seguintes). Os km com ele em [FULL_PCT] ou mais saíam de graça e o consumo começava a viagem em 24 km/l e
     * terminava em 15. Agora esse trecho fica fora do consumo (os km e os pontos dele): a conta começa quando o ponteiro
     * desce disso.
     */
    const val FULL_PCT = 98

    /**
     * v85: antes disto (01/01/2026) o relógio da central ainda não acertou a hora (ela liga com a data de fábrica até
     * pegar a hora da rede ou do GPS). Uma leitura assim começava uma viagem com a data errada.
     */
    internal const val CLOCK_FLOOR = 1_767_225_600_000L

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
        /**
         * v85: o menor valor do tanque no trecho desde o último abastecimento (null = ainda não visto). O abastecimento
         * é contado a partir dele: com o carro ligado na bomba o ponteiro sobe aos poucos.
         */
        var segMinFuel: Int? = null,
        /** v91: o que ficou fora do consumo por ser com o tanque cheio ([FULL_PCT]): km, km da gasolina e pontos do tanque. */
        var fullKm: Double = 0.0,
        var fullFuelKm: Double = 0.0,
        var fullPts: Int = 0,
        /**
         * v91: o trecho cheio de agora (o ponteiro ainda em cima): os km, os km da gasolina e o tanque de quando começou.
         * null = fora dele.
         */
        var fullFromKm: Double? = null,
        var fullFromFuelKm: Double? = null,
        var fullFromPct: Int? = null,
        /**
         * v91: a viagem conta o trecho cheio (começou na v91 ou depois). As de antes não sabem onde ele ficou: para elas o
         * consumo usa os litros por ponto da média ([Tanque.lptAll]), que já incluem o trecho cheio.
         */
        var fullTracked: Boolean = true,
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

        /** Litros gastos: os pontos do ponteiro pelos litros por ponto medidos na bomba ([Tanque.lptAll]; até a v90, 0,48). */
        val liters: Double get() = usedPct * Tanque.lptAll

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

        /** v91: o trecho cheio ainda aberto (o ponteiro parado em cima): km, km da gasolina e pontos do tanque até agora. */
        private val openKm: Double get() = fullFromKm?.let { (km - it).coerceAtLeast(0.0) } ?: 0.0
        private val openFuelKm: Double get() = fullFromFuelKm?.let { (fuelKm - it).coerceAtLeast(0.0) } ?: 0.0
        private val openPts: Int get() = fullFromPct?.let { f -> (f - (fuel ?: f)).coerceAtLeast(0) } ?: 0

        /** v91: os km com o tanque cheio que ficaram fora do consumo (os fechados e o de agora). */
        val fullTotalKm: Double get() = fullKm + openKm

        /**
         * O que vale para o consumo real (v91): os km, os km pagos pela gasolina e os litros, sem os trechos com o tanque
         * cheio ([FULL_PCT]), em que o ponteiro não desce e os km saíam de graça.
         */
        val measuredKm: Double get() = (km - fullKm - openKm).coerceAtLeast(0.0)
        val measuredFuelKm: Double get() = (fuelKm - fullFuelKm - openFuelKm).coerceAtLeast(0.0)

        /** Os pontos do ponteiro que valem para o consumo (sem os do trecho cheio). */
        val measuredPts: Double get() = if (fullTracked) (usedPct - fullPts - openPts).coerceAtLeast(0.0) else usedPct

        /** Os litros que valem para o consumo: abaixo do cheio, os litros por ponto de lá ([Tanque.lptBelow]). */
        val measuredLiters: Double get() = measuredPts * (if (fullTracked) Tanque.lptBelow else Tanque.lptAll)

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
            .putOpt("tanque_minimo", segMinFuel)
            .put("cheio_km", fullKm).put("cheio_km_gasolina", fullFuelKm).put("cheio_pontos", fullPts)
            .putOpt("cheio_desde_km", fullFromKm).putOpt("cheio_desde_km_gasolina", fullFromFuelKm).putOpt("cheio_desde_tanque", fullFromPct)
            .put("cheio_medido", fullTracked)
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
                    segMinFuel = int("tanque_minimo"),
                    fullKm = o.optDouble("cheio_km", 0.0), fullFuelKm = o.optDouble("cheio_km_gasolina", 0.0),
                    fullPts = o.optInt("cheio_pontos", 0),
                    fullFromKm = dbl("cheio_desde_km"), fullFromFuelKm = dbl("cheio_desde_km_gasolina"), fullFromPct = int("cheio_desde_tanque"),
                    // v91: gravada antes da v91, a viagem não sabe onde ficou o trecho cheio
                    fullTracked = o.optBoolean("cheio_medido", false),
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

    /** v85: quando entrou o último hodômetro aceito (relógio desde que a central ligou; 0 = nesta abertura, nenhum). */
    private var odoMono = 0L
    /** v85: o hodômetro fora do esperado esperando confirmação, e quantas leituras seguidas já concordaram com ele. */
    private var odoDoubt: Int? = null
    private var odoDoubtHits = 0
    /** v85: o tanque que mudou demais de uma leitura para a outra, esperando a próxima confirmar. */
    private var fuelDoubt: Int? = null

    /** Esquece as leituras em dúvida (viagem nova, app reaberto). Com a trava. */
    private fun forgetDoubts() {
        odoMono = 0L
        odoDoubt = null
        odoDoubtHits = 0
        fuelDoubt = null
    }

    /** Avisada a cada mudança (a tela redesenha). */
    @Volatile var listener: (() -> Unit)? = null

    fun init(ctx: Context) {
        dir = try { ctx.applicationContext.filesDir } catch (e: Throwable) { dir }
        Consumo.init(ctx)
        Semana.init(ctx)
        Tanque.init(ctx)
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
            forgetDoubts()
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
            // v85: o relógio da central ainda sem a hora certa (acabou de ligar): a leitura não entra, senão a viagem
            // começava ou acabava pela data de fábrica
            if (now < CLOCK_FLOOR) return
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
                forgetDoubts()
                Registro.i("viagem", "viagem nova (o carro ligou depois de mais de 6 horas desligado, ou a primeira)")
            }
            // tempo desde a última leitura com o carro ligado (para o hodômetro, quando o app acabou de abrir)
            val sinceOnMs = now - t.lastOnAt
            // mais de 5 minutos sem leitura ligada (o app fechado no carro desligado): a bateria recomeça a contar daqui,
            // para uma carga na tomada nesse meio tempo não entrar como gasto negativo
            if (sinceOnMs > BATTERY_GAP_MS) t.batPrev = null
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
                s.odometer?.let { o -> odoStep(t, o, s.gotAt, sinceOnMs) }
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

    /**
     * O hodômetro numa leitura completa (v85). Zero não vale. Voltar, ou pular mais do que o carro anda desde a última
     * leitura aceita (5 km por minuto, mais 2 km de folga), não entra: espera mais duas leituras seguidas que concordem
     * com ele e aí a conta segue dali, sem contar o salto. Antes, um zero no meio (11464, 0, 11465) virava uma viagem de
     * 11 mil km, e um hodômetro que voltava recomeçava a conta. [mono] = o relógio da central na leitura; [sinceOnMs] =
     * o tempo desde a leitura ligada anterior (vale quando o app acabou de abrir e ainda não tem a hora do último
     * hodômetro). Devolve se a leitura entrou. Com a trava.
     */
    internal fun odoStep(t: Trip, o: Int, mono: Long, sinceOnMs: Long): Boolean {
        if (o <= 0) return false
        val last = t.odo
        if (t.startOdo == null || last == null) {
            if (t.startOdo == null) t.startOdo = o
            t.odo = o
            odoMono = mono
            odoDoubt = null
            odoDoubtHits = 0
            return true
        }
        val minutes = when {
            odoMono != 0L && mono >= odoMono -> (mono - odoMono) / 60_000.0
            sinceOnMs in 0..RESET_MS -> sinceOnMs / 60_000.0
            else -> null
        }
        val delta = o - last
        val plausible = delta >= 0 && (minutes == null || delta <= ODO_SLACK_KM + ODO_KM_PER_MIN * minutes)
        if (plausible) {
            t.odo = o
            odoMono = mono
            odoDoubt = null
            odoDoubtHits = 0
            return true
        }
        val d = odoDoubt
        if (d != null && o >= d && o - d <= ODO_SLACK_KM) {
            odoDoubt = o
            odoDoubtHits++
        } else {
            odoDoubt = o
            odoDoubtHits = 1
            Registro.w("viagem", "leitura do hodômetro fora do esperado ($last para $o km): fica de fora até se confirmar")
        }
        if (odoDoubtHits < ODO_CONFIRM) return false
        // três leituras seguidas concordam: é o hodômetro de agora; a conta continua dali, sem o salto
        t.startOdo = o - t.km.roundToInt()
        t.odo = o
        odoMono = mono
        odoDoubt = null
        odoDoubtHits = 0
        Registro.w("viagem", "o hodômetro foi de $last para $o km e se confirmou: a conta da viagem segue dali, sem o salto")
        return true
    }

    /**
     * O tanque numa leitura completa: soma o gasto e reconhece os abastecimentos. v85:
     * - zero (ou mais de 100) não vale: é o carro sem ler o tanque;
     * - uma mudança de [REFUEL_PTS] pontos ou mais de uma leitura para a seguinte só entra quando a próxima confirmar
     *   (o ponteiro balança em subida e em curva: 53, 45, 53 virava um abastecimento de mentira e 4 L a mais);
     * - o abastecimento conta a partir do menor valor do trecho (com o carro ligado na bomba o ponteiro sobe aos poucos,
     *   20, 23, 26..., e de 3 em 3 pontos não era visto: o gasto do trecho sumia); dois em menos de 10 minutos são um só.
     * v91: um trecho que começa com o tanque cheio ([FULL_PCT]) fica fora do consumo até o ponteiro descer disso.
     * Com a trava.
     */
    internal fun fuelStep(t: Trip, pct: Int, now: Long) {
        if (pct <= 0 || pct > 100) return
        val last = t.fuel
        if (t.startFuel == null || last == null) {
            t.startFuel = t.startFuel ?: pct
            t.segStartFuel = pct
            t.segMinFuel = pct
            t.fuel = pct
            fuelDoubt = null
            if (pct >= FULL_PCT) openFull(t, pct)
            return
        }
        if (kotlin.math.abs(pct - last) >= REFUEL_PTS) {
            val d = fuelDoubt
            if (d == null || kotlin.math.abs(pct - d) > FUEL_CONFIRM_PTS) {
                // primeira leitura do salto: espera a próxima
                fuelDoubt = pct
                return
            }
        }
        fuelDoubt = null
        val segMin = minOf(t.segMinFuel ?: last, last)
        val recent = t.refuels.lastOrNull()?.takeIf { now - it.at in 0 until REFUEL_MERGE_MS }
        val segStart = t.segStartFuel ?: segMin
        if (pct >= segMin + REFUEL_PTS) {
            // abasteceu: o trecho gastou do começo dele até o menor valor
            closeFull(t, segMin)
            t.fuelUsedPct += (segStart - segMin).coerceAtLeast(0)
            // v91: a viagem começou cheia e este é o primeiro abastecimento dela (para os litros da bomba, [Tanque])
            val startedFull = t.refuels.isEmpty() && (t.startFuel ?: 0) >= FULL_PCT
            val r = if (recent != null) {
                // o mesmo abastecimento, o ponteiro ainda subindo
                Refuel(recent.at, recent.fromPct, pct).also { t.refuels[t.refuels.size - 1] = it }
            } else {
                Registro.i("viagem", "abastecimento: o tanque foi de $segMin% para $pct%")
                Refuel(now, segMin, pct).also { t.refuels += it }
            }
            try { Tanque.onRefuel(r.at, r.fromPct, r.toPct, startedFull) } catch (e: Exception) { }
            t.segStartFuel = pct
            t.segMinFuel = pct
            if (pct >= FULL_PCT) openFull(t, pct)
        } else if (recent != null && pct > segStart && segMin >= segStart) {
            // v91: o ponteiro ainda subindo logo depois de abastecer, menos de 5 pontos de cada vez (nada gasto desde
            // então): é o mesmo abastecimento, e o trecho começa daqui (senão, de 96% para 100%, o cheio não era visto)
            val r = Refuel(recent.at, recent.fromPct, pct).also { t.refuels[t.refuels.size - 1] = it }
            try { Tanque.onRefuel(r.at, r.fromPct, r.toPct, false) } catch (e: Exception) { }
            t.segStartFuel = pct
            t.segMinFuel = pct
            if (pct >= FULL_PCT) {
                if (t.fullFromPct == null) openFull(t, pct) else t.fullFromPct = pct
            }
        } else {
            t.segMinFuel = minOf(segMin, pct)
            if (t.fullFromPct != null && pct < FULL_PCT) closeFull(t, pct)
        }
        t.fuel = pct
    }

    /** v91: o trecho começa com o tanque cheio: daqui até o ponteiro descer de [FULL_PCT], nada entra no consumo. */
    private fun openFull(t: Trip, pct: Int) {
        t.fullFromKm = t.km
        t.fullFromFuelKm = t.fuelKm
        t.fullFromPct = pct
    }

    /** v91: o ponteiro desceu do cheio (ou abasteceu de novo): os km e os pontos do trecho cheio saem do consumo. */
    private fun closeFull(t: Trip, pct: Int) {
        val from = t.fullFromPct ?: return
        val km = (t.km - (t.fullFromKm ?: t.km)).coerceAtLeast(0.0)
        t.fullKm += km
        t.fullFuelKm += (t.fuelKm - (t.fullFromFuelKm ?: t.fuelKm)).coerceAtLeast(0.0)
        t.fullPts += (from - pct).coerceAtLeast(0)
        t.fullFromKm = null
        t.fullFromFuelKm = null
        t.fullFromPct = null
        Registro.i("viagem", "o ponteiro do tanque saiu do cheio ($from% para $pct%) depois de ${km.roundToInt()} km: esse trecho fica fora do consumo")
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
        forgetDoubts()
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
