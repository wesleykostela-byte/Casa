package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/** O que a aba Viagem mostra (a tela monta com a [Viagem.Trip], a última leitura do carro e a posição). */
class ViagemData(
    /** null = nenhuma viagem ainda. */
    val trip: Viagem.Trip?,
    /** "Sábado, 12 de dezembro · saída às 5:11". */
    val subtitle: String,
    val title: String,
    /** O preço do litro de Configurações (null = não preenchido: o custo não aparece). */
    val price: Double?,
    /** Até em casa pela estrada e a autonomia do carro agora (tanque e bateria). */
    val homeKm: Int?,
    val fuelRange: Int?,
    val evRange: Int?,
    /** "13:40" de cada abastecimento. */
    val refuelTimes: List<String>,
    /** v81: a distância veio da rota de verdade (false = linha reta vezes 1,3). */
    val homeMeasured: Boolean = false,
    /** v81: o km/l usado no tanque e se foi medido (false = o conservador de estrada, sem medição). */
    val fuelKmL: Double? = null,
    val fuelMeasured: Boolean = false,
    /** v100: o placar da economia (null = sem o preço do litro). */
    val placar: Placar.Resumo? = null,
)

/**
 * A aba Viagem (v71): quanto rodou, quanto gastou de combustível e quanto foi no EV, como a viagem foi feita (EV x
 * HEV, motor a combustão, tanque e bateria de saída) e se dá para chegar em casa sem abastecer. O custo só aparece com
 * o preço do litro preenchido em Configurações. O botão "Nova viagem" recomeça a conta.
 */
class ViagemView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private var data: ViagemData? = null
    private val button = RectF()
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    /** v85: o recorte da barra EV × HEV, reaproveitado (antes, um caminho novo a cada desenho). */
    private val barClip = android.graphics.Path()

    /** Toque em "Nova viagem". */
    var onNewTrip: (() -> Unit)? = null

    fun show(d: ViagemData) {
        data = d
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) return !button.isEmpty
        if (e.action == MotionEvent.ACTION_UP) {
            val slop = art.dp(12f)
            if (e.x in button.left - slop..button.right + slop && e.y in button.top - slop..button.bottom + slop) {
                performClick()
                onNewTrip?.invoke()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(c: Canvas) {
        val d = data
        val w = width.toFloat()
        val h = height.toFloat()
        val wide = w >= h
        val pad = art.dp(if (wide) 28f else 22f)
        val gap = art.dp(14f)
        val t = d?.trip

        // uma linha só: o título, a data e a hora de saída, e o botão Nova viagem (v73: a central deixa uns 490 dp de
        // altura para a aba, e o título grande em duas linhas comia espaço dos números)
        val bw = art.dp(170f)
        val bh = art.dp(46f)
        val headY = pad + art.dp(26f)
        val titleW = art.text(c, d?.title ?: "Viagem", pad, headY, art.dp(28f), art.text, art.semibold, maxW = w * 0.4f)
        art.text(c, d?.subtitle.orEmpty(), pad + titleW + art.dp(18f), headY, art.dp(19f), art.muted, art.regular, maxW = w - 2 * pad - titleW - bw - art.dp(40f))
        // sem viagem não há o que recomeçar: o botão some
        if (t != null) {
            button.set(w - pad - bw, headY - bh * 0.68f, w - pad, headY - bh * 0.68f + bh)
            art.card(c, button, edge = art.line, background = art.bg)
            art.text(c, "Nova viagem", button.centerX(), button.centerY() + art.dp(7f), art.dp(19f), art.text, art.medium, Paint.Align.CENTER, bw - art.dp(16f))
        } else {
            button.setEmpty()
        }

        val top = pad + art.dp(48f)
        if (t == null) {
            val r = RectF(pad, top, w - pad, min(h - pad, top + art.dp(200f)))
            art.card(c, r)
            art.text(c, "Nenhuma viagem ainda", r.left + art.dp(28f), r.top + art.dp(52f), art.dp(30f), art.text, art.medium, maxW = r.width() - art.dp(56f))
            val lines = listOf(
                "A viagem começa quando o carro liga e continua pelas paradas.",
                "Ela recomeça depois de 6 horas com o carro desligado, ou no botão Nova viagem.",
            )
            for ((i, l) in lines.withIndex()) {
                art.text(c, l, r.left + art.dp(28f), r.top + art.dp(98f) + i * art.dp(34f), art.dp(21f), art.muted, art.regular, maxW = r.width() - art.dp(56f))
            }
            return
        }
        val area = RectF(pad, top, w - pad, h - pad)
        val cards = statCards(d, t)
        if (wide) {
            // deitada: os números numa linha e, embaixo, "como foi feita" e "chega em casa?" lado a lado
            val statH = min(art.dp(150f), area.height() * 0.38f)
            statRow(c, cards, RectF(area.left, area.top, area.right, area.top + statH), cols = cards.size, gap = gap)
            val lowTop = area.top + statH + gap
            val half = (area.width() - gap) / 2
            howCard(c, d, t, RectF(area.left, lowTop, area.left + half, area.bottom), stacked = true)
            homeCard(c, d, RectF(area.right - half, lowTop, area.right, area.bottom))
        } else {
            // em pé: alturas pelo conteúdo, de cima para baixo (sobra espaço embaixo, sem esticar os cartões)
            val rows = (cards.size + 1) / 2
            val statH = rows * art.dp(170f) + (rows - 1) * gap
            val howH = art.dp(240f)
            val homeH = art.dp(250f)
            var y = area.top
            statRow(c, cards, RectF(area.left, y, area.right, y + statH), cols = 2, gap = gap)
            y += statH + gap
            howCard(c, d, t, RectF(area.left, y, area.right, min(area.bottom, y + howH)), stacked = true)
            y += howH + gap
            if (y < area.bottom - art.dp(120f)) homeCard(c, d, RectF(area.left, y, area.right, min(area.bottom, y + homeH)))
        }
    }

    private class Stat(val big: String, val color: Int, val caption: String, val note: String)

    private fun statCards(d: ViagemData, t: Viagem.Trip): List<Stat> {
        val km = t.km.roundToInt()
        val liters = t.liters
        val out = mutableListOf(
            Stat("${CarState.num(km)} km", art.text, "rodados", Viagem.duration(t.onMs) + " com o carro ligado"),
            Stat(
                if (liters < 0.5) "0 L" else "${CarState.num(liters.roundToInt())} L", art.text, "de combustível",
                if (liters >= 1.0 && km > 0) "${CarState.dec(km / liters)} km por litro" else "ainda sem gasto medido",
            ),
        )
        val share = t.evShare
        val evKm = share?.let { (km * it).roundToInt() }
        out += Stat(
            evKm?.let { "${CarState.num(it)} km" } ?: "--", art.ciano, "no modo EV",
            share?.let { "${(it * 100).roundToInt()}% da viagem" } ?: "ainda sem distância medida",
        )
        val price = d.price
        if (price != null) {
            out += Stat(Viagem.money(liters * price), art.text, "de combustível", "a ${Viagem.money(price)} o litro")
        }
        // v100: o placar da economia (7 dias em destaque; hoje e o mês embaixo), contra um sedã só a gasolina
        d.placar?.let { p -> out += placarStat(p) }
        return out
    }

    private fun placarStat(p: Placar.Resumo): Stat {
        val w = p.week
        val good = w.saved >= -0.5
        val big = if (w.km < 0.5) "--" else Placar.money(w.saved)
        val caption = if (good) "economia em 7 dias" else "a mais em 7 dias"
        fun short(c: Placar.Conta) = if (c.km < 0.5) "--" else (if (c.saved < -0.5) "-" else "") + Placar.money(c.saved)
        // v106 (auditoria): sem o preço do kWh, a energia da tomada entra como zero; o cartão avisa (a voz já avisava)
        val note = "hoje ${short(p.today)}, no mês ${short(p.month)}" + if (p.kwhPrice == null) "; sem a energia da tomada" else ""
        return Stat(big, if (good) art.green else art.ambar, caption, note)
    }

    private fun statRow(c: Canvas, cards: List<Stat>, a: RectF, cols: Int, gap: Float) {
        val rows = (cards.size + cols - 1) / cols
        val cw = (a.width() - gap * (cols - 1)) / cols
        val ch = (a.height() - gap * (rows - 1)) / rows
        for ((i, s) in cards.withIndex()) {
            // número ímpar de cartões em duas colunas: o último ocupa a linha inteira
            val wideLast = cols > 1 && i == cards.size - 1 && cards.size % cols != 0
            val r = RectF(
                a.left + (i % cols) * (cw + gap), a.top + (i / cols) * (ch + gap),
                if (wideLast) a.right else a.left + (i % cols) * (cw + gap) + cw, a.top + (i / cols) * (ch + gap) + ch,
            )
            art.card(c, r)
            val padX = art.dp(24f)
            val maxW = r.width() - 2 * padX
            // de baixo para cima: a nota e a legenda com tamanho fixo (legíveis), o número grande com o que sobrar
            val noteSize = art.dp(17f)
            val capSize = art.dp(20f)
            val noteY = r.bottom - art.dp(16f)
            val capY = noteY - noteSize - art.dp(8f)
            val big = min(art.dp(60f), (capY - capSize - r.top - art.dp(14f)) * 0.95f)
            art.text(c, s.big, r.left + padX, capY - capSize - art.dp(8f), big, s.color, art.medium, maxW = maxW)
            art.text(c, s.caption, r.left + padX, capY, capSize, art.text, art.regular, maxW = maxW)
            art.text(c, s.note, r.left + padX, noteY, noteSize, art.muted, art.regular, maxW = maxW)
        }
    }

    /** "Como a viagem foi feita": a barra EV x HEV e as linhas do motor, da bateria e do tanque. */
    private fun howCard(c: Canvas, d: ViagemData, t: Viagem.Trip, r: RectF, stacked: Boolean) {
        art.card(c, r)
        val padX = art.dp(28f)
        val inner = r.width() - 2 * padX
        // empilhada: o título, a barra e quatro linhas têm de caber na altura do cartão (deitada fica com uns 225 dp)
        val lineH = (if (stacked) (r.height() - art.dp(60f)) / 6.2f else r.height() * 0.18f).coerceIn(art.dp(24f), art.dp(32f))
        art.text(c, "Como a viagem foi feita", r.left + padX, r.top + lineH * 1.15f, min(art.dp(23f), lineH * 0.75f), art.text, art.medium, maxW = inner)
        // a barra
        val barTop = r.top + lineH * 1.6f
        val barH = if (stacked) min(art.dp(38f), lineH * 1.15f) else min(art.dp(44f), r.height() * 0.24f)
        val barR = RectF(r.left + padX, barTop, r.right - padX, barTop + barH)
        val km = t.km.roundToInt()
        val share = t.evShare
        val rad = barH / 2
        if (share == null || km == 0) {
            bar.color = art.line
            c.drawRoundRect(barR, rad, rad, bar)
            art.text(c, "ainda sem distância medida", barR.left + art.dp(18f), barR.centerY() + art.dp(7f), art.dp(19f), art.muted, art.regular)
        } else {
            val evKm = (km * share).roundToInt()
            val split = barR.left + barR.width() * share.toFloat()
            c.save()
            barClip.reset()
            barClip.addRoundRect(barR, rad, rad, android.graphics.Path.Direction.CW)
            c.clipPath(barClip)
            bar.color = art.ciano
            c.drawRect(barR.left, barR.top, split, barR.bottom, bar)
            bar.color = HEV
            c.drawRect(split, barR.top, barR.right, barR.bottom, bar)
            c.restore()
            val labelSize = min(art.dp(20f), barH * 0.48f)
            val ty = barR.centerY() + labelSize * 0.36f
            val evText = "EV · ${CarState.num(evKm)} km"
            val hevText = "HEV · ${CarState.num(km - evKm)} km"
            art.fit(evText, labelSize, art.semibold, 0f)
            if (art.paint.measureText(evText) + art.dp(24f) < split - barR.left) art.text(c, evText, barR.left + art.dp(14f), ty, labelSize, DARK, art.semibold)
            art.fit(hevText, labelSize, art.semibold, 0f)
            if (art.paint.measureText(hevText) + art.dp(24f) < barR.right - split) art.text(c, hevText, split + art.dp(14f), ty, labelSize, DARK, art.semibold)
        }
        // as linhas embaixo da barra: deitada em duas colunas, em pé uma embaixo da outra
        val engine = t.engineShare?.let { "Motor a combustão ligado em ${(it * 100).roundToInt()}% do tempo" } ?: "Motor a combustão: sem leitura"
        val battery = pctLine("Bateria", t.startBattery?.roundToInt(), t.battery?.roundToInt())
        val tank = pctLine("Tanque", t.startFuel, t.fuel)
        val refuels = when (d.refuelTimes.size) {
            0 -> "Nenhum abastecimento"
            1 -> "Um abastecimento às ${d.refuelTimes[0]}"
            else -> "${d.refuelTimes.size} abastecimentos (o último às ${d.refuelTimes.last()})"
        }
        val size1 = min(art.dp(21f), lineH * 0.7f)
        val size2 = min(art.dp(19f), lineH * 0.64f)
        if (stacked) {
            var y = barR.bottom + lineH * 1.1f
            for ((i, l) in listOf(engine, tank, battery, refuels).withIndex()) {
                art.text(c, l, r.left + padX, y, if (i < 2) size1 else size2, if (i < 2) art.text else art.muted, art.regular, maxW = inner)
                y += lineH * 0.95f
            }
            return
        }
        val y1 = barR.bottom + lineH * 1.05f
        val y2 = y1 + lineH * 0.95f
        val half = inner / 2 - art.dp(10f)
        art.text(c, engine, r.left + padX, y1, size1, art.text, art.regular, maxW = half)
        art.text(c, battery, r.left + padX, y2, size2, art.muted, art.regular, maxW = half)
        art.text(c, tank, r.right - padX, y1, size1, art.text, art.regular, Paint.Align.RIGHT, half)
        art.text(c, refuels, r.right - padX, y2, size2, art.muted, art.regular, Paint.Align.RIGHT, half)
    }

    private fun pctLine(what: String, start: Int?, now: Int?): String = when {
        start != null && now != null -> "$what: saiu com $start%, está com $now%"
        now != null -> "$what: está com $now%"
        else -> "$what: sem leitura"
    }

    /** "Dá para chegar em casa sem abastecer?": a resposta grande e a barra da autonomia com a marca de casa. */
    private fun homeCard(c: Canvas, d: ViagemData, r: RectF) {
        val home = d.homeKm
        val range = if (d.fuelRange == null && d.evRange == null) null else (d.fuelRange ?: 0) + (d.evRange ?: 0)
        // v81: "sim" só com folga de 10% (no mínimo 20 km); abaixo disso, no limite
        val state = if (home != null && range != null && home > 3) Autonomia.state(range, home) else null
        val ok = state == Autonomia.State.OK
        val short = state == Autonomia.State.SHORT || state == Autonomia.State.TIGHT
        art.card(c, r, edge = if (ok) art.green else if (short) art.ambar else art.line)
        val padX = art.dp(28f)
        val inner = r.width() - 2 * padX
        val unit = min(art.dp(32f), r.height() * 0.17f)
        art.text(c, "Dá para chegar em casa sem abastecer?", r.left + padX, r.top + unit * 1.2f, min(art.dp(23f), unit * 0.75f), art.text, art.medium, maxW = inner)
        val (answer, color) = when {
            home == null -> "Salve a casa em Configurações" to art.muted
            range == null -> "Sem a autonomia do carro agora" to art.muted
            home <= 3 -> "Você já está em casa" to art.green
            ok -> "Sim, com ${CarState.num(range - home)} km de sobra" to art.green
            state == Autonomia.State.TIGHT -> "No limite: sobram só ${CarState.num(range - home)} km" to art.ambar
            else -> "Não: faltam ${CarState.num(home - range)} km" to art.ambar
        }
        val bigY = r.top + unit * 1.2f + min(art.dp(64f), r.height() * 0.3f)
        art.text(c, answer, r.left + padX, bigY, min(art.dp(56f), r.height() * 0.26f), color, art.semibold, maxW = inner)
        if (home == null || range == null || range <= 0) return
        // a barra: a autonomia inteira, com um traço onde fica a casa
        val barH = min(art.dp(18f), r.height() * 0.08f)
        val barTop = bigY + unit * 0.9f
        val barR = RectF(r.left + padX, barTop, r.right - padX, barTop + barH)
        val full = maxOf(range, home).toFloat()
        val rad = barH / 2
        bar.color = if (ok) GREEN_DARK else AMBER_DARK
        c.drawRoundRect(barR, rad, rad, bar)
        bar.color = if (ok) art.green else art.ambar
        val rangeEnd = barR.left + barR.width() * (range / full)
        c.drawRoundRect(barR.left, barR.top, rangeEnd, barR.bottom, rad, rad, bar)
        val homeX = barR.left + barR.width() * (home / full)
        bar.color = art.text
        c.drawRect(homeX - art.dp(1.5f), barR.top - art.dp(6f), homeX + art.dp(1.5f), barR.bottom + art.dp(6f), bar)
        val capY = barR.bottom + unit * 1.1f
        val cap = min(art.dp(20f), unit * 0.66f)
        val homeText = "casa a ${CarState.num(home)} km " + if (d.homeMeasured) "pela estrada" else "(estimativa pela estrada)"
        val parts = listOfNotNull(
            d.fuelRange?.let { km ->
                "${CarState.num(km)} no tanque" + (d.fuelKmL?.let { " (${CarState.dec(it)} km/l${if (d.fuelMeasured) "" else ", estimado"})" } ?: "")
            },
            d.evRange?.let { "${CarState.num(it)} na bateria" },
        )
        val rangeText = "autonomia de ${CarState.num(range)} km: " + parts.joinToString(" e ")
        if (r.width() < art.dp(900f)) {
            // estreito (em pé): uma linha embaixo da outra
            art.text(c, homeText, r.left + padX, capY, cap, art.text, art.regular, maxW = inner)
            art.text(c, rangeText, r.left + padX, capY + unit * 0.95f, cap, art.muted, art.regular, maxW = inner)
        } else {
            art.text(c, homeText, r.left + padX, capY, cap, art.text, art.regular, maxW = inner * 0.48f)
            art.text(c, rangeText, r.right - padX, capY, cap, art.text, art.regular, Paint.Align.RIGHT, inner * 0.5f)
        }
    }

    companion object {
        /** Laranja do trecho HEV (o mesmo tom do motor a combustão, um pouco mais escuro). */
        private const val HEV = 0xFFE8813D.toInt()
        private const val DARK = 0xFF0B1422.toInt()
        private const val GREEN_DARK = 0xFF1D4A40.toInt()
        private const val AMBER_DARK = 0xFF4A3A18.toInt()
    }
}
