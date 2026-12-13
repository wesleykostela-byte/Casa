package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/** O que o painel de estrada mostra (a tela monta com as leituras do carro e a posição). */
class EstradaData(
    val clock: String,
    val outside: Int?,
    val speed: Int?,
    /** A leitura parou (o número fica apagado, como no painel da aba Jarvis). */
    val stale: Boolean,
    val gear: String?,
    val engineOn: Boolean?,
    val rpm: Int?,
    /** true = modo EV, false = HEV, null = não informado. */
    val ev: Boolean?,
    val fuel: Int?,
    val fuelRange: Int?,
    val battery: Int?,
    val evRange: Int?,
    val tyres: List<Int?>,
    val tyreAlerts: List<Boolean>,
    /** Quilômetros até em casa pela estrada (estimativa); null = sem casa salva ou sem posição. */
    val homeKm: Int?,
    /** A autonomia total (tanque + bateria); null = o carro não informou. */
    val range: Int?,
)

/**
 * A aba Estrada (v71): os números grandes para olhar de relance na estrada, sem a conversa nem o portão. Velocidade,
 * marcha, o motor a combustão (o mesmo desenho 3D da janelinha) com a rotação, tanque, bateria, pneus e quanto sobra
 * de autonomia para chegar em casa. Deitada: velocidade, marcha e motor em cima e os quatro cartões embaixo; em pé,
 * um embaixo do outro.
 */
class EstradaView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private val car = CarArt(ctx)
    private var data: EstradaData? = null

    fun show(d: EstradaData) {
        data = d
        contentDescription = "Painel de estrada: " + (d.speed?.let { "$it quilômetros por hora" } ?: "sem velocidade")
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val d = data ?: EMPTY
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = art.dp(if (w > h) 24f else 20f)
        val gap = art.dp(14f)
        // linha de cima: hora e temperatura lá fora
        val head = art.dp(34f)
        val top = listOfNotNull(d.clock.ifBlank { null }, d.outside?.let { "$it° lá fora" }).joinToString(" · ")
        art.text(c, top, pad, pad + art.dp(20f), art.dp(20f), art.muted, art.regular)
        val area = RectF(pad, pad + head, w - pad, h - pad)
        if (w >= h) landscape(c, d, area, gap) else portrait(c, d, area, gap)
    }

    private fun landscape(c: Canvas, d: EstradaData, a: RectF, gap: Float) {
        val bottomH = (a.height() - gap) * 0.32f
        val topH = a.height() - gap - bottomH
        val speedW = (a.width() - 2 * gap) * 0.48f
        val gearW = (a.width() - 2 * gap) * 0.15f
        val engineW = a.width() - 2 * gap - speedW - gearW
        speedCard(c, d, RectF(a.left, a.top, a.left + speedW, a.top + topH))
        gearCard(c, d, RectF(a.left + speedW + gap, a.top, a.left + speedW + gap + gearW, a.top + topH), vertical = true)
        engineCard(c, d, RectF(a.right - engineW, a.top, a.right, a.top + topH))
        smallCards(c, d, RectF(a.left, a.bottom - bottomH, a.right, a.bottom), cols = 4, gap = gap)
    }

    private fun portrait(c: Canvas, d: EstradaData, a: RectF, gap: Float) {
        val speedH = a.height() * 0.30f
        val midH = a.height() * 0.25f
        speedCard(c, d, RectF(a.left, a.top, a.right, a.top + speedH))
        val midTop = a.top + speedH + gap
        val gearW = (a.width() - gap) * 0.38f
        gearCard(c, d, RectF(a.left, midTop, a.left + gearW, midTop + midH), vertical = false)
        engineCard(c, d, RectF(a.left + gearW + gap, midTop, a.right, midTop + midH))
        smallCards(c, d, RectF(a.left, midTop + midH + gap, a.right, a.bottom), cols = 2, gap = gap)
    }

    private fun speedCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val s = d.speed?.toString() ?: "--"
        val color = if (d.speed == null || d.stale) art.dim else art.text
        val unit = art.dp(26f)
        val size = min(r.height() * 0.62f, r.width() * 0.36f)
        val base = r.centerY() + size * 0.30f - unit * 0.4f
        art.text(c, s, r.centerX(), base, size, color, art.light, Paint.Align.CENTER, r.width() - art.dp(40f))
        art.text(c, if (d.stale && d.speed != null) "km/h · leitura parada" else "km/h", r.centerX(), base + unit * 1.7f, unit, art.muted, art.regular, Paint.Align.CENTER, r.width() - art.dp(40f))
    }

    private fun gearCard(c: Canvas, d: EstradaData, r: RectF, vertical: Boolean) {
        art.card(c, r)
        val letters = listOf("P", "R", "N", "D").let { if (d.gear != null && d.gear !in it) it + d.gear else it }
        val n = letters.size
        for ((i, l) in letters.withIndex()) {
            val on = l == d.gear
            val color = if (on) (if (l == "R") art.ambar else art.ciano) else art.line
            if (vertical) {
                val step = r.height() / (n + 0.4f)
                val size = min(step * (if (on) 0.82f else 0.56f), r.width() * 0.6f)
                art.text(c, l, r.centerX(), r.top + step * (i + 0.7f) + size * 0.36f, size, color, if (on) art.semibold else art.regular, Paint.Align.CENTER)
            } else {
                val step = r.width() / (n + 0.4f)
                val size = min(r.height() * (if (on) 0.5f else 0.34f), step * 0.9f)
                art.text(c, l, r.left + step * (i + 0.7f), r.centerY() + size * 0.36f, size, color, if (on) art.semibold else art.regular, Paint.Align.CENTER)
            }
        }
    }

    private fun engineCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val on = if (d.stale) null else d.engineOn
        val rpm = if (d.stale) null else d.rpm
        val textH = art.dp(76f)
        val box = RectF(r.left + art.dp(24f), r.top + art.dp(22f), r.right - art.dp(24f), r.bottom - textH - art.dp(8f))
        car.drawEngine(c, box, on, glowMax = min(box.width(), box.height()) * 0.55f)
        val big = car.engineText(on, rpm)
        art.text(c, big, r.centerX(), r.bottom - textH + art.dp(34f), art.dp(36f), car.engineTextColor(on), art.semibold, Paint.Align.CENTER, r.width() - art.dp(24f))
        val mode = when (d.ev) { true -> "EV"; false -> "HEV"; null -> null }
        val what = when (on) {
            true -> "motor a combustão ligado"
            false -> "motor a combustão desligado"
            null -> "motor sem leitura"
        }
        art.text(c, listOfNotNull(what, mode).joinToString(" · "), r.centerX(), r.bottom - art.dp(20f), art.dp(19f), art.muted, art.regular, Paint.Align.CENTER, r.width() - art.dp(24f))
    }

    private fun smallCards(c: Canvas, d: EstradaData, a: RectF, cols: Int, gap: Float) {
        val rows = if (cols >= 4) 1 else 2
        val cw = (a.width() - gap * (cols - 1)) / cols
        val ch = (a.height() - gap * (rows - 1)) / rows
        fun cell(i: Int) = RectF(a.left + (i % cols) * (cw + gap), a.top + (i / cols) * (ch + gap), a.left + (i % cols) * (cw + gap) + cw, a.top + (i / cols) * (ch + gap) + ch)

        val tank = d.fuel?.let { "$it%" } ?: "--"
        stat(c, cell(0), tank, art.text, "tanque" + (d.fuelRange?.let { " · ${CarState.num(it)} km" } ?: ""))
        val bat = d.battery?.let { "$it%" } ?: "--"
        stat(c, cell(1), bat, art.ciano, "bateria" + (d.evRange?.let { " · ${CarState.num(it)} km" } ?: ""))
        tyresCard(c, d, cell(2))
        homeCard(c, d, cell(3))
    }

    /** Um cartão pequeno: o número grande em cima e a legenda embaixo. */
    private fun stat(c: Canvas, r: RectF, big: String, color: Int, caption: String, captionColor: Int = art.muted) {
        art.card(c, r)
        val padX = art.dp(22f)
        val size = min(r.height() * 0.40f, art.dp(60f))
        val maxW = r.width() - 2 * padX
        art.text(c, big, r.left + padX, r.top + r.height() * 0.50f, size, color, art.medium, maxW = maxW)
        art.text(c, caption, r.left + padX, r.top + r.height() * 0.80f, min(art.dp(21f), r.height() * 0.15f), captionColor, art.regular, maxW = maxW)
    }

    private fun tyresCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val padX = art.dp(22f)
        val maxW = r.width() - 2 * padX
        val size = min(r.height() * 0.36f, art.dp(52f))
        val y = r.top + r.height() * 0.50f
        var x = r.left + padX
        val values = (0..3).map { i -> d.tyres.getOrNull(i)?.let { CarState.psi(it).toString() } ?: "--" }
        // os quatro números com espaço entre eles, na ordem dianteiro esq., dianteiro dir., traseiro esq., traseiro dir.
        val joined = values.joinToString("  ")
        val sz = art.fit(joined, size, art.medium, maxW)
        val space = art.paint.measureText("  ")
        for ((i, v) in values.withIndex()) {
            val alert = d.tyreAlerts.getOrElse(i) { false }
            art.paint.textAlign = Paint.Align.LEFT
            art.paint.textSize = sz
            art.paint.typeface = art.medium
            art.paint.color = if (alert) art.ambar else art.text
            c.drawText(v, x, y, art.paint)
            x += art.paint.measureText(v) + space
        }
        val warn = d.tyreAlerts.withIndex().firstOrNull { it.value }?.let { "atenção: pneu ${CarState.TYRE[it.index]}" }
        art.text(c, warn ?: "pneus, em psi", r.left + padX, r.top + r.height() * 0.80f, min(art.dp(21f), r.height() * 0.15f), if (warn != null) art.ambar else art.muted, art.regular, maxW = maxW)
    }

    private fun homeCard(c: Canvas, d: EstradaData, r: RectF) {
        val home = d.homeKm
        val range = d.range
        when {
            home == null -> stat(c, r, "--", art.muted, "casa não salva ou sem posição")
            range == null -> stat(c, r, "${CarState.num(home)} km", art.text, "até em casa (sem autonomia agora)")
            home <= 3 -> stat(c, r, "em casa", art.green, "a ${CarState.num(home)} km de casa")
            range - home >= 0 -> stat(c, r, "${CarState.num(range - home)} km", art.green, "de sobra até em casa")
            else -> stat(c, r, "faltam ${CarState.num(home - range)} km", art.ambar, "para chegar em casa: abasteça", art.ambar)
        }
    }

    companion object {
        private val EMPTY = EstradaData("", null, null, false, null, null, null, null, null, null, null, null, List(4) { null }, List(4) { false }, null, null)
    }
}
