package com.wesley.carhome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * O consumo real (v76, ideia do Wesley em 13/12): o número da BYD diverge muito do que o carro faz de verdade. Aqui a
 * conta é a dele: os quilômetros que a gasolina pagou divididos pelos litros que saíram do tanque. Com esse número, o
 * tanque dá ([Autonomia.tank]) e o "chega em casa?" deixam de usar a autonomia da BYD.
 *
 * - Os litros vêm da porcentagem do tanque (48 L; cada 1% são 0,48 L, e os abastecimentos não contam). Por isso o
 *   número só aparece depois de [MIN_LITERS] litros medidos: em trecho curto a conta oscila demais.
 * - Os quilômetros da gasolina (v81) são todos os do hodômetro menos os que a bateria pagou ([Viagem.Trip.fuelKm]).
 *   Na v76 eram os do modo HEV, mas no HEV a bateria carregada na tomada também empurra o carro: em 13/12 ela saiu com
 *   82%, pagou uns 60 km e a conta deu 25 km/l em vez de uns 19. Nas telas continua "no HEV".
 * - O geral é todos os quilômetros pelos litros (aí entra o EV, inclusive com a bateria carregada na tomada).
 * - Junta as últimas viagens, até uns 100 L, e a viagem de agora: o número acompanha o jeito de dirigir sem pular.
 * - v91: sem os trechos com o tanque cheio ([Viagem.FULL_PCT]): depois de encher, o ponteiro fica parado em cima por
 *   uns 100 km e a conta começava alta (em 14/12, 24 km/l de manhã e 15 no fim do dia). E os litros de cada ponto vêm da
 *   bomba ([Tanque]): em 14/12, 32,54 L para 73 pontos, e não os 35 L da conta de 0,48 por ponto.
 */
object Consumo {
    /** Litros medidos para o número aparecer (um pouco mais de 10% do tanque). */
    const val MIN_LITERS = 5.0
    /** A viagem de agora entra na conta do consumo a partir de tantos litros gastos (5 pontos do tanque de 48 L). */
    private const val CURRENT_MIN_LITERS = 2.4
    /** Quilômetros pagos pela gasolina para o número do HEV aparecer. */
    private const val MIN_HEV_KM = 30.0
    /** As viagens antigas saem quando as mais novas já somam isto de litros. */
    private const val WINDOW_LITERS = 100.0
    private const val MAX_TRIPS = 40
    private const val FILE = "consumo.json"
    /** Até a v90, cada ponto do ponteiro valia 0,48 L (48 L por 100 pontos). */
    private const val OLD_LPT = CarState.TANK_L / 100.0

    /**
     * Uma viagem terminada: quando acabou, quilômetros, quilômetros que a gasolina pagou e litros. [fuelKmKnown] = false
     * nas viagens de antes da v81, em que [hevKm] eram os km no modo HEV, com a bateria da tomada junto (v85).
     */
    class Rec(
        val at: Long, val km: Double, val hevKm: Double, private val litersSaved: Double, val fuelKmKnown: Boolean = true,
        /**
         * v91: os pontos do ponteiro (null = só os litros, como os testes de antes) e se são abaixo do trecho cheio
         * ([below]). Com eles, os litros seguem a conta da bomba de agora ([Tanque]): um abastecimento novo ajusta também
         * as viagens guardadas.
         */
        val points: Double? = null,
        val below: Boolean = false,
    ) {
        val liters: Double get() = points?.let { it * (if (below) Tanque.lptBelow else Tanque.lptAll) } ?: litersSaved
    }

    /**
     * v85: a v81 saiu em 13/12/2026, 19:34 (hora de Rondônia/Mato Grosso). Uma viagem que terminou antes disso foi contada
     * do jeito antigo, mesmo que o arquivo já tenha sido regravado com "km_gasolina" pela v81.
     */
    internal const val V81_AT = 1_797_204_860_000L

    /**
     * O consumo de agora. [hevKmL] = km por litro só da gasolina (sem os km da bateria) e [overallKmL] = todos os km
     * pelos litros; null até ter dados suficientes. [liters] = litros medidos.
     */
    class Real(val hevKmL: Double?, val overallKmL: Double?, val liters: Double, val km: Double, val hevKm: Double)

    private val lock = Any()
    private var recs: MutableList<Rec>? = null
    @Volatile private var dir: File? = null

    fun init(ctx: Context) {
        val d = try { ctx.applicationContext.filesDir } catch (e: Throwable) { null } ?: return
        if (d != dir) synchronized(lock) {
            dir = d
            recs = null
        }
    }

    /** Uma viagem acabou (outra começou, ou o botão Nova viagem): entra na conta. */
    fun onTripEnd(t: Viagem.Trip) {
        // v91: só o que vale para o consumo (sem os trechos de tanque cheio); a viagem toda com ele cheio não entra
        if (t.measuredKm < 1.0 && t.measuredLiters <= 0.0) return
        val r = Rec(t.lastOnAt, t.measuredKm, t.measuredFuelKm, t.measuredLiters, points = t.measuredPts, below = t.fullTracked)
        synchronized(lock) {
            val list = load()
            list += r
            trim(list)
            save(list)
        }
        val real = real(null)
        Registro.i(
            "consumo",
            "viagem entrou na conta: ${r.km.roundToInt()} km (${r.hevKm.roundToInt()} pagos pela gasolina, bateria ${CarState.dec(t.batUsed)} pontos), " +
                "${CarState.dec(r.liters)} L" + (if (t.fullTotalKm >= 1.0) " (fora ${t.fullTotalKm.roundToInt()} km com o tanque cheio)" else "") +
                ". " + describe(real),
        )
    }

    /** O consumo das últimas viagens mais a de agora ([current]; null = só as terminadas). */
    fun real(current: Viagem.Trip?): Real = synchronized(lock) {
        val list = load()
        compute(list, current)
    }

    /** A conta (separada para os testes). */
    internal fun compute(list: List<Rec>, trip: Viagem.Trip?): Real {
        // v86: a viagem de agora só entra depois de gastar uns 5 pontos do tanque (2,4 L). Antes disso o tanque (em pontos
        // inteiros) e a conta da bateria pesam demais: em 14/12 o consumo medido foi de 19,5 a 24,3 km/l na primeira hora
        // da viagem e voltou a 19 depois, e a autonomia subiu 150 km à toa. Sem viagens anteriores, ela entra assim mesmo.
        // v91: da viagem de agora, só o que vale para o consumo (sem o trecho com o tanque cheio)
        val current = trip?.takeIf { list.isEmpty() || it.measuredLiters >= CURRENT_MIN_LITERS }
        var km = list.sumOf { it.km }
        var hev = list.sumOf { it.hevKm }
        var liters = list.sumOf { it.liters }
        if (current != null) {
            km += current.measuredKm
            hev += current.measuredFuelKm
            liters += current.measuredLiters
        }
        val enough = liters >= MIN_LITERS
        // v85: o km/l da gasolina só com as viagens da v81 em diante quando elas (com a de agora) já bastam: as de antes
        // contavam os km do modo HEV, com a bateria da tomada junto, e inflavam o número. Sem o bastante, todas.
        val newer = list.filter { it.fuelKmKnown }
        val hevKmL = fuelKmL(newer, current) ?: if (newer.size < list.size) fuelKmL(list, current) else null
        val overall = if (enough) (km / liters).takeIf { it in 3.0..999.0 } else null
        return Real(hevKmL, overall, liters, km, hev)
    }

    /** Km por litro só da gasolina destas viagens mais a de agora; null = poucos litros ou poucos km, ou fora do possível. */
    private fun fuelKmL(list: List<Rec>, current: Viagem.Trip?): Double? {
        var hev = list.sumOf { it.hevKm }
        var liters = list.sumOf { it.liters }
        if (current != null) {
            hev += current.measuredFuelKm
            liters += current.measuredLiters
        }
        // fora do que um King faz no HEV (uns 5 a 40 km/l), a conta está errada (tanque mal lido): não mostra
        return if (liters >= MIN_LITERS && hev >= MIN_HEV_KM) (hev / liters).takeIf { it in 3.0..60.0 } else null
    }


    /** Para o registro e a voz: "consumo real: 17,2 km/l no HEV, 21,4 km/l no geral, em 12,0 L medidos". */
    fun describe(r: Real): String = when {
        r.hevKmL != null || r.overallKmL != null -> "consumo real: " + listOfNotNull(
            r.hevKmL?.let { "${CarState.dec(it)} km/l no HEV" },
            r.overallKmL?.let { "${CarState.dec(it)} km/l no geral" },
        ).joinToString(", ") + ", em ${CarState.dec(r.liters)} L medidos"
        else -> "consumo real: ainda medindo (${CarState.dec(r.liters)} L de ${CarState.dec(MIN_LITERS)} L)"
    }

    /** Tira as viagens mais antigas quando as mais novas já somam [WINDOW_LITERS] (e no máximo [MAX_TRIPS]). */
    internal fun trim(list: MutableList<Rec>) {
        while (list.size > MAX_TRIPS) list.removeAt(0)
        while (list.size > 1 && list.drop(1).sumOf { it.liters } >= WINDOW_LITERS) list.removeAt(0)
    }

    private fun load(): MutableList<Rec> {
        recs?.let { return it }
        val out = mutableListOf<Rec>()
        try {
            val f = dir?.let { File(it, FILE) }
            if (f != null && f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    // v81: os km da gasolina; antes da v81, os km no modo HEV (v85: e ficam marcadas como do jeito antigo)
                    val at = o.optLong("em")
                    val liters = o.optDouble("litros", 0.0)
                    out += Rec(
                        at, o.optDouble("km", 0.0), o.optDouble("km_gasolina", o.optDouble("km_hev", 0.0)), liters,
                        fuelKmKnown = isNewer(o.has("km_gasolina"), at),
                        // v91: antes, os litros eram os pontos vezes 0,48; agora os pontos seguem a conta da bomba
                        points = if (o.has("pontos")) o.optDouble("pontos") else liters / OLD_LPT,
                        below = o.optBoolean("abaixo_do_cheio", false),
                    )
                }
            }
        } catch (e: Exception) { }
        recs = out
        return out
    }

    private fun save(list: List<Rec>) {
        val d = dir ?: return
        try {
            val a = JSONArray()
            // v85: as do jeito antigo continuam com "km_hev", para não virarem "da gasolina" ao regravar
            list.forEach {
                val o = JSONObject().put("em", it.at).put("km", it.km).put(if (it.fuelKmKnown) "km_gasolina" else "km_hev", it.hevKm).put("litros", it.liters)
                it.points?.let { p -> o.put("pontos", p).put("abaixo_do_cheio", it.below) }
                a.put(o)
            }
            val tmp = File(d, "$FILE.tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(File(d, FILE))
        } catch (e: Exception) { }
    }

    /** v85: a viagem guardada foi contada do jeito da v81 (km pagos pela gasolina)? Pelo campo e por quando acabou. */
    internal fun isNewer(hasFuelKm: Boolean, at: Long): Boolean = hasFuelKm && at >= V81_AT

    /** Para os testes: esquece a memória (como o app reaberto). */
    internal fun forgetMemory() = synchronized(lock) { recs = null }
}
