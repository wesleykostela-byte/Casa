package com.wesley.carhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * O botão de falar da tela principal: um anel com a onda de voz (o mesmo desenho do ícone do app).
 * Parado; ouvindo (as barras seguem o volume da sua voz); pensando (um arco corre pelo anel de fora);
 * ou falando (as barras ondulam). Com as animações do sistema desligadas, fica parado.
 */
class OrbView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    var mode: Mode = Mode.IDLE
        set(v) {
            if (field == v) return
            field = v
            level = 0f
            target = 0f
            invalidate()
        }

    private var level = 0f
    private var target = 0f

    /** Volume do microfone, como o reconhecedor de voz informa (mais ou menos de -2 a 10 dB). */
    fun setLevel(rmsDb: Float) {
        target = ((rmsDb + 2f) / 12f).coerceIn(0f, 1f)
    }

    private val ciano = ctx.getColor(R.color.ciano)
    private val contorno = ctx.getColor(R.color.contorno)
    private val painel = ctx.getColor(R.color.panel)

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arc = RectF()

    // desenho em unidades de 1/210 do tamanho (como no ícone): meia altura e posição de cada barra
    private val half = floatArrayOf(10f, 25f, 37f, 25f, 10f)
    private val xs = floatArrayOf(-40f, -20f, 0f, 20f, 40f)

    init {
        isClickable = true
        isFocusable = true
    }

    private fun animating() = mode != Mode.IDLE && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val u = size / 210f
        val cx = width / 2f
        val cy = height / 2f
        val t = SystemClock.uptimeMillis() / 1000f
        val dim = if (mode == Mode.THINKING) 150 else 255

        ring.color = contorno
        ring.strokeWidth = 2f * u
        canvas.drawCircle(cx, cy, 100f * u, ring)

        disc.color = painel
        canvas.drawCircle(cx, cy, 84f * u, disc)
        ring.color = ciano
        ring.alpha = dim
        ring.strokeWidth = (if (mode == Mode.LISTENING) 6.5f else 5f) * u
        canvas.drawCircle(cx, cy, 84f * u, ring)

        if (mode == Mode.THINKING) {
            ring.alpha = 255
            ring.strokeWidth = 3.5f * u
            arc.set(cx - 100f * u, cy - 100f * u, cx + 100f * u, cy + 100f * u)
            val start = if (animating()) (t * 260f) % 360f else -90f
            canvas.drawArc(arc, start, 70f, false, ring)
        }

        level += (target - level) * 0.35f
        target *= 0.92f
        bar.color = ciano
        bar.alpha = dim
        bar.strokeWidth = 9f * u
        for (i in 0 until 5) {
            val k = when (mode) {
                Mode.LISTENING -> 0.55f + level * (0.8f + 0.25f * sin(t * 9f + i * 1.7f))
                Mode.SPEAKING -> if (animating()) 0.75f + 0.35f * sin(t * 7.5f + i * 1.1f) else 1f
                else -> 1f
            }
            val h = (half[i] * k).coerceIn(4f, 46f) * u
            val x = cx + xs[i] * u
            canvas.drawLine(x, cy - h, x, cy + h, bar)
        }
        if (animating()) postInvalidateOnAnimation()
    }
}
