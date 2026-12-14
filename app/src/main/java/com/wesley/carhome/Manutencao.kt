package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * A manutenção (v78, pedido do Wesley em 13/12): revisão, troca de óleo e rodízio dos pneus pela quilometragem (e pelo
 * tempo). O plano da BYD para o King DM-i: revisão a cada 12.000 km ou 12 meses, o que vier primeiro, em 10 revisões
 * até 120.000 km (tabela de preços sugeridos da BYD, a partir de 1º/09/2026). A troca de óleo começa no mesmo ritmo e
 * o rodízio dos pneus a cada 10.000 km; os dois dá para mudar em Configurações.
 *
 * Sem a última feita, conta pelos marcos (12.000, 24.000... para a revisão; 10.000, 20.000... para o rodízio). Pela
 * voz: "a última revisão foi com 24 mil", "troquei o óleo hoje", "quando é a próxima revisão?". Avisa por voz uma vez
 * por dia, com o carro ligado, quando faltar [WARN_KM] km ou [WARN_DAYS] dias.
 */
object Manutencao {
    const val REVISAO = "revisao"
    const val OLEO = "oleo"
    const val RODIZIO = "rodizio"
    val ITEMS = listOf(REVISAO, OLEO, RODIZIO)

    const val WARN_KM = 500
    const val WARN_DAYS = 15

    /** O plano da BYD para o King DM-i: a cada 12.000 km ou 12 meses; os preços sugeridos de cada revisão (set/2026). */
    const val REVIEW_KM = 12_000
    const val REVIEW_MONTHS = 12
    val REVIEW_PRICES = listOf(926, 1290, 926, 2472, 926, 2375, 926, 2472, 926, 2496)

    fun name(item: String): String = when (item) {
        REVISAO -> "revisão"
        OLEO -> "troca de óleo"
        else -> "rodízio dos pneus"
    }

    /** O que vale para um item: a última feita (km e data; null = não sei) e o intervalo. */
    class Plan(val item: String, val lastKm: Int?, val lastAt: Long?, val everyKm: Int, val everyMonths: Int)

    /** Quando é a próxima: em km (sempre) e em data (só com a data da última e um intervalo em meses). */
    class Due(val item: String, val km: Int, val at: Long?, val leftKm: Int, val leftDays: Int?) {
        /** Já passou ou está chegando. */
        val soon: Boolean get() = leftKm <= WARN_KM || (leftDays != null && leftDays <= WARN_DAYS)
        val late: Boolean get() = leftKm < 0 || (leftDays != null && leftDays < 0)
    }

    internal fun plans(cfg: Config): List<Plan> = listOf(
        Plan(REVISAO, cfg.maintKm(REVISAO), cfg.maintAt(REVISAO), REVIEW_KM, REVIEW_MONTHS),
        Plan(OLEO, cfg.maintKm(OLEO), cfg.maintAt(OLEO), cfg.oilEveryKm, 12),
        Plan(RODIZIO, cfg.maintKm(RODIZIO), cfg.maintAt(RODIZIO), cfg.rotationEveryKm, 0),
    )

    /** A próxima de [p] com o hodômetro [odo]. Sem a última, o próximo marco (múltiplo do intervalo) acima do hodômetro. */
    internal fun due(p: Plan, odo: Int, now: Long = System.currentTimeMillis()): Due {
        val km = p.lastKm?.let { it + p.everyKm } ?: ((odo / p.everyKm) + 1) * p.everyKm
        val at = if (p.lastAt != null && p.lastAt > 0 && p.everyMonths > 0) {
            Calendar.getInstance().apply { timeInMillis = p.lastAt; add(Calendar.MONTH, p.everyMonths) }.timeInMillis
        } else null
        val days = at?.let { Math.floorDiv(it - now, 24 * 60 * 60_000L).toInt() }
        return Due(p.item, km, at, km - odo, days)
    }

    /** Qual revisão da BYD é a de [km] (1ª a 10ª) e o preço sugerido; null = fora do plano. */
    internal fun reviewNumber(km: Int): Pair<Int, Int>? {
        if (km % REVIEW_KM != 0) return null
        val n = km / REVIEW_KM
        return REVIEW_PRICES.getOrNull(n - 1)?.let { n to it }
    }

    private val br = Locale("pt", "BR")

    /** "Próxima revisão", "Próximo rodízio dos pneus". */
    fun nextName(item: String): String = when (item) {
        RODIZIO -> "Próximo rodízio dos pneus"
        REVISAO -> "Próxima revisão"
        else -> "Próxima troca de óleo"
    }

    /** "revisão com 48.000 km (4ª da BYD, R$ 2.472 sugeridos), faltam 6.044 km ou até 10/12/2027"; [lead] troca o nome. */
    internal fun phrase(d: Due, lead: String = name(d.item)): String {
        val sb = StringBuilder(lead).append(" com ").append(CarState.num(d.km)).append(" km")
        if (d.item == REVISAO) reviewNumber(d.km)?.let { (n, price) -> sb.append(" (").append(n).append("ª da BYD, R$ ").append(CarState.num(price)).append(" sugeridos)") }
        sb.append(
            when {
                d.leftKm < 0 -> ", passou ${CarState.num(-d.leftKm)} km"
                else -> ", faltam ${CarState.num(d.leftKm)} km"
            },
        )
        d.at?.let { at ->
            val date = SimpleDateFormat("dd/MM/yyyy", br).format(Date(at))
            sb.append(if ((d.leftDays ?: 0) < 0) " (venceu em $date)" else " ou até $date")
        }
        return sb.toString()
    }

    /** O hodômetro de agora (o último lido). */
    private fun odo(ctx: Context): Int? = CarLink.full?.odometer ?: Config(ctx).lastOdo.takeIf { it >= 0 }

    /** Para a voz e para Configurações: as três, uma por linha. */
    fun status(ctx: Context): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val o = odo(app) ?: return "Ainda não li o hodômetro do carro: com o carro ligado, em um minuto eu leio."
        val lines = plans(cfg).map { p ->
            phrase(due(p, o), nextName(p.item)) + if (p.lastKm == null) " (pelo marco; diga a última para eu acertar)" else ""
        }
        return "Hodômetro: ${CarState.num(o)} km.\n" + lines.joinToString("\n")
    }

    /** Uma linha para o resumo da semana: a próxima revisão. */
    fun nextLine(ctx: Context): String? {
        val app = ctx.applicationContext
        val o = odo(app) ?: return null
        val d = due(plans(Config(app)).first { it.item == REVISAO }, o)
        return phrase(d, nextName(REVISAO))
    }

    /**
     * Pela voz: [action] "consultar" ou "feita" (a última foi feita com [km] km em [date], "dd/mm/aaaa"; sem km, o
     * hodômetro de agora; sem data e sem km, hoje). [item] = revisao, oleo, rodizio ou todas.
     */
    fun byVoice(ctx: Context, action: String, item: String?, km: Int?, date: String?): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (action.lowercase().startsWith("consult")) return status(app)
        val which = when (item?.lowercase()?.let { AbrirApp.norm(it) }) {
            null, "", "todas", "tudo" -> listOf(REVISAO, OLEO)
            "revisao" -> listOf(REVISAO)
            "oleo", "troca de oleo" -> listOf(OLEO)
            "rodizio", "rodizio dos pneus", "pneus" -> listOf(RODIZIO)
            else -> return "Não entendi qual: diga revisão, troca de óleo ou rodízio."
        }
        val o = odo(app)
        val k = km ?: o ?: return "Ainda não li o hodômetro: diga com quantos km foi."
        if (o != null && k > o + 100) return "Com ${CarState.num(k)} km não pode ser: o carro está com ${CarState.num(o)} km."
        // v85: uma data que não deu para entender não vira "hoje" sem ninguém saber: pergunta de novo
        val said = date?.trim()?.takeIf { it.isNotEmpty() }
        val parsed = said?.let { spokenDate(it, System.currentTimeMillis()) ?: parseDate(it) }
        if (said != null && parsed == null) return "Não entendi a data \"$said\". Diga a data assim: dia, mês e ano, por exemplo 10/06/2026."
        for (i in which) cfg.setMaint(i, k, parsed ?: dateFor(i, cfg, k, km, o, System.currentTimeMillis()))
        val at = cfg.maintAt(which.first())
        Registro.i("manutenção", "${which.joinToString { name(it) }} feita com $k km" + (at?.let { " em ${SimpleDateFormat("dd/MM/yyyy", br).format(Date(it))}" } ?: ""))
        val next = which.joinToString("; ") { phrase(due(plans(cfg).first { p -> p.item == it }, o ?: k), nextName(it)) }
        return "Anotado. $next."
    }

    /**
     * v85: a data a guardar quando ele não disse a data. Sem os km ("troquei o óleo hoje"): hoje. Com os km iguais aos
     * da última anotada (até 100 km de diferença): é a mesma, e a data dela fica (antes ela era apagada). Com os km
     * perto do hodômetro de agora (até 300 km): foi agora há pouco, hoje. Fora isso: não sei (null), e a próxima conta
     * só pelos km.
     */
    internal fun dateFor(item: String, cfg: Config, k: Int, kmSaid: Int?, odoNow: Int?, now: Long): Long? {
        if (kmSaid == null) return now
        val savedKm = cfg.maintKm(item)
        val savedAt = cfg.maintAt(item)
        if (savedKm != null && savedAt != null && kotlin.math.abs(savedKm - k) <= 100) return savedAt
        if (odoNow != null && kotlin.math.abs(odoNow - k) <= 300) return now
        return null
    }

    /** v85: "hoje", "ontem" e "anteontem" (o modelo às vezes manda a palavra em vez da data). */
    internal fun spokenDate(s: String, now: Long): Long? = when (AbrirApp.norm(s.trim().lowercase(br))) {
        "hoje" -> now
        "ontem" -> now - 24 * 60 * 60_000L
        "anteontem" -> now - 2 * 24 * 60 * 60_000L
        else -> null
    }

    /** "10/12/2026" ou "10/12" (deste ano). */
    internal fun parseDate(s: String): Long? {
        val t = s.trim()
        // "10/06/26": com "yyyy" seria o ano 26; só vale o ano com 4 algarismos (o "yy" vira 2026)
        val full = Regex("^\\d{1,2}/\\d{1,2}/\\d{4}$").matches(t)
        for (f in if (full) listOf("dd/MM/yyyy", "d/M/yyyy") else listOf("dd/MM/yy")) {
            try {
                val df = SimpleDateFormat(f, br).apply { isLenient = false }
                return df.parse(t)?.time ?: continue
            } catch (e: Exception) { }
        }
        if (Regex("^\\d{1,2}/\\d{1,2}/\\d{2}$").matches(t)) return null
        return try {
            val df = SimpleDateFormat("dd/MM", br).apply { isLenient = false }
            val d = df.parse(t) ?: return null
            Calendar.getInstance().apply {
                val y = get(Calendar.YEAR)
                time = d
                set(Calendar.YEAR, y)
            }.timeInMillis
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Com o carro ligado, uma vez por dia: se alguma está chegando (ou passou), avisa por voz. Chamado pela conferência de
     * cada minuto; espera o carro estar ligado há 2 minutos e nenhuma conversa ou saída de casa no meio.
     */
    fun maybeWarn(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!cfg.maintWarn || !CarBubble.carIsOn) return
        val today = SimpleDateFormat("yyyyMMdd", br).format(Date())
        if (cfg.maintWarnedDay == today) return
        if (SaidaDeCasa.onForMs() < 2 * 60_000L) return
        if (OverlayService.running || Brain.hasQuestion() || SaidaDeCasa.busy()) return
        val o = odo(app) ?: return
        val soon = plans(cfg).map { due(it, o) }.filter { it.soon }
        cfg.maintWarnedDay = today
        if (soon.isEmpty()) return
        val text = "Manutenção chegando: " + soon.joinToString("; ") { phrase(it) } + "."
        Registro.i("manutenção", "aviso: $text")
        Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
    }
}
