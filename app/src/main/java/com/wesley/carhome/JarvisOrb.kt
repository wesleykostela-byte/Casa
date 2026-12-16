package com.wesley.carhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A bolinha do Jarvis (v100, o Mark 100: "conversa contínua, como no vídeo, a bolinha animada"). Uma esfera de luz
 * ciano que mostra em que pé a conversa está:
 * - ouvindo: cresce e solta ondas com o volume da sua voz;
 * - pensando: um cometa dá voltas num anel inclinado em volta dela;
 * - falando: pulsa num ritmo de fala, com ondas mais suaves;
 * - parada: respira devagar.
 * Desenho próprio (esfera, anel e ondas), nas cores do app. O mesmo desenho ([OrbArt]) acende na abertura do carro.
 */
class OrbArt(ctx: Context) {
    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    private val ciano = ctx.getColor(R.color.ciano)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val clip = Path()
    private val oval = RectF()

    // gradientes no raio 1, centrados em 0,0: o desenho escala a tela (nada é criado a cada quadro)
    private val body = RadialGradient(
        -0.32f, -0.38f, 1.45f,
        intArrayOf(0xFFF2FFFF.toInt(), 0xFF9BF0F8.toInt(), ciano, 0xFF1785B0.toInt(), 0xFF0A2F4C.toInt()),
        floatArrayOf(0f, 0.16f, 0.42f, 0.78f, 1f), Shader.TileMode.CLAMP,
    )
    private val halo = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(withAlpha(ciano, 0.55f), withAlpha(ciano, 0.20f), Color.TRANSPARENT),
        floatArrayOf(0.50f, 0.72f, 1f), Shader.TileMode.CLAMP,
    )
    private val gloss = RadialGradient(
        0f, 0f, 1f,
        intArrayOf(0x66FFFFFF, 0x00FFFFFF),
        floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
    )

    init {
        bodyPaint.shader = body
        haloPaint.shader = halo
        glossPaint.shader = gloss
    }

    /**
     * Desenha a bolinha com centro em ([cx], [cy]) e raio [r]. [energy] (0 a 1) = o volume de quem fala (você ou o
     * Jarvis); [t] = segundos (para o movimento); [grow] (0 a 1) = o tamanho na abertura (1 = normal).
     */
    fun draw(c: Canvas, cx: Float, cy: Float, r: Float, mode: Mode, energy: Float, t: Float, grow: Float = 1f) {
        if (r <= 0f || grow <= 0f) return
        val e = energy.coerceIn(0f, 1f)
        // o tamanho da esfera: ouvindo cresce com a voz; falando pulsa; parada respira
        val pulse = when (mode) {
            Mode.LISTENING -> 1f + 0.10f * e
            Mode.SPEAKING -> 1f + 0.07f * e
            Mode.THINKING -> 1f + 0.015f * sin(t * 2.2f)
            Mode.IDLE -> 1f + 0.02f * sin(t * 1.4f)
        }
        val rr = r * pulse * grow

        // o brilho em volta
        val haloR = rr * (1.5f + 0.35f * e)
        haloPaint.alpha = (255 * (0.55f + 0.45f * max(e, if (mode == Mode.THINKING) 0.35f else 0.15f))).toInt().coerceIn(0, 255)
        c.save()
        c.translate(cx, cy)
        c.scale(haloR, haloR)
        c.drawCircle(0f, 0f, 1f, haloPaint)
        c.restore()

        // as ondas: ouvindo (rápidas, fortes com a voz) e falando (lentas)
        if (mode == Mode.LISTENING || mode == Mode.SPEAKING) {
            val speed = if (mode == Mode.LISTENING) 0.9f else 0.55f
            val strength = if (mode == Mode.LISTENING) 0.25f + 0.75f * e else 0.35f + 0.5f * e
            for (k in 0 until 3) {
                val phase = ((t * speed + k / 3f) % 1f)
                val wr = rr * (1.04f + 0.62f * phase)
                ring.color = ciano
                ring.alpha = (200 * (1f - phase) * strength).toInt().coerceIn(0, 255)
                ring.strokeWidth = rr * 0.035f * (1f - phase * 0.6f)
                c.drawCircle(cx, cy, wr, ring)
            }
        }

        // a esfera
        c.save()
        c.translate(cx, cy)
        c.scale(rr, rr)
        c.drawCircle(0f, 0f, 1f, bodyPaint)
        // o "líquido" dentro: dois reflexos que giram devagar (mais rápido pensando)
        clip.reset()
        clip.addCircle(0f, 0f, 1f, Path.Direction.CW)
        c.clipPath(clip)
        val spin = t * (if (mode == Mode.THINKING) 1.6f else 0.6f)
        for (k in 0 until 2) {
            val a = spin + k * PI.toFloat()
            val gx = 0.42f * kotlin.math.cos(a)
            val gy = 0.30f * sin(a) + 0.05f
            c.save()
            c.translate(gx, gy)
            c.scale(0.55f, 0.38f)
            glossPaint.alpha = (if (k == 0) 200 else 120)
            c.drawCircle(0f, 0f, 1f, glossPaint)
            c.restore()
        }
        c.restore()

        // a borda iluminada
        ring.color = ciano
        ring.alpha = 170
        ring.strokeWidth = rr * 0.03f
        c.drawCircle(cx, cy, rr, ring)

        // pensando: o anel inclinado e o cometa que corre nele
        if (mode == Mode.THINKING) {
            c.save()
            c.rotate(-18f, cx, cy)
            oval.set(cx - rr * 1.42f, cy - rr * 0.46f, cx + rr * 1.42f, cy + rr * 0.46f)
            ring.alpha = 70
            ring.strokeWidth = rr * 0.025f
            c.drawOval(oval, ring)
            val head = (t * 300f) % 360f
            for (k in 0 until 10) {
                ring.alpha = (230 * (1f - k / 10f)).toInt()
                ring.strokeWidth = rr * (0.075f - k * 0.005f)
                c.drawArc(oval, head - k * 7f, 6f, false, ring)
            }
            c.restore()
        }
    }

    companion object {
        fun withAlpha(color: Int, a: Float): Int = (color and 0x00FFFFFF) or ((a * 255).toInt().coerceIn(0, 255) shl 24)
    }
}

/** A bolinha como uma tela própria (a janelinha de voz usa esta). Anima sozinha enquanto não está parada. */
class JarvisOrbView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = OrbArt(ctx)

    var mode: OrbArt.Mode = OrbArt.Mode.IDLE
        set(v) {
            if (field == v) return
            field = v
            target = 0f
            invalidate()
        }

    private var level = 0f
    private var target = 0f

    /** O volume do microfone, como o reconhecedor de voz informa (mais ou menos de -2 a 10 dB). */
    fun setLevel(rmsDb: Float) {
        target = max(target, ((rmsDb + 2f) / 12f).coerceIn(0f, 1f))
    }

    /** Para os testes: desenha num instante fixo, com a energia dada. */
    internal var frozen: Pair<Float, Float>? = null

    private fun animating() = frozen == null && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()

    override fun onDraw(c: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val f = frozen
        val t = f?.first ?: (SystemClock.uptimeMillis() / 1000f)
        val energy = f?.second ?: when (mode) {
            OrbArt.Mode.LISTENING -> {
                level += (target - level) * 0.3f
                target *= 0.9f
                level
            }
            // a voz do carro não informa o volume: um ritmo de fala (sílabas de ~0,2 s, frases de ~2 s)
            OrbArt.Mode.SPEAKING -> speech(t)
            else -> 0f
        }
        art.draw(c, width / 2f, height / 2f, size * 0.30f, mode, energy, t)
        if (animating() && mode != OrbArt.Mode.IDLE) postInvalidateOnAnimation()
        else if (animating()) postInvalidateDelayed(50)
    }

    companion object {
        /** Um "volume" de fala inventado, só para o movimento: sílabas e pausas, entre 0,15 e 0,95. */
        internal fun speech(t: Float): Float {
            val syl = 0.5f + 0.5f * sin(t * 13f) * sin(t * 5.3f + 1f)
            val phrase = 0.55f + 0.45f * sin(t * 1.7f)
            return (0.15f + 0.8f * syl * phrase).coerceIn(0f, 1f)
        }
    }
}
