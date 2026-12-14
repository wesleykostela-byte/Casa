package com.wesley.carhome

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Uma leitura do carro (o que o ajudante devolveu), com as frases para a voz e para a tela.
 * Posições: 0 motorista, 1 passageiro, 2 traseira esquerda, 3 traseira direita (portas: 4 capô,
 * 5 porta-malas). Pneus em kPa, como o carro manda; para falar, em libras (psi).
 */
class CarState(val json: JSONObject) {
    val at: Long = json.optLong("lido_em", System.currentTimeMillis())
    /**
     * Quando a leitura chegou ao app, pelo relógio da central desde que ligou: não pula quando o horário do carro
     * muda (em 12/12 ele voltou uma hora sozinho). É por ele que a tela sabe se o número está velho.
     */
    val gotAt: Long = SystemClock.elapsedRealtime()
    val power: Int? = int("energia")
    val speed: Double? = dbl("velocidade")
    val gear: String? = json.optString("marcha").ifBlank { null }
    val windows: List<Int?> = list("janelas", 4)
    val doors: List<Int?> = list("portas", 6)
    val battery: Double? = dbl("bateria")
    val fuel: Int? = int("tanque")
    val evRange: Int? = int("autonomia_eletrica")
    val fuelRange: Int? = int("autonomia_combustivel")
    val odometer: Int? = int("hodometro")
    val elecUse: Double? = dbl("consumo_eletrico")
    val fuelUse: Double? = dbl("consumo_combustivel")
    val outside: Int? = int("fora")
    val acOn: Boolean? = bool("ar_ligado")
    val acTemp: Int? = int("ar_temp")
    val acTempPassenger: Int? = int("ar_temp_passageiro")
    val fan: Int? = int("ar_vento")
    val acAuto: Boolean? = bool("ar_auto")
    val recirculate: Boolean? = bool("ar_recircula")
    val tyres: List<Int?> = list("pneus", 4)
    /** Rotação do motor a combustão (rpm); 0 = desligado. */
    val engineRpm: Int? = int("motor_rpm")
    /** No modo EV (pelas constantes da central)? null = não deu para saber. */
    val evMode: Boolean? = bool("modo_ev")
    /**
     * Motor a combustão ligado? No modo EV, sempre desligado: lá o motor fica parado (em 12/12 a central dava 8191 de
     * rotação, que agora o ajudante já entrega como 0). null = a central não informou.
     */
    val engineOn: Boolean? get() = if (evMode == true) false else engineRpm?.let { it > 0 }
    val tyreStates: List<Int?> = list("pneus_estado", 4)
    val leaks: List<Int?> = list("pneus_vazamento", 4)
    val locks: List<Int?> = list("travas", 4)
    val problems: JSONObject? = json.optJSONObject("problemas")
    /** v90: o ACC, a faixa e as luzes para a visão do carro ("painel cena"); null = a leitura não trouxe. */
    val scene: Cena? = json.optJSONObject("cena")?.let { c ->
        fun n(k: String): Int? = if (c.has(k) && !c.isNull(k)) c.optInt(k) else null
        Cena(
            speed = speed, accColor = n("acc_cor"), accSet = n("acc_vel"), accGap = n("acc_dist"), accLead = n("frente"),
            lanePos = n("faixa"), turn = n("seta"), flash = n("pisca"), brake = n("freio"), reverse = n("re"),
            leftLine = n("linha_esq"), rightLine = n("linha_dir"),
        )
    }

    private fun int(k: String): Int? = if (json.has(k) && !json.isNull(k)) json.optInt(k) else null
    private fun dbl(k: String): Double? = if (json.has(k) && !json.isNull(k)) json.optDouble(k).takeIf { !it.isNaN() } else null
    private fun bool(k: String): Boolean? = if (json.has(k) && !json.isNull(k)) json.optBoolean(k) else null
    private fun list(k: String, n: Int): List<Int?> {
        val a: JSONArray = json.optJSONArray(k) ?: return List(n) { null }
        return List(n) { i -> if (i < a.length() && !a.isNull(i)) a.optInt(i) else null }
    }

    /** O carro está ligado (pronto para andar)? null = não deu para ler. */
    val on: Boolean? get() = power?.let { it in 2..4 }

    /** Veio alguma coisa do carro? (sem nada, o problema está em [problems]) */
    val hasData: Boolean
        get() = listOf<Any?>(power, speed, battery, fuel, evRange, fuelRange, outside, acOn, odometer).any { it != null } ||
            (windows + doors + tyres).any { it != null }

    /** Janelas abertas (pelo menos `min`% abertas). */
    fun openWindows(min: Int = 4): List<Int> = windows.indices.filter { (windows[it] ?: 0) >= min }

    val range: Int?
        get() = when {
            evRange != null && fuelRange != null -> evRange + fuelRange
            else -> evRange ?: fuelRange
        }

    /** Algo que merece atenção (para a barra de cima). */
    fun alert(): String? = when {
        leaks.any { it == 1 || it == 2 } -> "Vazamento num pneu"
        tyreStates.any { it == 2 } -> "Pneu com pressão baixa"
        doors.getOrNull(5) == 1 -> "Porta-malas aberto"
        on == false && openWindows().isNotEmpty() -> "Janela aberta"
        else -> null
    }

    /**
     * O que vai para a barra de cima: só um alerta (pneu baixo, porta-malas aberto...). Bateria e
     * tanque ficam no painel do meio da tela (pedido do Wesley, 11/12).
     */
    fun chip(): Pair<String, Boolean>? = alert()?.let { it to true }

    // ---------- frases ----------

    /** Tudo o que foi lido, em frases, para o Claude responder o que foi perguntado. */
    fun summary(): String {
        val s = mutableListOf<String>()
        if (battery != null || evRange != null) {
            s += listOfNotNull(
                battery?.let { "bateria ${it.roundToInt()}%" },
                evRange?.let { "autonomia elétrica ${num(it)} km" },
            ).joinToString(", ").cap() + "."
        }
        if (fuel != null || fuelRange != null) {
            s += listOfNotNull(
                fuel?.let { "tanque $it% (uns ${liters(it).removeSuffix(" L")} litros, de ${TANK_L.roundToInt()})" },
                fuelRange?.let { "autonomia a combustível ${num(it)} km" },
            ).joinToString(", ").cap() + "."
        }
        if (evRange != null && fuelRange != null) s += "Autonomia total ${num(evRange + fuelRange)} km."
        outside?.let { s += "Temperatura lá fora $it °C (sensor do carro)." }
        when (acOn) {
            true -> s += acPhrase()
            false -> s += "Ar-condicionado desligado" + (acTemp?.let { " (marcado em $it °C)" } ?: "") + "."
            null -> {}
        }
        windowsPhrase()?.let { s += it }
        doorsPhrase()?.let { s += it }
        locksPhrase()?.let { s += it }
        tyresPhrase()?.let { s += it }
        val move = listOfNotNull(
            speed?.let { if (it < 1.0) "carro parado" else "velocidade ${it.roundToInt()} km/h" },
            gear?.let { "marcha $it" },
            on?.let { if (it) "ligado" else "desligado" },
        )
        if (move.isNotEmpty()) s += move.joinToString(", ").cap() + "."
        engineOn?.let { on ->
            s += if (on) "Motor a combustão ligado (${num(engineRpm ?: 0)} rpm)." else "Motor a combustão desligado" + (if (evMode == true) " (modo EV)." else ".")
        }
        odometer?.let { s += "Hodômetro ${num(it)} km." }
        val use = listOfNotNull(
            elecUse?.let { "${dec(it)} kWh/100 km" },
            fuelUse?.let { "${dec(it)} L/100 km" },
        )
        if (use.isNotEmpty()) s += "Consumo médio: " + use.joinToString(" e ") + "."
        missing()?.let { s += it }
        return if (s.isEmpty()) "O carro não mandou nenhum dado." else s.joinToString(" ")
    }

    private fun acPhrase(): String {
        val b = StringBuilder("Ar-condicionado ligado")
        acTemp?.let { b.append(" em $it °C") }
        if (acTempPassenger != null && acTempPassenger != acTemp) b.append(" (passageiro $acTempPassenger °C)")
        fan?.let { b.append(", ventilação $it de 7") }
        acAuto?.let { if (it) b.append(", no automático") }
        recirculate?.let { b.append(if (it) ", recirculando o ar de dentro" else ", puxando ar de fora") }
        return b.append(".").toString()
    }

    fun windowsPhrase(): String? {
        if (windows.all { it == null }) return null
        val open = openWindows()
        if (open.isEmpty()) return "Janelas todas fechadas."
        val parts = open.map { i ->
            val p = windows[i] ?: 0
            WINDOW[i] + if (p >= 97) " toda aberta" else " $p% aberta"
        }
        return "Janelas: " + joinPt(parts) + (if (open.size < 4) "; as outras fechadas." else ".")
    }

    fun doorsPhrase(): String? {
        if (doors.all { it == null }) return null
        val open = doors.indices.filter { doors[it] == 1 }
        if (open.isEmpty()) return "Portas, capô e porta-malas fechados."
        return "Aberto agora: " + joinPt(open.map { DOOR[it] }) + "."
    }

    private fun locksPhrase(): String? {
        if (locks.all { it == null }) return null
        val unlocked = locks.indices.filter { locks[it] == 1 }
        return when {
            unlocked.isEmpty() -> "Portas travadas."
            unlocked.size == 4 -> "Portas destravadas."
            else -> "Destravadas: " + joinPt(unlocked.map { DOOR[it] }) + "."
        }
    }

    /** O pneu [i] tem alerta (vazamento, pressão alta ou baixa)? */
    fun tyreAlert(i: Int): Boolean {
        val leak = leaks.getOrNull(i)
        val st = tyreStates.getOrNull(i)
        return leak == 1 || leak == 2 || st == 1 || st == 2
    }

    fun tyresPhrase(): String? {
        if (tyres.all { it == null }) return null
        val values = tyres.indices.filter { tyres[it] != null }.map { i -> "${TYRE[i]} ${psi(tyres[i]!!)} psi" }
        val warn = mutableListOf<String>()
        tyres.indices.forEach { i ->
            when (leaks[i]) {
                1 -> warn += "vazamento rápido no ${TYRE[i]}"
                2 -> warn += "vazamento lento no ${TYRE[i]}"
            }
            when (tyreStates[i]) {
                1 -> warn += "pressão alta no ${TYRE[i]}"
                2 -> warn += "pressão baixa no ${TYRE[i]}"
            }
        }
        val alerts = if (warn.isEmpty()) {
            if (tyreStates.any { it != null }) " Nenhum alerta de pneu." else ""
        } else " Alerta: " + joinPt(warn) + "."
        return "Pneus: " + joinPt(values) + "." + alerts
    }

    /** As partes que não responderam (para o Claude não inventar). */
    fun missing(): String? {
        val wanted = mutableListOf<String>()
        if (battery == null && fuel == null && range == null) wanted += "bateria e tanque"
        if (outside == null && acOn == null) wanted += "ar-condicionado e temperatura"
        if (windows.all { it == null }) wanted += "janelas"
        if (tyres.all { it == null }) wanted += "pneus"
        if (wanted.isEmpty()) return null
        return "Sem leitura de: " + joinPt(wanted) + "."
    }

    /** O motivo das partes que não abriram, curto (para o registro e para o diagnóstico). */
    fun problemsShort(max: Int = 3): String? {
        val p = problems ?: return null
        val keys = p.keys().asSequence().filter { !it.contains('.') }.toList()
        if (keys.isEmpty()) return null
        return keys.take(max).joinToString("; ") { "$it: ${p.optString(it).take(90)}" }
    }

    companion object {
        /** "a janela X" para cada posição. */
        val WINDOW = listOf("do motorista", "do passageiro", "traseira esquerda", "traseira direita")
        val DOOR = listOf("porta do motorista", "porta do passageiro", "porta traseira esquerda", "porta traseira direita", "capô", "porta-malas")
        val TYRE = listOf("dianteiro esquerdo", "dianteiro direito", "traseiro esquerdo", "traseiro direito")
        private val BR = Locale("pt", "BR")

        fun psi(kpa: Int): Int = (kpa * 0.145038).roundToInt()

        fun num(n: Int): String = NumberFormat.getIntegerInstance(BR).format(n)

        fun dec(d: Double): String = String.format(BR, "%.1f", d)

        /** Duas casas: "0,40", "32,54". */
        fun dec2(d: Double): String = String.format(BR, "%.2f", d)

        /** Tanque do BYD King vendido no Brasil: 48 litros (ficha técnica da BYD Brasil e Webmotors, 12/12/2026). */
        const val TANK_L = 48.0

        /** Litros no tanque pela porcentagem: "30 L"; abaixo de 10 L, com uma casa ("2,4 L"). */
        fun liters(pct: Int): String {
            val l = TANK_L * pct.coerceIn(0, 100) / 100.0
            return when {
                l < 0.05 -> "0 L"
                l >= 9.95 -> "${l.roundToInt()} L"
                else -> String.format(BR, "%.1f L", l)
            }
        }

        /**
         * "62%" no tamanho do número e " (30 L)" com metade do tamanho ao lado (pedido do Wesley, 12/12): os
         * litros que sobram no tanque, pela porcentagem. [color] pinta os litros (null = a mesma cor).
         */
        fun fuelText(pct: Int, color: Int? = null): CharSequence {
            val main = "$pct%"
            val extra = " (" + liters(pct) + ")"
            return android.text.SpannableString(main + extra).apply {
                val a = main.length
                val b = main.length + extra.length
                setSpan(android.text.style.RelativeSizeSpan(0.5f), a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (color != null) setSpan(android.text.style.ForegroundColorSpan(color), a, b, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        /** "a, b e c" */
        fun joinPt(items: List<String>): String = when (items.size) {
            0 -> ""
            1 -> items[0]
            else -> items.dropLast(1).joinToString(", ") + " e " + items.last()
        }

        /** "a janela do motorista", "as janelas da frente", "todas as janelas"... */
        fun windowsName(which: List<Int>): String {
            val set = which.toSortedSet()
            return when {
                set.size == 4 -> "todas as janelas"
                set == sortedSetOf(0, 1) -> "as janelas da frente"
                set == sortedSetOf(2, 3) -> "as janelas de trás"
                else -> {
                    val names = set.map { WINDOW[it] }
                    val rest = names.drop(1)
                    "a janela " + names.first() + when (rest.size) {
                        0 -> ""
                        else -> rest.dropLast(1).joinToString("") { ", a $it" } + " e a " + rest.last()
                    }
                }
            }
        }
    }

    private fun String.cap(): String = replaceFirstChar { it.uppercase() }
}
