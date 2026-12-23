package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.min

/**
 * O pop-up da Estrada (v75, pedido do Wesley em 13/12): a aba Estrada em janelinha, por cima de qualquer app (o Waze, o
 * YouTube...), para olhar os números sem sair dele. Aparece pelo botão "pop-up" da aba Estrada, no lugar da janelinha pequena (que continua
 * sendo a de sempre). De cima para baixo: a velocidade com a marcha, bateria e tanque com as autonomias, os pneus no
 * carrinho e o motor, e dois botões: "diminuir" (volta para a janelinha pequena) e "Jarvis" (abre a aba Estrada).
 * Desenhada como a pequena: só redesenha quando chega leitura nova, sem animação.
 */
class EstradaPopupView(ctx: Context) : View(ctx) {
    private val art = TelaArt(ctx)
    private val car = CarArt(ctx)
    private var data: EstradaData? = null

    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PANEL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = art.dp(1f)
        color = ctx.getColor(R.color.contorno)
    }
    private val shrinkButton = RectF()
    private val jarvisButton = RectF()

    /** v130: a próxima virada da rota aberta no Jarvis, numa faixa em cima (só com rota). */
    private val rota = RotaArt(art)
    private val setaBox = RectF()
    private val faixaDaRota: Float get() = if (data?.rota != null) art.dp(ROTA_DP) else 0f

    fun show(d: EstradaData) {
        val old = data
        if (old != null && same(old, d)) return
        data = d
        contentDescription = "Pop-up da estrada: " + (d.rota?.let { it.descreve() + ", " } ?: "") +
            (d.speed?.let { "$it quilômetros por hora" } ?: "sem velocidade") + (d.limit?.let { ", máxima $it" } ?: "")
        // com a rota, a janelinha cresce para caber a faixa
        if ((old?.rota == null) != (d.rota == null)) requestLayout()
        invalidate()
    }

    /** Só redesenha se algo que aparece mudou (a leitura chega a cada meio segundo). */
    private fun same(a: EstradaData, b: EstradaData): Boolean =
        a.speed == b.speed && a.stale == b.stale && a.gear == b.gear && a.engineOn == b.engineOn && a.rpm == b.rpm &&
            a.ev == b.ev && a.fuel == b.fuel && a.fuelRange == b.fuelRange && a.fuelRangeReal == b.fuelRangeReal && a.battery == b.battery &&
            a.evRange == b.evRange && a.tyres == b.tyres && a.tyreAlerts == b.tyreAlerts &&
            a.hevKmL == b.hevKmL && a.overallKmL == b.overallKmL && (a.measuredL == null) == (b.measuredL == null) &&
            a.limit == b.limit && (if (a.rota == null) b.rota == null else a.rota.igual(b.rota))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(art.dp(WIDTH_DP).toInt(), (art.dp(HEIGHT_DP) + faixaDaRota).toInt())
        layoutButtons()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutButtons()
    }

    private fun layoutButtons() {
        val w = art.dp(WIDTH_DP)
        val h = art.dp(HEIGHT_DP)
        val pad = art.dp(PAD_DP)
        val bh = art.dp(BUTTON_DP)
        val gap = art.dp(8f)
        val bw = (w - 2 * pad - gap) / 2
        shrinkButton.set(pad, h - pad - bh, pad + bw, h - pad)
        jarvisButton.set(w - pad - bw, h - pad - bh, w - pad, h - pad)
    }

    /** O que um toque em ([x], [y]) da janelinha faz: [SHRINK], [OPEN_JARVIS] ou [NONE] (arrastar). */
    fun actionAt(x: Float, y0: Float): Int {
        val slop = art.dp(6f)
        // os botões ficam na parte de sempre, embaixo da faixa da rota
        val y = y0 - faixaDaRota
        fun hit(r: RectF) = x in r.left - slop..r.right + slop && y in r.top - slop..r.bottom + slop
        return when {
            hit(shrinkButton) -> SHRINK
            hit(jarvisButton) -> OPEN_JARVIS
            else -> NONE
        }
    }

    override fun onDraw(c: Canvas) {
        val d = data ?: EMPTY
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = art.dp(PAD_DP)
        val r = art.dp(16f)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, panel)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, border)
        c.save()
        d.rota?.let { t ->
            faixa(c, t, w, pad)
            c.translate(0f, faixaDaRota)
        }

        // velocidade, com a marcha na direita (a ré em âmbar)
        val speedTop = pad
        val speedH = art.dp(82f)
        val over = !d.stale && Limite.over(d.speed, d.limit)
        // v90: a velocidade fica sempre branca; acima da máxima só a plaquinha muda (pedido do Wesley, 14/12)
        val speedColor = if (d.speed == null || d.stale) art.dim else art.text
        val speedSize = art.dp(58f)
        val speedBase = speedTop + art.dp(58f)
        val speedW = art.text(c, d.speed?.toString() ?: "--", pad + art.dp(4f), speedBase, speedSize, speedColor, art.light, maxW = w * 0.62f)
        art.text(c, if (d.stale && d.speed != null) "km/h · leitura parada" else "km/h", pad + art.dp(6f), speedTop + speedH - art.dp(4f), art.dp(14f), art.muted, art.regular, maxW = w - 2 * pad)
        // v79: com a velocidade máxima, a marcha fica menor em cima e a plaquinha embaixo dela, na mesma coluna (parado em P
        // ou de ré, a plaquinha não aparece e a marcha volta ao tamanho de sempre)
        val limit = d.limit?.takeIf { d.gear != "P" && d.gear != "R" }
        val rightW: Float
        if (limit != null) {
            val radius = art.dp(19f)
            val sx = w - pad - art.dp(4f) - radius
            var gearW = 0f
            d.gear?.let { g -> gearW = art.text(c, g, sx, speedTop + art.dp(24f), art.dp(26f), art.ciano, art.semibold, Paint.Align.CENTER) }
            art.speedSign(c, sx, speedTop + art.dp(52f), radius, limit, over)
            rightW = art.dp(4f) + maxOf(radius * 2, gearW)
        } else {
            var gearW = 0f
            d.gear?.let { g ->
                val color = if (g == "R") art.ambar else art.ciano
                gearW = art.text(c, g, w - pad - art.dp(10f), speedBase - art.dp(4f), art.dp(44f), color, art.semibold, Paint.Align.RIGHT)
            }
            rightW = art.dp(10f) + gearW
        }
        // v77 (ideia do Wesley): o consumo real no meio, entre a velocidade e a marcha
        consumption(c, d, pad + art.dp(4f) + speedW + art.dp(8f), w - pad - rightW - art.dp(8f), speedTop)
        var y = speedTop + speedH + art.dp(8f)
        c.drawLine(pad, y, w - pad, y, border)

        // bateria e tanque, lado a lado (v76: nessa ordem, como na aba Jarvis; o tanque com os litros)
        y += art.dp(10f)
        val colW = (w - 2 * pad) / 2
        stat(c, pad, y, colW, d.battery?.let { "$it%" } ?: "--", art.ciano, "bateria" + (d.evRange?.let { " · ${CarState.num(it)} km" } ?: ""))
        stat(
            c, pad + colW, y, colW, d.fuel?.let { "$it%" } ?: "--", art.text, "tanque" + (d.fuelRange?.let { " · ${CarState.num(it)} km" + if (d.fuelRangeReal) "" else " (est.)" } ?: ""),
            extra = d.fuel?.let { CarState.liters(it) },
        )
        y += art.dp(52f)
        c.drawLine(pad, y, w - pad, y, border)

        // os pneus no carrinho (esquerda) e o motor com a rotação (direita)
        y += art.dp(8f)
        val rowH = art.dp(104f)
        val half = (w - 2 * pad) / 2
        car.drawTyres(
            c, RectF(pad, y + art.dp(4f), pad + half, y + rowH - art.dp(16f)),
            List(4) { d.tyres.getOrNull(it) }, List(4) { d.tyreAlerts.getOrElse(it) { false } }, numberSp = 17f,
        )
        art.text(c, "psi", pad + half / 2, y + rowH - art.dp(2f), art.dp(11f), art.muted, art.regular, Paint.Align.CENTER)
        val on = if (d.stale) null else d.engineOn
        val rpm = if (d.stale) null else d.rpm
        val ex = pad + half + half / 2
        car.drawEngine(c, RectF(ex - art.dp(36f), y + art.dp(6f), ex + art.dp(36f), y + art.dp(58f)), on, glowMax = art.dp(32f))
        art.text(c, car.engineText(on, rpm), ex, y + art.dp(80f), art.dp(15f), car.engineTextColor(on), art.medium, Paint.Align.CENTER, half - art.dp(6f))
        val mode = when (d.ev) { true -> "EV"; false -> "HEV"; null -> null }
        mode?.let { art.text(c, it, ex, y + rowH - art.dp(2f), art.dp(12f), art.muted, art.regular, Paint.Align.CENTER) }

        // os dois botões embaixo
        button(c, shrinkButton, "diminuir")
        button(c, jarvisButton, "Jarvis")
        c.restore()
    }

    /** v130: a seta, a distância, a rua e a hora da chegada, em cima dos números. */
    private fun faixa(c: Canvas, t: RotaTela, w: Float, pad: Float) {
        val alto = art.dp(ROTA_DP)
        val lado = art.dp(50f)
        setaBox.set(pad, (alto - lado) / 2, pad + lado, (alto + lado) / 2)
        rota.seta(c, setaBox, t.vira, t.angulo, t.saida, art.ciano)
        val x = setaBox.right + art.dp(10f)
        val chega = art.dp(15f)
        val wh = art.text(c, t.chegada, w - pad, art.dp(29f), chega, art.muted, art.medium, Paint.Align.RIGHT)
        art.text(c, t.dist, x, art.dp(33f), art.dp(25f), art.text, art.semibold, maxW = w - pad - x - wh - art.dp(8f))
        rota.rua(c, t.aviso ?: t.rua, x, art.dp(58f), art.dp(15f), if (t.aviso != null) art.ambar else art.text, w - pad - x)
        c.drawLine(pad, alto - art.dp(1f), w - pad, alto - art.dp(1f), border)
    }

    /**
     * O consumo real entre [x0] e [x1], na linha da velocidade: no HEV (verde) e o geral, um embaixo do outro; ainda sem
     * litros medidos, "consumo medindo". Sem lugar (menos de 44 dp), não aparece.
     */
    private fun consumption(c: Canvas, d: EstradaData, x0: Float, x1: Float, top: Float) {
        val maxW = x1 - x0
        if (maxW < art.dp(44f)) return
        val cx = (x0 + x1) / 2
        if (d.hevKmL != null || d.overallKmL != null) {
            d.hevKmL?.let {
                twoTone(c, CarState.dec(it), art.dp(18f), art.green, " km/l", art.dp(11f), cx, top + art.dp(27f), maxW)
                art.text(c, "no HEV", cx, top + art.dp(40f), art.dp(11f), art.muted, art.regular, Paint.Align.CENTER, maxW)
            }
            d.overallKmL?.let {
                val y = if (d.hevKmL != null) top + art.dp(60f) else top + art.dp(36f)
                twoTone(c, CarState.dec(it), art.dp(14f), art.text, " geral", art.dp(11f), cx, y, maxW)
            }
        } else if (d.measuredL != null) {
            art.text(c, "consumo", cx, top + art.dp(34f), art.dp(12f), art.muted, art.regular, Paint.Align.CENTER, maxW)
            art.text(c, "medindo", cx, top + art.dp(50f), art.dp(12f), art.muted, art.regular, Paint.Align.CENTER, maxW)
        }
    }

    /** "17,2" forte e " km/l" pequeno, centrados em [cx] (diminui junto se não couber em [maxW]). */
    private fun twoTone(c: Canvas, a: String, aSize: Float, aColor: Int, b: String, bSize: Float, cx: Float, y: Float, maxW: Float) {
        art.fit(a, aSize, art.medium, 0f)
        val wa = art.paint.measureText(a)
        art.fit(b, bSize, art.regular, 0f)
        val wb = art.paint.measureText(b)
        val k = if (wa + wb > maxW) maxW / (wa + wb) else 1f
        val left = cx - (wa + wb) * k / 2
        art.text(c, a, left, y, aSize * k, aColor, art.medium)
        art.text(c, b, left + wa * k, y, bSize * k, art.muted, art.regular)
    }

    /** Número grande em cima e a legenda embaixo, numa coluna; [extra] menor, do lado do número (os litros). */
    private fun stat(c: Canvas, x: Float, y: Float, colW: Float, big: String, color: Int, caption: String, extra: String? = null) {
        val maxW = colW - art.dp(10f)
        val bigW = art.text(c, big, x + art.dp(4f), y + art.dp(26f), art.dp(28f), color, art.medium, maxW = maxW)
        if (extra != null && maxW - bigW > art.dp(24f)) {
            art.text(c, extra, x + art.dp(8f) + bigW, y + art.dp(26f), art.dp(14f), color, art.medium, maxW = maxW - bigW - art.dp(4f))
        }
        art.text(c, caption, x + art.dp(4f), y + art.dp(44f), art.dp(13f), art.muted, art.regular, maxW = maxW)
    }

    private fun button(c: Canvas, r: RectF, label: String) {
        art.card(c, r, edge = art.line, background = art.bg)
        art.text(c, label, r.centerX(), r.centerY() + art.dp(6f), art.dp(17f), art.text, art.medium, Paint.Align.CENTER, r.width() - art.dp(12f))
    }

    companion object {
        /**
         * 232 x 364 dp: na tela do King (1920 x 1080, 240 dpi) dá 348 x 546 pixels; a área do app tem 604 dp de altura.
         * v106: botões de 60 dp (eram 44); v109 (auditoria USO-16): 68 dp, para tocar dirigindo (o pop-up cresceu junto).
         */
        const val WIDTH_DP = 232f
        const val HEIGHT_DP = 364f
        /** v130: a faixa da rota em cima, só com uma rota aberta. */
        const val ROTA_DP = 72f
        private const val PAD_DP = 12f
        private const val BUTTON_DP = 68f
        private const val PANEL = 0xF0152538.toInt()

        const val NONE = 0
        const val SHRINK = 1
        const val OPEN_JARVIS = 2

        private val EMPTY = EstradaData("", null, null, false, null, null, null, null, null, null, null, null, List(4) { null }, List(4) { false }, null, null)
    }
}
