package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/*
 * As abas desenhadas não repetem o título (a barra das abas já diz o nome): na central, com as barras da BYD em cima
 * e embaixo, sobram uns 490 dp de altura para elas (registro de 13/12: janela de 1280 x 604 dp, menos o topo do app e
 * as abas), e cada linha a mais deixava os números menores.
 */

/** Um cartão com um aviso de "ainda vazio": o título e as linhas da explicação. */
private fun TelaArt.emptyCard(c: Canvas, r: RectF, title: String, lines: List<String>) {
    card(c, r)
    text(c, title, r.left + dp(28f), r.top + dp(52f), dp(30f), text, medium, maxW = r.width() - dp(56f))
    for ((i, l) in lines.withIndex()) {
        text(c, l, r.left + dp(28f), r.top + dp(98f) + i * dp(34f), dp(21f), muted, regular, maxW = r.width() - dp(56f))
    }
}

/**
 * v85: onde começa um texto de largura [tw] centrado em [cx], sem sair de [lo]..[hi]. Mais largo que o espaço, começa
 * em [lo] (antes, o coerceIn com o fim antes do começo derrubava o desenho).
 */
internal fun labelLeft(cx: Float, tw: Float, lo: Float, hi: Float): Float =
    (cx - tw / 2).coerceIn(lo, maxOf(lo, hi - tw))

/** O que a aba Última hora mostra. */
class UltimaHoraData(val samples: List<UltimaHora.Sample>, val now: Long)

/**
 * A aba Última hora (v72): a velocidade da última hora, com as faixas do motor a combustão ligado, a faixa do modo (EV
 * ou HEV), a bateria e onde a leitura parou. Do lado, o resumo: minutos com o motor ligado, quilômetros no EV e no
 * total e as paradas. Os textos ("leitura parada", "motor ligado") ficam numa faixa acima do gráfico, fora das linhas
 * (v73). O app fechado e reaberto não conta como leitura parada.
 */
class UltimaHoraView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private var data: UltimaHoraData? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val path = Path()

    fun show(d: UltimaHoraData) {
        data = d
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val wide = w >= h
        val pad = art.dp(if (wide) 24f else 20f)
        val d = data
        val list = d?.samples.orEmpty()
        if (d == null || list.count { !it.off } < 2) {
            art.emptyCard(
                c, RectF(pad, pad, w - pad, min(h - pad, pad + art.dp(200f))), "Ainda sem leituras na última hora",
                listOf("O gráfico enche com o carro ligado: uma leitura a cada 10 segundos.", "Ele mostra a última hora, mesmo depois de o app ser reaberto."),
            )
            return
        }
        val card = RectF(pad, pad, w - pad, h - pad)
        art.card(c, card)
        val sum = UltimaHora.summary(list)
        if (wide) {
            val statsW = min(art.dp(300f), card.width() * 0.25f)
            chart(c, d, RectF(card.left + art.dp(18f), card.top + art.dp(12f), card.right - statsW - art.dp(20f), card.bottom - art.dp(12f)), sum)
            art.fill.color = art.line
            c.drawRect(card.right - statsW - art.dp(4f), card.top + art.dp(30f), card.right - statsW - art.dp(3f), card.bottom - art.dp(30f), art.fill)
            stats(c, sum, RectF(card.right - statsW + art.dp(18f), card.top + art.dp(18f), card.right - art.dp(16f), card.bottom - art.dp(18f)), cols = 1)
        } else {
            val statsH = min(art.dp(260f), card.height() * 0.32f)
            chart(c, d, RectF(card.left + art.dp(14f), card.top + art.dp(14f), card.right - art.dp(14f), card.bottom - statsH), sum)
            stats(c, sum, RectF(card.left + art.dp(26f), card.bottom - statsH + art.dp(8f), card.right - art.dp(18f), card.bottom - art.dp(14f)), cols = 2)
        }
    }

    private fun chart(c: Canvas, d: UltimaHoraData, a: RectF, sum: UltimaHora.Summary) {
        val list = d.samples
        val labelW = art.dp(64f)
        val stripH = art.dp(34f)
        val axisH = art.dp(28f)
        val batteryH = min(art.dp(64f), a.height() * 0.15f)
        val modeH = art.dp(28f)
        val plot = RectF(a.left + labelW, a.top + stripH + art.dp(6f), a.right, a.bottom - axisH - batteryH - modeH - art.dp(30f))
        val start = d.now - UltimaHora.SPAN_MS
        fun x(t: Long) = plot.left + ((t - start).toFloat() / UltimaHora.SPAN_MS).coerceIn(0f, 1f) * plot.width()
        val maxSpeed = list.mapNotNull { it.speed }.maxOrNull() ?: 0.0
        val top = max(120.0, ceil(maxSpeed / 40.0) * 40.0)
        fun y(v: Double) = plot.bottom - (v / top).toFloat().coerceIn(0f, 1f) * plot.height()

        art.text(c, "km/h", plot.left - art.dp(14f), plot.top - art.dp(10f), art.dp(17f), art.muted, art.regular, Paint.Align.RIGHT)
        // grade
        var g = 0.0
        while (g <= top) {
            val yy = y(g)
            art.fill.color = art.line
            c.drawRect(plot.left, yy - art.dp(0.5f), plot.right, yy + art.dp(0.5f), art.fill)
            art.text(c, g.roundToInt().toString(), plot.left - art.dp(14f), yy + art.dp(6f), art.dp(18f), art.muted, art.regular, Paint.Align.RIGHT)
            g += 40.0
        }
        // os textos da faixa de cima: cada um no x do que ele explica, sem um encostar no outro
        val taken = ArrayList<Pair<Float, Float>>()
        fun label(text: String, cx: Float, color: Int, face: android.graphics.Typeface?) {
            val size = art.dp(18f)
            art.fit(text, size, face, 0f)
            val tw = art.paint.measureText(text)
            val left = labelLeft(cx, tw, plot.left, plot.right)
            val right = left + tw
            if (taken.any { left < it.second + art.dp(12f) && right > it.first - art.dp(12f) }) return
            taken += left to right
            art.text(c, text, left, a.top + art.dp(22f), size, color, face)
        }
        // leitura parada (com o app aberto): faixa âmbar no gráfico e o texto em cima
        for ((g0, g1) in sum.gaps) {
            val x0 = x(g0)
            val x1 = max(x(g1), x0 + art.dp(6f))
            art.fill.color = GAP_BAND
            c.drawRect(x0, plot.top, x1, plot.bottom, art.fill)
            art.fill.color = art.ambar
            c.drawRect((x0 + x1) / 2 - art.dp(1f), a.top + art.dp(28f), (x0 + x1) / 2 + art.dp(1f), plot.top, art.fill)
        }
        for ((g0, g1) in sum.gaps.sortedByDescending { it.second - it.first }) {
            val secs = ((g1 - g0) / 1000).toInt()
            label("leitura parada " + if (secs >= 120) "${secs / 60} min" else "$secs s", (x(g0) + x(g1)) / 2, art.ambar, art.medium)
        }
        // faixas do motor ligado
        var bandStart: Long? = null
        val bands = ArrayList<Pair<Long, Long>>()
        for (i in 1 until list.size) {
            val p = list[i - 1]
            val s = list[i]
            val on = !p.off && p.engine == true && s.at - p.at <= UltimaHora.GAP_MS
            if (on && bandStart == null) bandStart = p.at
            if (!on && bandStart != null) { bands += bandStart!! to p.at; bandStart = null }
        }
        bandStart?.let { bands += it to list.last().at }
        for ((b0, b1) in bands) {
            art.fill.color = ENGINE_BAND
            c.drawRect(x(b0), plot.top, x(b1), plot.bottom, art.fill)
        }
        for ((b0, b1) in bands.sortedByDescending { it.second - it.first }) {
            if (x(b1) - x(b0) > art.dp(60f)) label("motor ligado", (x(b0) + x(b1)) / 2, art.orange, art.medium)
        }
        // a velocidade, com falhas onde não houve leitura
        line.color = art.text
        line.strokeWidth = art.dp(2.5f)
        path.reset()
        var open = false
        for ((i, s) in list.withIndex()) {
            val v = s.speed
            val p = list.getOrNull(i - 1)
            val broken = p == null || p.off || s.at - p.at > UltimaHora.GAP_MS
            if (s.off || v == null) { open = false; continue }
            if (!open || broken) path.moveTo(x(s.at), y(v)) else path.lineTo(x(s.at), y(v))
            open = true
        }
        c.drawPath(path, line)
        // faixa do modo
        val modeTop = plot.bottom + art.dp(16f)
        art.text(c, "modo", plot.left - art.dp(14f), modeTop + modeH * 0.7f, art.dp(17f), art.muted, art.regular, Paint.Align.RIGHT)
        var segStart: Long? = null
        var segEv: Boolean? = null
        fun flush(end: Long) {
            val s0 = segStart ?: return
            val color = when (segEv) { true -> art.ciano; false -> HEV; null -> art.line }
            art.fill.color = color
            c.drawRect(x(s0), modeTop, x(end), modeTop + modeH, art.fill)
            if (x(end) - x(s0) > art.dp(56f) && segEv != null) {
                art.text(c, if (segEv == true) "EV" else "HEV", (x(s0) + x(end)) / 2, modeTop + modeH * 0.7f, art.dp(17f), DARK, art.semibold, Paint.Align.CENTER)
            }
            segStart = null
        }
        for (i in 1 until list.size) {
            val p = list[i - 1]
            val s = list[i]
            val valid = !p.off && s.at - p.at <= UltimaHora.GAP_MS
            if (!valid) { flush(p.at); continue }
            if (segStart == null) { segStart = p.at; segEv = p.ev } else if (p.ev != segEv) { flush(p.at); segStart = p.at; segEv = p.ev }
        }
        flush(list.last().at)
        // bateria
        val bTop = modeTop + modeH + art.dp(16f)
        val bBottom = bTop + batteryH
        art.text(c, "bateria", plot.left - art.dp(14f), bTop + art.dp(18f), art.dp(17f), art.muted, art.regular, Paint.Align.RIGHT)
        val bats = list.filter { !it.off && it.battery != null }
        if (bats.size >= 2) {
            val lo = (bats.minOf { it.battery!! } - 2).coerceAtLeast(0.0)
            val hi = (bats.maxOf { it.battery!! } + 2).coerceAtMost(100.0)
            fun by(v: Double) = bBottom - ((v - lo) / max(1.0, hi - lo)).toFloat() * (bBottom - bTop - art.dp(18f))
            line.color = art.ciano
            line.strokeWidth = art.dp(2.5f)
            path.reset()
            bats.forEachIndexed { i, s -> if (i == 0) path.moveTo(x(s.at), by(s.battery!!)) else path.lineTo(x(s.at), by(s.battery!!)) }
            c.drawPath(path, line)
            val first = bats.first()
            val last = bats.last()
            art.text(c, "${first.battery!!.roundToInt()}%", x(first.at) + art.dp(4f), by(first.battery!!) - art.dp(8f), art.dp(17f), art.ciano, art.medium)
            art.text(c, "${last.battery!!.roundToInt()}%", x(last.at) - art.dp(4f), by(last.battery!!) - art.dp(8f), art.dp(17f), art.ciano, art.medium, Paint.Align.RIGHT)
        }
        // eixo do tempo
        val axisY = a.bottom - art.dp(4f)
        art.text(c, "há 60 min", plot.left, axisY, art.dp(17f), art.muted, art.regular)
        for (m in listOf(45, 30, 15)) art.text(c, "$m", x(d.now - m * 60_000L), axisY, art.dp(17f), art.muted, art.regular, Paint.Align.CENTER)
        art.text(c, "agora", plot.right, axisY, art.dp(17f), art.muted, art.regular, Paint.Align.RIGHT)
    }

    private fun stats(c: Canvas, sum: UltimaHora.Summary, a: RectF, cols: Int) {
        val items = listOf(
            Triple(if (sum.engineKnown) "${(sum.engineMs / 60_000L)} min" else "--", art.orange, if (sum.engineKnown) "com o motor ligado" else "motor sem leitura"),
            Triple("${sum.evKm.roundToInt()} km", art.ciano, "rodados no EV"),
            Triple("${sum.totalKm.roundToInt()} km", art.text, "rodados ao todo"),
            when (sum.stops) {
                0 -> Triple("nenhuma", art.text, "parada de 1 minuto ou mais")
                1 -> Triple("1 parada", art.text, "de ${max(1, (sum.stopMs / 60_000L).toInt())} minuto" + if (sum.stopMs >= 120_000L) "s" else "")
                else -> Triple("${sum.stops} paradas", art.text, "somando ${max(1, (sum.stopMs / 60_000L).toInt())} minutos")
            },
        )
        val rows = (items.size + cols - 1) / cols
        val cw = a.width() / cols
        val ch = a.height() / rows
        for ((i, it) in items.withIndex()) {
            val x0 = a.left + (i % cols) * cw
            val y0 = a.top + (i / cols) * ch
            val big = min(art.dp(46f), ch * 0.46f)
            art.text(c, it.first, x0, y0 + ch * 0.5f, big, it.second, art.medium, maxW = cw - art.dp(16f))
            art.text(c, it.third, x0, y0 + ch * 0.82f, min(art.dp(20f), ch * 0.22f), art.muted, art.regular, maxW = cw - art.dp(16f))
        }
    }

    companion object {
        private const val ENGINE_BAND = 0x33FF8A3D
        private const val GAP_BAND = 0x88F3B545.toInt()
        private const val HEV = 0xFFE8813D.toInt()
        private const val DARK = 0xFF0B1422.toInt()
    }
}

/** O que a aba Pneus mostra: as pressões de agora (kPa), os alertas do carro, o histórico e o mínimo dos ajustes. */
class PneusData(val kpa: List<Int?>, val alerts: List<Boolean>, val history: List<PneusLog.Sample>, val minPsi: Int?, val now: Long)

/**
 * A aba Pneus (v72): o carro com as quatro pressões e, para cada pneu, a pressão de agora, a tendência dos últimos 7
 * dias e o gráfico pequeno, com a linha tracejada do mínimo dos ajustes. Um pneu perdendo pressão devagar (pela
 * tendência) aparece em âmbar, com o aviso embaixo.
 */
class PneusView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private val car = CarArt(ctx)
    private var data: PneusData? = null
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    /** v85: o tracejado do mínimo, criado uma vez (antes, um novo a cada desenho). */
    private val dashEffect by lazy { DashPathEffect(floatArrayOf(art.dp(6f), art.dp(5f)), 0f) }

    fun show(d: PneusData) {
        data = d
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val wide = w >= h
        val pad = art.dp(if (wide) 24f else 20f)
        val d = data ?: PneusData(List(4) { null }, List(4) { false }, emptyList(), null, System.currentTimeMillis())
        val trends = (0..3).map { PneusLog.trend(d.history, it, d.now) }
        val leak = trends.withIndex().firstOrNull { it.value?.leaking == true }
        val gap = art.dp(12f)
        val alertH = art.dp(62f)
        val area = RectF(pad, pad, w - pad, h - pad)
        if (wide) {
            val carW = area.width() * 0.30f
            carCard(c, d, RectF(area.left, area.top, area.left + carW, area.bottom), trends)
            val right = RectF(area.left + carW + gap, area.top, area.right, area.bottom - alertH - gap)
            rows(c, d, trends, right, gap)
            alert(c, leak, trends, RectF(right.left, area.bottom - alertH, area.right, area.bottom))
        } else {
            val carH = min(art.dp(330f), area.height() * 0.32f)
            carCard(c, d, RectF(area.left, area.top, area.right, area.top + carH), trends)
            val rowsR = RectF(area.left, area.top + carH + gap, area.right, area.bottom - alertH - gap)
            rows(c, d, trends, rowsR, gap)
            alert(c, leak, trends, RectF(area.left, area.bottom - alertH, area.right, area.bottom))
        }
    }

    private fun psiNow(d: PneusData, i: Int): Int? =
        (d.kpa.getOrNull(i) ?: d.history.lastOrNull { it.kpa.getOrNull(i) != null }?.kpa?.getOrNull(i))?.let { CarState.psi(it) }

    private fun carCard(c: Canvas, d: PneusData, r: RectF, trends: List<PneusLog.Trend?>) {
        art.card(c, r)
        art.text(c, "frente", r.centerX(), r.top + art.dp(30f), art.dp(18f), art.muted, art.regular, Paint.Align.CENTER)
        val capH = art.dp(40f)
        val box = RectF(r.left + art.dp(12f), r.top + art.dp(42f), r.right - art.dp(12f), r.bottom - capH)
        val alerts = (0..3).map { d.alerts.getOrElse(it) { false } || trends[it]?.leaking == true }
        val kpaNow = (0..3).map { i -> d.kpa.getOrNull(i) ?: d.history.lastOrNull { it.kpa.getOrNull(i) != null }?.kpa?.getOrNull(i) }
        // o carrinho do tamanho que couber (ele é estreito: a altura manda)
        val bodyH = min(box.height(), box.width() / 1.1f)
        val inner = RectF(box.centerX() - bodyH * 0.55f, box.centerY() - bodyH / 2, box.centerX() + bodyH * 0.55f, box.centerY() + bodyH / 2)
        car.drawTyres(c, inner, kpaNow, alerts, numberSp = min(52f, bodyH / art.density * 0.17f))
        val cap = d.minPsi?.let { "Tracejado: o mínimo dos ajustes ($it psi)" } ?: "Ponha a pressão mínima em Configurações"
        art.text(c, cap, r.centerX(), r.bottom - art.dp(16f), art.dp(17f), art.muted, art.regular, Paint.Align.CENTER, r.width() - art.dp(20f))
    }

    private fun rows(c: Canvas, d: PneusData, trends: List<PneusLog.Trend?>, a: RectF, gap: Float) {
        val rh = (a.height() - 3 * gap) / 4
        for (i in 0..3) {
            val r = RectF(a.left, a.top + i * (rh + gap), a.right, a.top + i * (rh + gap) + rh)
            val tr = trends[i]
            val warn = d.alerts.getOrElse(i) { false } || tr?.leaking == true
            art.card(c, r, edge = if (warn) art.ambar else art.line)
            val padX = art.dp(22f)
            // à esquerda: o nome em cima, a pressão grande e o estado ao lado dela
            val nameSize = min(art.dp(19f), rh * 0.24f)
            val name = CarState.TYRE[i].replaceFirstChar { it.uppercase() }
            art.text(c, name, r.left + padX, r.top + rh * 0.36f, nameSize, art.muted, art.medium, maxW = r.width() * 0.4f)
            val psi = psiNow(d, i)
            val big = min(art.dp(36f), rh * 0.44f)
            val numW = art.text(c, psi?.let { "$it psi" } ?: "-- psi", r.left + padX, r.top + rh * 0.82f, big, if (warn) art.ambar else art.text, art.medium, maxW = r.width() * 0.25f)
            val status = when {
                d.alerts.getOrElse(i) { false } -> "alerta do carro" to art.ambar
                tr == null -> "poucos dados ainda" to art.muted
                tr.leaking -> "perdeu ${CarState.dec(-tr.change)} psi em ${tr.days.roundToInt()} dias" to art.ambar
                tr.stable -> "estável" to art.muted
                tr.perDay < 0 -> "caindo devagar" to art.muted
                else -> "subiu ${CarState.dec(tr.change)} psi em ${tr.days.roundToInt()} dias" to art.muted
            }
            val sparkL = r.left + r.width() * 0.56f
            art.text(c, status.first, r.left + padX + numW + art.dp(20f), r.top + rh * 0.8f, min(art.dp(20f), rh * 0.26f), status.second, art.regular, maxW = sparkL - (r.left + padX + numW + art.dp(36f)))
            spark(c, d, i, RectF(sparkL, r.top + rh * 0.2f, r.right - padX, r.bottom - rh * (if (i == 3) 0.34f else 0.2f)), warn)
            if (i == 3) {
                // o tempo do gráfico, uma vez só, no último
                art.text(c, "há 7 dias", sparkL, r.bottom - art.dp(6f), art.dp(15f), art.muted, art.regular)
                art.text(c, "hoje", r.right - padX, r.bottom - art.dp(6f), art.dp(15f), art.muted, art.regular, Paint.Align.RIGHT)
            }
        }
    }

    private fun spark(c: Canvas, d: PneusData, i: Int, r: RectF, warn: Boolean) {
        val pts = d.history.filter { it.at >= d.now - PneusLog.TREND_MS }.mapNotNull { s -> s.kpa.getOrNull(i)?.let { s.at to it * 0.145038 } }.toMutableList()
        d.kpa.getOrNull(i)?.let { pts += d.now to it * 0.145038 }
        val values = pts.map { it.second } + listOfNotNull(d.minPsi?.toDouble())
        if (values.isEmpty()) return
        val lo = values.minOrNull()!! - 1.0
        val hi = values.maxOrNull()!! + 1.0
        val start = d.now - PneusLog.TREND_MS
        fun x(t: Long) = r.left + ((t - start).toFloat() / PneusLog.TREND_MS).coerceIn(0f, 1f) * r.width()
        fun y(v: Double) = r.bottom - ((v - lo) / max(0.5, hi - lo)).toFloat() * r.height()
        d.minPsi?.let { m ->
            dash.color = art.ambar
            dash.strokeWidth = art.dp(1.2f)
            dash.pathEffect = dashEffect
            c.drawLine(r.left, y(m.toDouble()), r.right, y(m.toDouble()), dash)
        }
        if (pts.isEmpty()) return
        line.color = if (warn) art.ambar else art.ciano
        line.strokeWidth = art.dp(2.5f)
        path.reset()
        pts.forEachIndexed { k, p -> if (k == 0) path.moveTo(x(p.first), y(p.second)) else path.lineTo(x(p.first), y(p.second)) }
        c.drawPath(path, line)
        art.fill.color = line.color
        val lastP = pts.last()
        c.drawCircle(x(lastP.first), y(lastP.second), art.dp(5f), art.fill)
    }

    private fun alert(c: Canvas, leak: IndexedValue<PneusLog.Trend?>?, trends: List<PneusLog.Trend?>, r: RectF) {
        val padX = art.dp(26f)
        if (leak != null) {
            val tr = leak.value!!
            art.card(c, r, edge = art.ambar, background = AMBER_BG)
            val text = "O ${CarState.TYRE[leak.index]} perde uns ${CarState.dec(-tr.perDay)} psi por dia. Vale calibrar e olhar se tem furo."
            art.text(c, text, r.left + padX, r.centerY() + art.dp(8f), art.dp(21f), art.ambar, art.medium, maxW = r.width() - 2 * padX)
        } else {
            art.card(c, r)
            val text = if (trends.all { it == null }) "Uma leitura a cada 2 horas com o carro ligado. O aviso de vazamento lento aparece com 6 leituras em 2 dias ou mais."
            else "Nenhum pneu perdendo pressão aos poucos nos últimos 7 dias."
            art.text(c, text, r.left + padX, r.centerY() + art.dp(7f), art.dp(19f), art.muted, art.regular, maxW = r.width() - 2 * padX)
        }
    }

    companion object {
        private const val AMBER_BG = 0xFF2A1F07.toInt()
    }
}

/** O que a aba Portão mostra. */
class PortaoData(val entries: List<PortaoLog.Entry>, val now: Long)

/**
 * A aba Portão (v72): as últimas vezes em que o Jarvis abriu, fechou, recusou ou você marcou à mão, de onde veio o
 * pedido e o que o sensor de fechado disse depois (em verde confirmado, em âmbar sem confirmação).
 */
class PortaoView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private var data: PortaoData? = null

    fun show(d: PortaoData) {
        data = d
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val wide = w >= h
        val pad = art.dp(if (wide) 24f else 20f)
        val d = data
        val list = d?.entries.orEmpty().reversed()
        if (d == null || list.isEmpty()) {
            art.emptyCard(
                c, RectF(pad, pad, w - pad, min(h - pad, pad + art.dp(200f))), "Nenhum registro ainda",
                listOf("Cada vez que o Jarvis abrir ou fechar o portão aparece aqui,", "com de onde veio o pedido e o que o sensor de fechado disse depois."),
            )
            return
        }
        // resumo de hoje
        val today = list.filter { Fmt.day(it.at, d.now).length <= 5 }
        val opens = today.count { it.what == "Abrir" && !it.result.startsWith("não acionei") }
        val closes = today.count { it.what == "Fechar" && !it.result.startsWith("não acionei") }
        val unconfirmed = today.count { it.tone == 2 && !it.result.startsWith("não acionei") }
        val summary = "Hoje: " + plural(opens, "abertura", "aberturas") + ", " + plural(closes, "fechamento", "fechamentos") +
            if (unconfirmed > 0) " · " + plural(unconfirmed, "sem confirmação do sensor", "sem confirmação do sensor") else ""
        art.text(c, summary, pad, pad + art.dp(24f), art.dp(22f), art.text, art.medium, maxW = w - 2 * pad - art.dp(260f))
        val area = RectF(pad, pad + art.dp(42f), w - pad, h - pad)
        val rowH = art.dp(if (wide) 66f else 92f)
        val gap = art.dp(10f)
        val fit = ((area.height() + gap) / (rowH + gap)).toInt().coerceAtLeast(1)
        val shown = list.take(fit)
        for ((i, e) in shown.withIndex()) {
            val r = RectF(area.left, area.top + i * (rowH + gap), area.right, area.top + i * (rowH + gap) + rowH)
            art.card(c, r, edge = if (e.tone == 2) AMBER_EDGE else art.line)
            val padX = art.dp(22f)
            val color = when (e.tone) { 1 -> art.green; 2 -> art.ambar; else -> art.muted }
            if (wide) {
                art.text(c, Fmt.day(e.at, d.now), r.left + padX, r.centerY() + art.dp(8f), art.dp(22f), art.muted, art.regular, maxW = art.dp(150f))
                art.text(c, e.what, r.left + padX + art.dp(170f), r.centerY() + art.dp(8f), art.dp(24f), art.text, art.semibold, maxW = art.dp(210f))
                art.text(c, origin(e.origin), r.left + padX + art.dp(400f), r.centerY() + art.dp(8f), art.dp(20f), art.muted, art.regular, maxW = art.dp(240f))
                art.text(c, e.result, r.right - padX, r.centerY() + art.dp(8f), art.dp(20f), color, art.regular, Paint.Align.RIGHT, r.width() - art.dp(690f))
            } else {
                art.text(c, Fmt.day(e.at, d.now), r.left + padX, r.top + art.dp(36f), art.dp(20f), art.muted, art.regular, maxW = art.dp(140f))
                art.text(c, e.what, r.left + padX + art.dp(150f), r.top + art.dp(36f), art.dp(22f), art.text, art.semibold, maxW = art.dp(190f))
                art.text(c, origin(e.origin), r.right - padX, r.top + art.dp(36f), art.dp(19f), art.muted, art.regular, Paint.Align.RIGHT, r.width() - art.dp(380f))
                art.text(c, e.result, r.left + padX, r.bottom - art.dp(18f), art.dp(19f), color, art.regular, maxW = r.width() - 2 * padX)
            }
        }
        if (list.size > shown.size) {
            art.text(c, "as últimas ${shown.size} de ${list.size}", w - pad, pad + art.dp(24f), art.dp(17f), art.muted, art.regular, Paint.Align.RIGHT)
        }
    }

    private fun origin(o: String): String = when (o) {
        "voz" -> "pela voz"
        "tela" -> "pelo botão da tela"
        "toque na tela" -> "toque na tela"
        else -> o
    }

    private fun plural(n: Int, one: String, many: String) = if (n == 1) "1 $one" else "$n $many"

    companion object {
        private const val AMBER_EDGE = 0xFF8A6A2A.toInt()
    }
}
