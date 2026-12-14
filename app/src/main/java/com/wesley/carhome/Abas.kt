package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * As abas da tela principal (v71), trocadas só à mão: na cidade passa de 60 km/h, então nada troca sozinho. A ordem
 * foi pedida pelo Wesley (12/12): Jarvis, Estrada, Viagem, e depois as outras.
 */
object Abas {
    const val JARVIS = 0
    const val ESTRADA = 1
    const val VIAGEM = 2
    const val ULTIMA_HORA = 3
    const val PNEUS = 4
    const val PORTAO = 5
    val LABELS = listOf("Jarvis", "Estrada", "Viagem", "Última hora", "Pneus", "Portão")

    /** A aba aberta, guardada enquanto o app está aberto (girar a central recria a tela). */
    @Volatile var current = JARVIS
}

/** Cores, letras e cartões das abas desenhadas (Estrada, Viagem...), no mesmo estilo da tela principal. */
internal class TelaArt(private val ctx: Context) {
    val density = ctx.resources.displayMetrics.density
    fun dp(v: Float) = v * density

    private fun font(id: Int): Typeface? = try { ctx.resources.getFont(id) } catch (e: Exception) { null }
    val light = font(R.font.fira_sans_light)
    val regular = font(R.font.fira_sans_regular)
    val medium = font(R.font.fira_sans_medium)
    val semibold = font(R.font.fira_sans_semibold)

    val bg = ctx.getColor(R.color.bg)
    val panel = ctx.getColor(R.color.panel)
    val text = ctx.getColor(R.color.text)
    val muted = ctx.getColor(R.color.muted)
    val line = ctx.getColor(R.color.contorno)
    val ciano = ctx.getColor(R.color.ciano)
    val ambar = ctx.getColor(R.color.ambar)
    val green = GREEN
    val orange = CarArt.ENGINE_ON
    val dim = DIM

    private val cardFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    /** v85: as medidas da letra da plaquinha, reaproveitadas a cada desenho (o pop-up redesenha a cada 2 s). */
    private val signMetrics = Paint.FontMetrics()

    /** Um cartão: fundo do painel, cantos arredondados e contorno. */
    fun card(c: Canvas, r: RectF, edge: Int = line, background: Int = panel) {
        val rad = dp(14f)
        cardFill.color = background
        c.drawRoundRect(r, rad, rad, cardFill)
        cardEdge.color = edge
        cardEdge.strokeWidth = dp(1f)
        val h = cardEdge.strokeWidth / 2
        c.drawRoundRect(r.left + h, r.top + h, r.right - h, r.bottom - h, rad, rad, cardEdge)
    }

    /**
     * Escreve [s] com a base em [y] e diminui a letra até caber em [maxW] (0 = sem limite). Devolve a largura escrita.
     */
    fun text(
        c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int, face: Typeface?,
        align: Paint.Align = Paint.Align.LEFT, maxW: Float = 0f,
    ): Float {
        fit(s, size, face, maxW)
        paint.textAlign = align
        paint.color = color
        c.drawText(s, x, y, paint)
        return paint.measureText(s)
    }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /**
     * A plaquinha de velocidade máxima (v79), como a da estrada: disco branco, aro vermelho e o número preto. Passando do
     * limite ([over]), fica toda vermelha com o número branco.
     */
    fun speedSign(c: Canvas, cx: Float, cy: Float, radius: Float, kmh: Int, over: Boolean) {
        fill.color = if (over) SIGN_RED else SIGN_WHITE
        c.drawCircle(cx, cy, radius, fill)
        if (!over) {
            ring.color = SIGN_RED
            ring.strokeWidth = radius * 0.2f
            c.drawCircle(cx, cy, radius - ring.strokeWidth / 2, ring)
        }
        val s = kmh.toString()
        fit(s, radius * (if (s.length >= 3) 0.86f else 1.06f), semibold, radius * (if (over) 1.5f else 1.24f))
        paint.textAlign = Paint.Align.CENTER
        paint.color = if (over) SIGN_WHITE else SIGN_INK
        val fm = signMetrics
        paint.getFontMetrics(fm)
        c.drawText(s, cx, cy - (fm.ascent + fm.descent) / 2, paint)
    }

    /** Prepara [paint] com a letra e o maior tamanho até [size] em que [s] cabe em [maxW]. */
    fun fit(s: String, size: Float, face: Typeface?, maxW: Float): Float {
        paint.typeface = face
        paint.textSize = size
        if (maxW > 0f) {
            var sz = size
            while (paint.measureText(s) > maxW && sz > dp(8f)) {
                sz *= 0.94f
                paint.textSize = sz
            }
        }
        return paint.textSize
    }

    companion object {
        /** Verde do "dá para chegar" (sobra de autonomia). */
        const val GREEN = 0xFF3CC48C.toInt()
        /** Número apagado (leitura parada). */
        const val DIM = 0xFF5D6F87.toInt()

        /** A plaquinha de velocidade (v79): o vermelho do aro, o branco do disco e o preto do número. */
        const val SIGN_RED = 0xFFD32F2F.toInt()
        const val SIGN_WHITE = 0xFFFFFFFF.toInt()
        const val SIGN_INK = 0xFF000000.toInt()

        /** A velocidade acima do limite, no fundo escuro (mais clara que o vermelho da plaquinha, para ler bem). */
        const val OVER_TEXT = 0xFFFF5A52.toInt()
    }
}

/** A barra das abas: o nome de cada uma, a aberta em branco com um traço ciano embaixo. */
class TabsView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    var labels: List<String> = Abas.LABELS
        set(v) { field = v; invalidate() }
    var selected = 0
        private set
    var onSelect: ((Int) -> Unit)? = null
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true
        contentDescription = "Abas: " + labels.joinToString()
    }

    fun select(i: Int) {
        if (i == selected) return
        selected = i
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val n = labels.size
        if (n == 0) return
        val w = width.toFloat() / n
        val h = height.toFloat()
        for (i in 0 until n) {
            val on = i == selected
            val cx = w * i + w / 2
            if (on) {
                bar.color = art.ciano
                val inset = (w * 0.2f).coerceAtMost(art.dp(40f))
                c.drawRoundRect(w * i + inset, h - art.dp(4f), w * (i + 1) - inset, h, art.dp(2f), art.dp(2f), bar)
            }
            art.text(
                c, labels[i], cx, h / 2 + art.dp(6.5f), art.dp(19f), if (on) art.text else art.muted,
                if (on) art.semibold else art.medium, Paint.Align.CENTER, w - art.dp(12f),
            )
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP && labels.isNotEmpty()) {
            val i = (e.x / (width.toFloat() / labels.size)).toInt().coerceIn(0, labels.size - 1)
            performClick()
            if (i != selected) {
                selected = i
                invalidate()
                onSelect?.invoke(i)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
