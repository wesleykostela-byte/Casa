package com.wesley.carhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * O portão visto de frente, em dois desenhos (Configurações > Portão > tipo):
 * - **de correr:** dois pilares, o vão e, à direita, o trecho de muro por onde a folha corre;
 * - **basculante:** a folha única sobe inclinando, sempre dentro do vão (a parte de cima vai para dentro e fica mais
 *   estreita; aberta, sobra uma faixa fina embaixo da viga).
 * A folha fica onde os sensores dizem (fechado, aberto, no meio) e anda quando o portão está abrindo ou fechando.
 * Âmbar = aberto ou andando; claro = fechado; apagado = sem leitura.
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
    private val painel = ctx.getColor(R.color.panel)
    private val dentro = 0xFF07101C.toInt()

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val path = Path()

    /** true = portão basculante (sobe inclinando); false = de correr. */
    var basculante = false
        set(v) {
            if (field != v) { field = v; invalidate() }
        }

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
        if (width == 0 || height == 0) return
        // cabe na largura e na altura que sobrarem (v73: deitada, com a barra das abas, a coluna do portão ficou mais
        // baixa e o desenho empurrava o "Liberar de longe" para fora da tela); fica no alto e centrado
        val k = minOf(width / 400f, height / 140f)
        canvas.save()
        canvas.translate((width - 400f * k) / 2f, 0f)
        canvas.scale(k, k)
        if (basculante) {
            drawBasculante(canvas)
            canvas.restore()
            return
        }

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

    /**
     * Basculante (o mesmo desenho do GIF aprovado em 11/12): vão no meio, viga e pilares por cima; a folha inclina
     * conforme [position] (0 = fechada, em pé; 1 = aberta, deitada embaixo da viga) e nunca passa dos pilares.
     */
    private fun drawBasculante(canvas: Canvas) {
        p.style = Paint.Style.FILL
        // muro em cima e o vão (a garagem por dentro, escura)
        p.color = muro
        r.set(60f, 8f, 340f, 18f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        p.color = dentro
        canvas.drawRect(112f, 34f, 288f, 124f, p)

        // folha: embaixo, a largura toda do vão; em cima, mais estreita conforme deita
        val theta = position * Math.PI.toFloat() / 2f
        val full = 121f - 35f
        val h = max(full * cos(theta), 4f)
        val cx = 200f
        val halfBot = (288f - 112f - 4f) / 2f
        val halfTop = halfBot * (1f - 0.14f * sin(theta))
        val yTop = 35f
        val yBot = yTop + h
        path.reset()
        path.moveTo(cx - halfTop, yTop)
        path.lineTo(cx + halfTop, yTop)
        path.lineTo(cx + halfBot, yBot)
        path.lineTo(cx - halfBot, yBot)
        path.close()
        val shade = 1f - 0.35f * sin(theta)
        p.color = Color.rgb(
            (Color.red(painel) * shade).toInt(), (Color.green(painel) * shade).toInt(), (Color.blue(painel) * shade).toInt(),
        )
        canvas.drawPath(path, p)
        p.style = Paint.Style.STROKE
        p.strokeJoin = Paint.Join.ROUND
        p.strokeCap = Paint.Cap.ROUND
        p.color = leafColor
        p.strokeWidth = 3f
        canvas.drawPath(path, p)
        if (h > 10f) {
            val midY = yTop + h / 2f
            val midHalf = (halfTop + halfBot) / 2f
            canvas.drawLine(cx - midHalf, midY, cx + midHalf, midY, p)
            p.strokeWidth = 2.4f
            val pad = minOf(6f, h * 0.08f)
            for (i in 1 until 10) {
                val f = i / 10f
                val xt = cx - halfTop + 2f * halfTop * f
                val xb = cx - halfBot + 2f * halfBot * f
                canvas.drawLine(xt + (xb - xt) * (pad / h), yTop + pad, xb - (xb - xt) * (pad / h), yBot - pad, p)
            }
        }

        // pilares, viga e chão por cima: a folha some por trás da viga
        p.style = Paint.Style.FILL
        p.color = pilar
        r.set(96f, 18f, 112f, 124f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        r.set(288f, 18f, 304f, 124f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        r.set(96f, 18f, 304f, 34f)
        canvas.drawRoundRect(r, 3f, 3f, p)
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 3f
        p.color = chao
        canvas.drawLine(56f, 124f, 344f, 124f, p)
    }
}
