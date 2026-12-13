package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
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
 * As leituras de agora para a aba Estrada e para o pop-up da Estrada por cima do Waze (v75: o pop-up monta os números
 * fora da tela do Jarvis). [withHome] = calcular a distância até em casa (o pop-up não mostra).
 */
internal fun estradaNow(ctx: Context, withHome: Boolean = true): EstradaData {
    val app = ctx.applicationContext
    val cfg = Config(app)
    val mono = SystemClock.elapsedRealtime()
    val full = CarLink.full?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 5 * 60_000L }
    val quick = CarLink.quick?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
    val live = CarLink.live?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
    val newest = listOfNotNull(live, quick, full).maxByOrNull { it.gotAt }
    val limit = if (CarLive.active) CarLive.STALE_MS else CarLive.STALE_SLOW_MS
    val age = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxOfOrNull { it.gotAt }?.let { mono - it }
    val stale = CarLive.carOn && age != null && age > limit
    val engine = listOfNotNull(live, quick, full).filter { it.engineRpm != null }.maxByOrNull { it.gotAt }
    val battery = listOfNotNull(live, full).filter { it.battery != null }.maxByOrNull { it.gotAt }?.battery
    val fuel = listOfNotNull(live, full).filter { it.fuel != null }.maxByOrNull { it.gotAt }?.fuel
    val ev = listOfNotNull(live, quick, full).filter { it.evMode != null }.maxByOrNull { it.gotAt }?.evMode
    val range = full?.let { f -> if (f.fuelRange == null && f.evRange == null) null else (f.fuelRange ?: 0) + (f.evRange ?: 0) }
    val homeKm = if (!withHome) null else try {
        val home = cfg.home()
        val fix = if (home != null) CarLocation.lastFix(app) else null
        if (home != null && fix != null) Viagem.roadKm(CarLocation.distanceM(home.first, home.second, fix.lat, fix.lon)) else null
    } catch (e: Exception) {
        null
    }
    return EstradaData(
        clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale("pt", "BR")).format(java.util.Date()),
        outside = full?.outside,
        speed = newest?.speed?.let { Math.round(it).toInt() },
        stale = stale,
        gear = newest?.gear ?: full?.gear,
        engineOn = engine?.engineOn,
        rpm = engine?.engineRpm,
        ev = ev,
        fuel = fuel,
        fuelRange = full?.fuelRange,
        battery = battery?.let { Math.round(it).toInt() },
        evRange = full?.evRange,
        tyres = List(4) { full?.tyres?.getOrNull(it) },
        tyreAlerts = (0..3).map { full?.tyreAlert(it) == true },
        homeKm = homeKm,
        range = range,
    )
}

/**
 * A aba Estrada (v71): os números grandes para olhar de relance na estrada, sem a conversa nem o portão. Velocidade,
 * os pneus no carrinho (cada número do lado da sua roda), o motor a combustão (o mesmo desenho 3D da janelinha) com a
 * rotação, tanque, bateria, marcha e quanto sobra de autonomia para chegar em casa. Deitada: velocidade, pneus e
 * motor em cima e os quatro cartões embaixo; em pé, um embaixo do outro. (v73: os pneus em linha não diziam qual era
 * qual; trocaram de lugar com a marcha, a pedido do Wesley.) v75: o botão "pop-up", na linha de cima, abre o Waze e
 * troca a janelinha pequena do carro pela maior, com estes números ([CarBubble]).
 */
class EstradaView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private val car = CarArt(ctx)
    private var data: EstradaData? = null
    private val button = RectF()

    /** Toque em "pop-up". */
    var onPopup: (() -> Unit)? = null

    fun show(d: EstradaData) {
        data = d
        contentDescription = "Painel de estrada: " + (d.speed?.let { "$it quilômetros por hora" } ?: "sem velocidade")
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) return !button.isEmpty
        if (e.action == MotionEvent.ACTION_UP) {
            val slop = art.dp(12f)
            if (e.x in button.left - slop..button.right + slop && e.y in button.top - slop..button.bottom + slop) {
                performClick()
                onPopup?.invoke()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(c: Canvas) {
        val d = data ?: EMPTY
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = art.dp(if (w > h) 24f else 20f)
        val gap = art.dp(14f)
        // linha de cima: hora e temperatura lá fora, e o botão pop-up na direita (o mesmo jeito do Nova viagem)
        val headY = pad + art.dp(24f)
        val bw = art.dp(124f)
        val bh = art.dp(46f)
        val top = listOfNotNull(d.clock.ifBlank { null }, d.outside?.let { "$it° lá fora" }).joinToString(" · ")
        art.text(c, top, pad, headY, art.dp(20f), art.muted, art.regular, maxW = w - 2 * pad - bw - art.dp(24f))
        button.set(w - pad - bw, headY - bh * 0.68f, w - pad, headY - bh * 0.68f + bh)
        art.card(c, button, edge = art.ciano, background = art.bg)
        art.text(c, "pop-up", button.centerX(), button.centerY() + art.dp(7f), art.dp(20f), art.text, art.medium, Paint.Align.CENTER, bw - art.dp(16f))
        val area = RectF(pad, pad + art.dp(48f), w - pad, h - pad)
        if (w >= h) landscape(c, d, area, gap) else portrait(c, d, area, gap)
    }

    private fun landscape(c: Canvas, d: EstradaData, a: RectF, gap: Float) {
        val bottomH = (a.height() - gap) * 0.32f
        val topH = a.height() - gap - bottomH
        val speedW = (a.width() - 2 * gap) * 0.40f
        val tyresW = (a.width() - 2 * gap) * 0.25f
        val engineW = a.width() - 2 * gap - speedW - tyresW
        speedCard(c, d, RectF(a.left, a.top, a.left + speedW, a.top + topH))
        tyresCard(c, d, RectF(a.left + speedW + gap, a.top, a.left + speedW + gap + tyresW, a.top + topH))
        engineCard(c, d, RectF(a.right - engineW, a.top, a.right, a.top + topH))
        smallCards(c, d, RectF(a.left, a.bottom - bottomH, a.right, a.bottom), cols = 4, gap = gap)
    }

    private fun portrait(c: Canvas, d: EstradaData, a: RectF, gap: Float) {
        val speedH = a.height() * 0.28f
        val midH = a.height() * 0.30f
        speedCard(c, d, RectF(a.left, a.top, a.right, a.top + speedH))
        val midTop = a.top + speedH + gap
        val tyresW = (a.width() - gap) * 0.45f
        tyresCard(c, d, RectF(a.left, midTop, a.left + tyresW, midTop + midH))
        engineCard(c, d, RectF(a.left + tyresW + gap, midTop, a.right, midTop + midH))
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

    /** A marcha num cartão pequeno: P R N D lado a lado, a engatada grande (a ré em âmbar). */
    private fun gearCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val letters = listOf("P", "R", "N", "D").let { if (d.gear != null && d.gear !in it) it + d.gear else it }
        val n = letters.size
        val padX = art.dp(22f)
        val step = (r.width() - 2 * padX) / n
        val baseY = r.top + r.height() * 0.52f
        for ((i, l) in letters.withIndex()) {
            val on = l == d.gear
            val color = if (on) (if (l == "R") art.ambar else art.ciano) else art.line
            val size = min(r.height() * (if (on) 0.44f else 0.3f), step * 0.95f)
            art.text(c, l, r.left + padX + step * (i + 0.5f), baseY, size, color, if (on) art.semibold else art.regular, Paint.Align.CENTER)
        }
        art.text(c, "marcha", r.left + padX, r.top + r.height() * 0.80f, min(art.dp(21f), r.height() * 0.15f), art.muted, art.regular, maxW = r.width() - 2 * padX)
    }

    /** Os pneus no carrinho: cada pressão do lado da sua roda (em âmbar a que o carro marcar). */
    private fun tyresCard(c: Canvas, d: EstradaData, r: RectF) {
        val warnIndex = d.tyreAlerts.indexOfFirst { it }
        art.card(c, r, edge = if (warnIndex >= 0) art.ambar else art.line)
        val capH = art.dp(44f)
        val box = RectF(r.left + art.dp(8f), r.top + art.dp(18f), r.right - art.dp(8f), r.bottom - capH)
        // o carrinho é estreito (largura = 44% da altura): a altura cabe se sobrar lugar para os números dos lados
        val numberSp = min(40f, box.height() / art.density * 0.16f)
        val numW = art.dp(numberSp) * 1.3f
        val maxH = (box.width() - 2 * (numW + art.dp(26f))) / 0.44f
        val bodyH = min(box.height(), maxH).coerceAtLeast(art.dp(60f))
        val inner = RectF(box.left, box.centerY() - bodyH / 2, box.right, box.centerY() + bodyH / 2)
        car.drawTyres(c, inner, List(4) { d.tyres.getOrNull(it) }, List(4) { d.tyreAlerts.getOrElse(it) { false } }, numberSp)
        val cap = if (warnIndex >= 0) "atenção: ${CarState.TYRE[warnIndex]}" else "pneus, em psi"
        art.text(c, cap, r.centerX(), r.bottom - art.dp(18f), min(art.dp(20f), r.height() * 0.08f).coerceAtLeast(art.dp(16f)), if (warnIndex >= 0) art.ambar else art.muted, art.regular, Paint.Align.CENTER, r.width() - art.dp(16f))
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
        gearCard(c, d, cell(2))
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
