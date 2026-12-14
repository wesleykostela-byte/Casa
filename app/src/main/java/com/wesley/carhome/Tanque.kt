package com.wesley.carhome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v91: quantos litros vale cada ponto do ponteiro do tanque, pelos litros da bomba. Até a v90 a conta era 48 L por 100
 * pontos (0,48 L). Em 14/12 o tanque foi de 27% a 100% com 32,54 L na bomba: 0,446 L por ponto na média. E o ponteiro
 * não é igual de cima a baixo: depois de encher, ele fica parado em cima ([Viagem.FULL_PCT]) enquanto o carro gasta uns
 * [FULL_BAND_L] litros (em 14/12, uns 66 km de gasolina de 100% a 97%); abaixo disso, cada ponto é uns 0,40 L.
 *
 * - [lptAll]: litros por ponto contando o trecho cheio (o gasto da viagem toda, o custo, o resumo da semana);
 * - [lptBelow]: litros por ponto abaixo do trecho cheio (o consumo real, que deixa o trecho cheio de fora).
 *
 * Cada abastecimento de tanque cheio a tanque cheio com os litros falados ("Jarvis, abasteci 32,54 litros") ajusta os
 * dois (a média dos três últimos). Sem nenhum, valem os de 14/12.
 */
object Tanque {
    /** 14/12: 32,54 L para 73 pontos (27% a 100%). */
    const val LPT_ALL_DEFAULT = 0.446
    /** 14/12: (32,54 L - [FULL_BAND_L]) para os 70 pontos de 97% a 27%. */
    const val LPT_BELOW_DEFAULT = 0.40
    /** O que o carro gasta com o ponteiro parado em cima depois de encher até o gatilho (14/12: uns 4,4 L). */
    const val FULL_BAND_L = 4.4
    /** Pontos gastos entre os dois abastecimentos para a conta valer (com poucos, o ponto inteiro do ponteiro pesa). */
    private const val MIN_POINTS = 25
    /** Litros falados até quanto tempo antes de o app ver o ponteiro subir (o carro desligado na bomba). */
    private const val PENDING_MS = 2 * 60 * 60_000L
    /** Um abastecimento visto até quanto tempo antes ainda recebe os litros falados. */
    private const val LATE_MS = 24 * 60 * 60_000L
    private const val KEEP = 3
    private const val FILE = "tanque.json"

    /** Um abastecimento visto pelo ponteiro: quando começou, de quanto a quanto e se o anterior tinha enchido. */
    internal class Refuel(val at: Long, val fromPct: Int, val toPct: Int, val startedFull: Boolean)

    private val lock = Any()
    @Volatile private var dir: File? = null
    private var loaded = false
    private val all = mutableListOf<Double>()
    private val below = mutableListOf<Double>()
    /** Os abastecimentos que já receberam os litros (pela hora em que começaram): não conta duas vezes. */
    private val done = mutableListOf<Long>()
    /** Litros falados antes de o app ver o abastecimento, e quando. */
    private var pending: Pair<Double, Long>? = null
    /** O último abastecimento visto, e se ele encheu (para o próximo saber se começou de tanque cheio). */
    private var last: Refuel? = null
    private var lastFull = false

    /** Para os testes: os valores fixos (null = os do aparelho). */
    @Volatile private var override: Pair<Double, Double>? = null

    fun init(ctx: Context) {
        val d = try { ctx.applicationContext.filesDir } catch (e: Throwable) { null } ?: return
        if (d != dir) synchronized(lock) {
            dir = d
            loaded = false
        }
    }

    val lptAll: Double get() = override?.first ?: synchronized(lock) { load(); all.takeIf { it.isNotEmpty() }?.average() ?: LPT_ALL_DEFAULT }
    val lptBelow: Double get() = override?.second ?: synchronized(lock) { load(); below.takeIf { it.isNotEmpty() }?.average() ?: LPT_BELOW_DEFAULT }

    /**
     * Um abastecimento visto pelo ponteiro ([Viagem], com a trava dela; aqui não se chama a [Viagem]). [at] = quando ele
     * começou (o mesmo a cada leitura do ponteiro ainda subindo); [tripStartedFull] = a viagem começou cheia e não teve
     * outro abastecimento antes (vale na primeira vez, sem o histórico deste arquivo). Entrega os litros falados antes.
     */
    internal fun onRefuel(at: Long, fromPct: Int, toPct: Int, tripStartedFull: Boolean) {
        val apply = synchronized(lock) {
            load()
            val prev = last
            val r = if (prev != null && prev.at == at) {
                Refuel(at, prev.fromPct, toPct, prev.startedFull)
            } else {
                Refuel(at, fromPct, toPct, (prev != null && lastFull) || tripStartedFull)
            }
            last = r
            lastFull = toPct >= Viagem.FULL_PCT
            val p = pending?.takeIf { at - it.second in -PENDING_MS..PENDING_MS && at !in done && lastFull }
            save()
            p?.let { it.first to r }
        }
        if (apply != null) calibrate(apply.first, apply.second)
    }

    /**
     * "abasteci 32,54 litros", "coloquei 30 litros", "abasteci e completei, deu 32 vírgula 54 litros": os litros, ou null
     * se a frase não é sobre um abastecimento feito. Só de 5 a 60 litros (o tanque é de 48), e nunca numa pergunta.
     */
    internal fun litersSaid(text: String): Double? {
        val t = text.lowercase().replace("vírgula", ",").replace("virgula", ",")
        if ('?' in t || Regex("\\bquant[oa]s?\\b").containsMatchIn(t)) return null
        val strong = Regex("\\b(abasteci|coloquei|completei|enchi|botei)\\b").containsMatchIn(t)
        val weak = Regex("\\b(deu|entrou|entraram|foram)\\b").containsMatchIn(t) && Regex("abastec|complet|tanque|bomba").containsMatchIn(t)
        if (!strong && !weak) return null
        val m = Regex("(\\d{1,2})(?:\\s*[,.]\\s*(\\d{1,3}))?\\s*(?:litros?|l)\\b").find(t) ?: return null
        val v = (m.groupValues[1] + (m.groupValues[2].takeIf { it.isNotEmpty() }?.let { ".$it" } ?: "")).toDoubleOrNull() ?: return null
        return v.takeIf { it in 5.0..60.0 }
    }

    /** A frase falada é sobre os litros do abastecimento? Responde na hora (sem o Claude); null = não é. */
    fun answer(ctx: Context, text: String): String? {
        val liters = litersSaid(text) ?: return null
        return pump(ctx, liters)
    }

    /** Os litros da bomba: ajusta a conta com o último abastecimento (ou espera o app ver o ponteiro subir). */
    fun pump(ctx: Context, liters: Double, now: Long = System.currentTimeMillis()): String {
        val app = ctx.applicationContext
        init(app)
        // o que este arquivo viu; senão (abastecimento de antes da v91), o da viagem de agora
        val seen = synchronized(lock) { load(); last?.takeIf { now - it.at in 0..LATE_MS && it.at !in done } }
        val r = seen ?: run {
            val trip = try { Viagem.current(app) } catch (e: Exception) { null }
            val refuels = trip?.refuels.orEmpty()
            val x = refuels.lastOrNull()?.takeIf { now - it.at in 0..LATE_MS && synchronized(lock) { it.at !in done } }
            x?.let {
                val before = refuels.getOrNull(refuels.size - 2)
                Refuel(it.at, it.fromPct, it.toPct, before?.let { b -> b.toPct >= Viagem.FULL_PCT } ?: ((trip?.startFuel ?: 0) >= Viagem.FULL_PCT))
            }
        }
        if (r == null) {
            synchronized(lock) {
                load()
                pending = liters to now
                save()
            }
            Registro.i("tanque", "${text(liters)} L falados; o app ainda não viu o ponteiro subir: entram quando ele subir (até 2 horas)")
            return "Anotei ${text(liters)} litros. Assim que o ponteiro subir, eles entram na conta do consumo."
        }
        return calibrate(liters, r)
    }

    /** Ajusta a conta com um abastecimento e os litros dele; devolve o que falar. */
    private fun calibrate(liters: Double, r: Refuel): String {
        val l = text(liters)
        val pts = 100 - r.fromPct
        val a = liters / pts
        val b = (liters - FULL_BAND_L) / ((Viagem.FULL_PCT - 1) - r.fromPct)
        val why = when {
            !r.startedFull -> "não começou de tanque cheio"
            r.toPct < Viagem.FULL_PCT -> "não encheu"
            pts < MIN_POINTS -> "poucos pontos gastos"
            a !in 0.35..0.60 || b !in 0.30..0.60 -> "conta fora do possível"
            else -> null
        }
        synchronized(lock) {
            load()
            pending = null
            done += r.at
            while (done.size > 10) done.removeAt(0)
            if (why == null) {
                all += a
                below += b
                while (all.size > KEEP) all.removeAt(0)
                while (below.size > KEEP) below.removeAt(0)
            }
            save()
        }
        Registro.i(
            "tanque",
            "abastecimento de ${r.fromPct}% para ${r.toPct}% com $l L na bomba" + if (why == null) {
                ": ${CarState.dec2(a)} L por ponto na média e ${CarState.dec2(b)} abaixo do cheio; a conta usa agora " +
                    "${CarState.dec2(lptAll)} e ${CarState.dec2(lptBelow)}"
            } else {
                " (não ajusta a conta: $why)"
            },
        )
        return when {
            why == null -> "Anotei $l litros do abastecimento de ${r.fromPct}% para ${r.toPct}%. O consumo real passa a contar com eles."
            !r.startedFull -> "Anotei $l litros. Como o tanque não estava cheio antes, esse não ajusta a conta; o próximo de cheio a cheio ajusta."
            r.toPct < Viagem.FULL_PCT -> "Anotei $l litros. Só abastecendo até encher dá para ajustar a conta."
            else -> "Anotei $l litros, mas a conta não mudou: com tão pouco gasto desde o último cheio, o ponteiro não dá precisão."
        }
    }

    /** "32,54" ou "30,0" → "30". */
    private fun text(v: Double): String = when {
        kotlin.math.abs(v - Math.round(v)) < 0.005 -> Math.round(v).toString()
        kotlin.math.abs(v * 10 - Math.round(v * 10)) < 0.05 -> CarState.dec(v)
        else -> CarState.dec2(v)
    }

    private fun load() {
        if (loaded) return
        loaded = true
        all.clear()
        below.clear()
        done.clear()
        pending = null
        last = null
        lastFull = false
        try {
            val f = dir?.let { File(it, FILE) } ?: return
            if (!f.exists()) return
            val o = JSONObject(f.readText())
            fun list(k: String, into: MutableList<Double>) =
                o.optJSONArray(k)?.let { a -> for (i in 0 until a.length()) a.optDouble(i).takeIf { !it.isNaN() }?.let { into += it } }
            list("lpt_media", all)
            list("lpt_abaixo", below)
            o.optJSONArray("feitos")?.let { a -> for (i in 0 until a.length()) done += a.optLong(i) }
            if (o.has("pendente_l")) pending = o.optDouble("pendente_l") to o.optLong("pendente_em")
            o.optJSONObject("ultimo")?.let {
                last = Refuel(it.optLong("em"), it.optInt("de"), it.optInt("para"), it.optBoolean("comecou_cheio"))
            }
            lastFull = o.optBoolean("ultimo_encheu", false)
        } catch (e: Exception) { }
    }

    private fun save() {
        val d = dir ?: return
        try {
            val o = JSONObject()
                .put("lpt_media", JSONArray(all))
                .put("lpt_abaixo", JSONArray(below))
                .put("feitos", JSONArray(done))
                .put("ultimo_encheu", lastFull)
            pending?.let { o.put("pendente_l", it.first).put("pendente_em", it.second) }
            last?.let { o.put("ultimo", JSONObject().put("em", it.at).put("de", it.fromPct).put("para", it.toPct).put("comecou_cheio", it.startedFull)) }
            val tmp = File(d, "$FILE.tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(File(d, FILE))
        } catch (e: Exception) { }
    }

    /** Para os testes: litros por ponto fixos (os testes de antes da v91 contam 0,48). */
    internal fun forTest(all: Double, below: Double) {
        override = all to below
    }

    /** Para os testes: relê o arquivo (como o app reaberto). */
    internal fun reloadForTest() = synchronized(lock) { loaded = false }

    /** Para os testes: esquece tudo (como um aparelho novo). */
    internal fun forgetForTest() = synchronized(lock) {
        override = null
        loaded = false
        try { dir?.let { File(it, FILE).delete() } } catch (e: Exception) { }
    }
}
