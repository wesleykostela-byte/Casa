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
 */
object Consumo {
    /** Litros medidos para o número aparecer (um pouco mais de 10% do tanque). */
    const val MIN_LITERS = 5.0
    /** Quilômetros pagos pela gasolina para o número do HEV aparecer. */
    private const val MIN_HEV_KM = 30.0
    /** As viagens antigas saem quando as mais novas já somam isto de litros. */
    private const val WINDOW_LITERS = 100.0
    private const val MAX_TRIPS = 40
    private const val FILE = "consumo.json"

    /** Uma viagem terminada: quando acabou, quilômetros, quilômetros que a gasolina pagou e litros. */
    class Rec(val at: Long, val km: Double, val hevKm: Double, val liters: Double)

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
        if (t.km < 1.0 && t.liters <= 0.0) return
        val r = Rec(t.lastOnAt, t.km, t.fuelKm, t.liters)
        synchronized(lock) {
            val list = load()
            list += r
            trim(list)
            save(list)
        }
        val real = real(null)
        Registro.i(
            "consumo",
            "viagem entrou na conta: ${t.km.roundToInt()} km (${r.hevKm.roundToInt()} pagos pela gasolina, bateria ${CarState.dec(t.batUsedPct)} pontos), " +
                "${CarState.dec(t.liters)} L. " + describe(real),
        )
    }

    /** O consumo das últimas viagens mais a de agora ([current]; null = só as terminadas). */
    fun real(current: Viagem.Trip?): Real = synchronized(lock) {
        val list = load()
        compute(list, current)
    }

    /** A conta (separada para os testes). */
    internal fun compute(list: List<Rec>, current: Viagem.Trip?): Real {
        var km = list.sumOf { it.km }
        var hev = list.sumOf { it.hevKm }
        var liters = list.sumOf { it.liters }
        if (current != null) {
            km += current.km
            hev += current.fuelKm
            liters += current.liters
        }
        val enough = liters >= MIN_LITERS
        // fora do que um King faz no HEV (uns 5 a 40 km/l), a conta está errada (tanque mal lido): não mostra
        val hevKmL = if (enough && hev >= MIN_HEV_KM) (hev / liters).takeIf { it in 3.0..60.0 } else null
        val overall = if (enough) (km / liters).takeIf { it in 3.0..999.0 } else null
        return Real(hevKmL, overall, liters, km, hev)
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
                    // v81: os km da gasolina; antes da v81, os km no modo HEV
                    out += Rec(o.optLong("em"), o.optDouble("km", 0.0), o.optDouble("km_gasolina", o.optDouble("km_hev", 0.0)), o.optDouble("litros", 0.0))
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
            list.forEach { a.put(JSONObject().put("em", it.at).put("km", it.km).put("km_gasolina", it.hevKm).put("litros", it.liters)) }
            val tmp = File(d, "$FILE.tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(File(d, FILE))
        } catch (e: Exception) { }
    }

    /** Para os testes: esquece a memória (como o app reaberto). */
    internal fun forgetMemory() = synchronized(lock) { recs = null }
}
