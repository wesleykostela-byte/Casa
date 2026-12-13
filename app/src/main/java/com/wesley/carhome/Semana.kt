package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * O resumo da semana no WhatsApp (v78, pedido do Wesley em 13/12): quilômetros, viagens, quanto foi no elétrico, litros
 * e gasto, o consumo real, o motor a combustão, os pneus e a próxima revisão. Vai para o número do registro (o do
 * Wesley) no domingo depois das 18h, na primeira vez que o carro estiver ligado e parado em P; se ele não rodar no
 * domingo, vai na primeira partida depois. Pela voz: "manda o resumo da semana".
 *
 * As viagens terminadas ficam guardadas por 90 dias ([Rec]); a de agora entra também.
 */
object Semana {
    private const val FILE = "viagens.json"
    private const val KEEP_DAYS = 90
    private const val DAY_MS = 24 * 60 * 60_000L
    private const val WHAT = "o resumo da semana"

    /** Uma viagem terminada. */
    class Rec(
        val startedAt: Long,
        val endedAt: Long,
        val km: Double,
        val evKm: Double,
        val hevKm: Double,
        val liters: Double,
        val onMs: Long,
        val engineMs: Long,
        val refuels: Int,
    ) {
        fun toJson(): JSONObject = JSONObject().put("inicio", startedAt).put("fim", endedAt).put("km", km).put("km_ev", evKm)
            .put("km_hev", hevKm).put("litros", liters).put("ligado_ms", onMs).put("motor_ms", engineMs).put("abastecimentos", refuels)

        companion object {
            fun fromJson(o: JSONObject) = Rec(
                o.optLong("inicio"), o.optLong("fim"), o.optDouble("km", 0.0), o.optDouble("km_ev", 0.0), o.optDouble("km_hev", 0.0),
                o.optDouble("litros", 0.0), o.optLong("ligado_ms"), o.optLong("motor_ms"), o.optInt("abastecimentos"),
            )

            /** Da viagem do [Viagem] (a parte no EV e no HEV pelo hodômetro). */
            fun of(t: Viagem.Trip): Rec {
                val total = t.evKm + t.otherKm
                val ev = if (total < 0.05) 0.0 else t.km * (t.evKm / total).coerceIn(0.0, 1.0)
                // v81: os km da gasolina (sem os da bateria), como no consumo real
                return Rec(t.startedAt, t.lastOnAt, t.km, ev, t.fuelKm, t.liters, t.onMs, t.engineMs, t.refuels.size)
            }
        }
    }

    /** As contas da semana. */
    class Week(
        val from: Long,
        val to: Long,
        val trips: Int,
        val km: Double,
        val evKm: Double,
        val hevKm: Double,
        val liters: Double,
        val onMs: Long,
        val engineMs: Long,
        val refuels: Int,
    )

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

    /** Uma viagem acabou: fica guardada (90 dias). */
    fun onTripEnd(t: Viagem.Trip) {
        if (t.km < 0.5 && t.onMs < 60_000L) return
        synchronized(lock) {
            val list = load()
            list += Rec.of(t)
            val limit = System.currentTimeMillis() - KEEP_DAYS * DAY_MS
            list.removeAll { it.endedAt < limit }
            save(list)
        }
    }

    /** As viagens terminadas entre [from] e [to], mais a de agora ([current]) se ela rodou nesse tempo. */
    internal fun week(list: List<Rec>, current: Viagem.Trip?, from: Long, to: Long): Week {
        val inside = list.filter { it.endedAt in from until to } +
            listOfNotNull(current?.takeIf { it.lastOnAt in from until to && (it.km >= 0.5 || it.onMs >= 60_000L) }?.let { Rec.of(it) })
        return Week(
            from, to, inside.size, inside.sumOf { it.km }, inside.sumOf { it.evKm }, inside.sumOf { it.hevKm },
            inside.sumOf { it.liters }, inside.sumOf { it.onMs }, inside.sumOf { it.engineMs }, inside.sumOf { it.refuels },
        )
    }

    /** Os últimos 7 dias até [now]. */
    fun lastWeek(ctx: Context, now: Long = System.currentTimeMillis()): Week {
        init(ctx)
        val current = try { Viagem.current(ctx) } catch (e: Exception) { null }
        return synchronized(lock) { week(load(), current, now - 7 * DAY_MS, now + 1) }
    }

    private val br = Locale("pt", "BR")

    /** "3 h", "3 h 12 min", "47 min". */
    internal fun hours(ms: Long): String {
        val min = (ms / 60_000L).toInt()
        return when {
            min < 60 -> "$min min"
            min % 60 == 0 -> "${min / 60} h"
            else -> "${min / 60} h ${min % 60} min"
        }
    }

    /** O texto do resumo (para o WhatsApp e para a voz). [price] = preço do litro; [extra] = linhas a mais (pneus, revisão). */
    internal fun text(w: Week, price: Double?, real: Consumo.Real?, extra: List<String>): String {
        val day = SimpleDateFormat("dd/MM", br)
        val sb = StringBuilder()
        sb.append("Resumo da semana do King (").append(day.format(Date(w.from))).append(" a ").append(day.format(Date(w.to - 1))).append(")\n")
        if (w.trips == 0 || w.km < 1.0) {
            sb.append("• O carro não rodou nesta semana.\n")
        } else {
            sb.append("• ").append(CarState.num(w.km.roundToInt())).append(" km em ").append(w.trips)
                .append(if (w.trips == 1) " viagem" else " viagens").append(", ").append(hours(w.onMs)).append(" com o carro ligado\n")
            if (w.km >= 1.0) {
                val pct = (w.evKm / w.km * 100).roundToInt().coerceIn(0, 100)
                sb.append("• ").append(pct).append("% no elétrico (").append(CarState.num(w.evKm.roundToInt())).append(" km)\n")
            }
            sb.append("• ").append(CarState.dec(w.liters)).append(" L de gasolina")
            price?.let { p -> if (w.liters > 0.05) sb.append(" (").append(Viagem.money(w.liters * p)).append(")") }
            if (w.refuels > 0) sb.append(", ").append(w.refuels).append(if (w.refuels == 1) " abastecimento" else " abastecimentos")
            sb.append('\n')
            // o consumo da semana, quando ela gastou o bastante para a conta não oscilar
            if (w.liters >= Consumo.MIN_LITERS) {
                val hev = if (w.hevKm >= 30.0) w.hevKm / w.liters else null
                sb.append("• Consumo da semana: ")
                    .append(listOfNotNull(hev?.let { "${CarState.dec(it)} km/l no HEV" }, "${CarState.dec(w.km / w.liters)} km/l no geral").joinToString(" e "))
                    .append('\n')
            }
            if (w.engineMs >= 60_000L) sb.append("• Motor a combustão ligado por ").append(hours(w.engineMs)).append('\n')
        }
        real?.let { r ->
            if (r.hevKmL != null || r.overallKmL != null) sb.append("• ").append(Consumo.describe(r).replaceFirstChar { it.uppercase() }).append(" (as últimas viagens)\n")
        }
        extra.forEach { sb.append("• ").append(it).append('\n') }
        return sb.toString().trim()
    }

    /** O resumo de agora, com o consumo real, os pneus e a próxima revisão. */
    fun summaryText(ctx: Context, now: Long = System.currentTimeMillis()): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val w = lastWeek(app, now)
        val real = try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        val extra = mutableListOf<String>()
        try { PneusLog.weekLine(app)?.let { extra += it } } catch (e: Exception) { }
        try { Manutencao.nextLine(app)?.let { extra += it } } catch (e: Exception) { }
        return text(w, Viagem.price(cfg.fuelPrice), real, extra)
    }

    // ---------- quando mandar ----------

    /** O domingo às 18h desta semana (ou da passada, se ainda não chegou) em que o resumo vale. */
    internal fun dueSince(now: Long): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 18); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        // volta até o domingo (Calendar.SUNDAY = 1)
        while (c.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) c.add(Calendar.DAY_OF_MONTH, -1)
        if (c.timeInMillis > now) c.add(Calendar.DAY_OF_MONTH, -7)
        return c.timeInMillis
    }

    /** Falta mandar o desta semana? ([sentFor] = o domingo do último mandado). */
    internal fun due(now: Long, sentFor: Long): Boolean = sentFor < dueSince(now)

    @Volatile private var sending = false

    /**
     * Manda o resumo, se for a hora: depois do domingo 18h e ainda não mandado; com o carro ligado e parado em P, sem
     * conversa aberta e sem a saída de casa falando. Chamado pela conferência de cada minuto.
     */
    fun maybeSend(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val now = System.currentTimeMillis()
        if (!cfg.weeklyOn || sending || !LogShare.configured(app) || LogShare.busy() || !due(now, cfg.weeklySentFor)) return
        // ligado há 2 minutos (não na partida, quando a saída de casa e o volante estão acontecendo)
        if (!CarBubble.carIsOn || SaidaDeCasa.onForMs() < 2 * 60_000L) return
        if (SaidaDeCasa.busy() || OverlayService.running || Brain.hasQuestion()) return
        val s = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt } ?: return
        if (SystemClock.elapsedRealtime() - s.gotAt > 60_000L || s.gear != "P" || (s.speed ?: 0.0) >= 1.0) return
        if (!WhatsAppSender.isRunning()) return
        sending = true
        cfg.weeklySentFor = dueSince(now)
        Thread({
            try {
                val text = summaryText(app, now)
                val r = LogShare.sendText(app, text, WHAT)
                Registro.i("resumo da semana", "mandado ao WhatsApp: $r")
            } catch (e: Exception) {
                Registro.w("resumo da semana", "não consegui mandar: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                sending = false
            }
        }, "resumo-semana").start()
    }

    /** Pela voz: o texto para ler e, com [send], manda no WhatsApp. */
    fun byVoice(ctx: Context, send: Boolean): String {
        val app = ctx.applicationContext
        val text = summaryText(app)
        if (!send) return text
        if (!LogShare.configured(app)) return "$text\n(Para mandar no WhatsApp, coloque o seu número em Configurações > Acessos e registro.)"
        if (LogShare.busy()) return "$text\n(${LogShare.BUSY_TEXT})"
        val r = LogShare.sendText(app, text, WHAT)
        return "$text\n($r)"
    }

    private fun load(): MutableList<Rec> {
        recs?.let { return it }
        val out = mutableListOf<Rec>()
        try {
            val f = dir?.let { File(it, FILE) }
            if (f != null && f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { out += Rec.fromJson(it) }
            }
        } catch (e: Exception) { }
        recs = out
        return out
    }

    private fun save(list: List<Rec>) {
        val d = dir ?: return
        try {
            val a = JSONArray()
            list.forEach { a.put(it.toJson()) }
            val tmp = File(d, "$FILE.tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(File(d, FILE))
        } catch (e: Exception) { }
    }

    /** Para os testes: as viagens guardadas. */
    internal fun saved(): List<Rec> = synchronized(lock) { ArrayList(load()) }

    /** Para os testes: esquece a memória (como o app reaberto). */
    internal fun forgetMemory() = synchronized(lock) { recs = null }
}
