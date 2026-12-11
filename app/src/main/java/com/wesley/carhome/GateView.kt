package com.wesley.carhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs

/**
 * O portão de correr visto de frente: dois pilares, o vão e, à direita, o trecho de muro por onde a
 * folha corre. A folha fica onde os sensores dizem (fechado, aberto, no meio) e anda quando o portão
 * está abrindo ou fechando. Âmbar = aberto ou andando; claro = fechado; apagado = sem leitura.
 */
class GateView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    /** 0 = fechado, 1 = aberto. */
    private var position = 0f
    private var leafColor = ctx.getColor(R.color.text)
    private var anim: ValueAnimator? = null

    private val claro = ctx.getColor(R.color.text)
    private val ambar = ctx.getColor(R.color.ambar)
    private val apagado = 0xFF3A5275.toInt()
    private val pilar = ctx.getColor(R.color.pilar)
    private val muro = ctx.getColor(R.color.muro)
    private val chao = ctx.getColor(R.color.contorno)
    private val fundo = ctx.getColor(R.color.bg)

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    fun show(state: GateInfo.State) {
        val (target, color, ms) = when (state) {
            GateInfo.State.CLOSED -> Triple(0f, claro, 700L)
            GateInfo.State.OPEN -> Triple(1f, ambar, 700L)
            GateInfo.State.OPENING -> Triple(0.85f, ambar, 15_000L)
            GateInfo.State.CLOSING -> Triple(0.15f, ambar, 15_000L)
            GateInfo.State.PARTLY -> Triple(0.5f, ambar, 700L)
            else -> Triple(0f, apagado, 0L)
        }
        leafColor = color
        anim?.cancel()
        anim = null
        val distance = abs(target - position)
        if (ms == 0L || distance < 0.01f || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            position = target
            invalidate()
            return
        }
        anim = ValueAnimator.ofFloat(position, target).apply {
            duration = (ms * distance).toLong().coerceAtLeast(250L)
            interpolator = if (ms > 1000L) LinearInterpolator() else DecelerateInterpolator()
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize((w * 140f / 400f).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0) return
        val k = width / 400f
        canvas.save()
        canvas.scale(k, k)

        // muro à direita do vão
        p.style = Paint.Style.FILL
        p.color = muro
        r.set(226f, 40f, 396f, 124f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        // chão
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 3f
        p.color = chao
        canvas.drawLine(4f, 124f, 396f, 124f, p)

        // folha do portão
        canvas.save()
        canvas.translate(position * 180f, 0f)
        r.set(34f, 32f, 210f, 116f)
        p.style = Paint.Style.FILL
        p.color = fundo
        p.alpha = 140
        canvas.drawRoundRect(r, 4f, 4f, p)
        p.style = Paint.Style.STROKE
        p.color = leafColor
        p.strokeWidth = 3f
        canvas.drawRoundRect(r, 4f, 4f, p)
        canvas.drawLine(34f, 74f, 210f, 74f, p)
        p.strokeWidth = 2.4f
        var x = 50f
        while (x < 210f) {
            canvas.drawLine(x, 38f, x, 110f, p)
            x += 16f
        }
        canvas.restore()

        // pilares por cima: a folha passa por trás do pilar da direita
        p.style = Paint.Style.FILL
        p.color = pilar
        r.set(16f, 18f, 32f, 124f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        r.set(210f, 18f, 226f, 124f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        canvas.restore()
    }
}
