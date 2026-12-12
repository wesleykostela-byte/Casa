package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.abs

/**
 * O desenho da janelinha do carro: em cima, a pressão dos quatro pneus em volta de um carrinho visto de cima; embaixo,
 * o motor a combustão, laranja quando está ligado e cinza quando está desligado (como o painel do King pinta o motor).
 */
class CarBubbleView(ctx: Context) : View(ctx) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var tyres: List<Int?> = List(4) { null }
    private var alerts: List<Boolean> = List(4) { false }
    private var engine: Boolean? = null

    /** [tyres] em kPa (como o carro manda; aparece em psi), [alerts] por pneu, [engine] null = sem leitura. */
    fun show(tyres: List<Int?>, alerts: List<Boolean>, engine: Boolean?) {
        if (tyres == this.tyres && alerts == this.alerts && engine == this.engine) return
        this.tyres = tyres
        this.alerts = alerts
        this.engine = engine
        invalidate()
    }

    private fun font(id: Int): Typeface? = try { context.resources.getFont(id) } catch (e: Exception) { null }

    private val textColor = ctx.getColor(R.color.text)
    private val muted = ctx.getColor(R.color.muted)
    private val ambar = ctx.getColor(R.color.ambar)

    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0152538.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = ctx.getColor(R.color.contorno)
    }
    private val car = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = 0xFF4A6386.toInt()
    }
    private val wheel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF4A6386.toInt() }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(27f)
        typeface = font(R.font.fira_sans_medium)
        textAlign = Paint.Align.CENTER
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        typeface = font(R.font.fira_sans_regular)
        textAlign = Paint.Align.CENTER
        color = muted
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(15f)
        typeface = font(R.font.fira_sans_medium)
        textAlign = Paint.Align.LEFT
    }
    private val enginePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(WIDTH_DP).toInt(), dp(HEIGHT_DP).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = dp(18f)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, panel)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, border)

        // carrinho visto de cima, com as quatro rodas
        val cx = w / 2
        val top = dp(16f)
        val bodyW = dp(38f)
        val bodyH = dp(86f)
        val body = RectF(cx - bodyW / 2, top, cx + bodyW / 2, top + bodyH)
        val frontAxle = top + dp(20f)
        val rearAxle = top + bodyH - dp(20f)
        for (y in listOf(frontAxle, rearAxle)) {
            c.drawRoundRect(body.left - dp(4f), y - dp(8f), body.left + dp(1f), y + dp(8f), dp(2f), dp(2f), wheel)
            c.drawRoundRect(body.right - dp(1f), y - dp(8f), body.right + dp(4f), y + dp(8f), dp(2f), dp(2f), wheel)
        }
        c.drawRoundRect(body, dp(13f), dp(13f), car)
        // para-brisa e vidro de trás
        c.drawLine(body.left + dp(6f), top + dp(27f), body.right - dp(6f), top + dp(27f), car)
        c.drawLine(body.left + dp(7f), body.bottom - dp(17f), body.right - dp(7f), body.bottom - dp(17f), car)

        // pressões, na altura de cada roda
        val leftX = (body.left - dp(4f)) / 2
        val rightX = (body.right + dp(4f) + w) / 2
        for (i in 0..3) {
            val x = if (i % 2 == 0) leftX else rightX
            val y = if (i < 2) frontAxle else rearAxle
            number.color = if (alerts.getOrElse(i) { false }) ambar else textColor
            val text = tyres.getOrNull(i)?.let { CarState.psi(it).toString() } ?: "--"
            c.drawText(text, x, y + number.textSize * 0.35f, number)
        }
        c.drawText("psi", cx, body.bottom + dp(15f), unit)

        // linha e o motor
        val divY = body.bottom + dp(25f)
        c.drawLine(dp(16f), divY, w - dp(16f), divY, border)
        val rowY = divY + (h - divY) / 2
        val iconW = dp(36f)
        val iconH = dp(24f)
        val word = when (engine) {
            true -> "ligado"
            false -> "desligado"
            null -> "sem leitura"
        }
        val color = if (engine == true) ENGINE_ON else ENGINE_OFF
        label.color = if (engine == true) ENGINE_ON else muted
        val gap = dp(8f)
        val startX = (w - (iconW + gap + label.measureText(word))) / 2
        drawEngine(c, RectF(startX, rowY - iconH / 2, startX + iconW, rowY + iconH / 2), color, filled = engine != null)
        c.drawText(word, startX + iconW + gap, rowY + label.textSize * 0.35f, label)
    }

    /** Um motor genérico (bloco, coletor em cima, correia à esquerda, escape à direita), numa grade de 24 x 16. */
    private fun drawEngine(c: Canvas, box: RectF, color: Int, filled: Boolean) {
        val sx = box.width() / 24f
        val sy = box.height() / 16f
        fun rect(l: Float, t: Float, r: Float, b: Float) = Path().apply {
            addRoundRect(box.left + l * sx, box.top + t * sy, box.left + r * sx, box.top + b * sy, sx * 0.6f, sy * 0.6f, Path.Direction.CW)
        }
        val shape = rect(6f, 5f, 19f, 15f)
        listOf(
            rect(9f, 2.2f, 16f, 5.5f), // coletor
            rect(11f, 0.5f, 14f, 2.6f), // tampa
            rect(2.5f, 7f, 6.5f, 12f), // correia
            rect(0.5f, 5.5f, 2.8f, 13.5f),
            rect(18.5f, 7f, 21.5f, 10f), // escape
            rect(21f, 5.5f, 23.5f, 12.5f),
        ).forEach { shape.op(it, Path.Op.UNION) }
        enginePaint.color = color
        enginePaint.style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
        enginePaint.strokeWidth = dp(1.5f)
        c.drawPath(shape, enginePaint)
    }

    companion object {
        const val WIDTH_DP = 168f
        const val HEIGHT_DP = 196f
        /** Laranja do motor ligado (o painel do King também pinta de laranja). */
        const val ENGINE_ON = 0xFFFF8A3D.toInt()
        const val ENGINE_OFF = 0xFF5D6F87.toInt()
    }
}

/**
 * A janelinha do carro por cima de qualquer tela, como os avisos de radar: pneus e motor, com o carro ligado.
 * Pedido do Wesley (12/12). Dá para arrastar, e o lugar fica guardado. Na tela do próprio Jarvis ela some (os pneus
 * já estão no painel). Lê o que o vigia do carro já leu ([CarLink.full] e [CarLink.quick]), sem perguntar ao carro.
 */
object CarBubble {
    private val main = Handler(Looper.getMainLooper())
    private var view: CarBubbleView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private var carOn = false

    /** A janelinha está aberta (o vigia do carro lê a cada 2 s, para o motor mudar de cor logo). */
    @Volatile var showing = false
        private set

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 2_000L)
        }
    }

    /** O carro está ligado ou não (o vigia do carro avisa a cada leitura). */
    fun car(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        main.post {
            carOn = on
            apply(app)
        }
    }

    /** Abre ou fecha conforme o carro e a opção em Configurações. Chame na thread da tela. */
    fun apply(ctx: Context) {
        val app = ctx.applicationContext
        val want = carOn && Config(app).carBubble && Settings.canDrawOverlays(app)
        if (want) open(app) else close()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun open(app: Context) {
        if (view != null) return
        val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = CarBubbleView(app)
        val dm = app.resources.displayMetrics
        val bw = (CarBubbleView.WIDTH_DP * dm.density).toInt()
        val bh = (CarBubbleView.HEIGHT_DP * dm.density).toInt()
        val cfg = Config(app)
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // o lugar de sempre: na direita, no meio da altura
            x = cfg.carBubbleX.takeIf { it >= 0 } ?: (dm.widthPixels - bw - (16 * dm.density).toInt())
            y = cfg.carBubbleY.takeIf { it >= 0 } ?: ((dm.heightPixels - bh) / 2)
            x = x.coerceIn(0, maxOf(0, dm.widthPixels - bw))
            y = y.coerceIn(0, maxOf(0, dm.heightPixels - bh))
        }
        // arrastar: o lugar fica guardado
        v.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            override fun onTouch(view: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        startX = p.x
                        startY = p.y
                        moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        val dy = e.rawY - downY
                        if (!moved && abs(dx) + abs(dy) > 8 * dm.density) moved = true
                        if (moved) {
                            p.x = (startX + dx.toInt()).coerceIn(0, maxOf(0, dm.widthPixels - bw))
                            p.y = (startY + dy.toInt()).coerceIn(0, maxOf(0, dm.heightPixels - bh))
                            try { manager.updateViewLayout(view, p) } catch (x: Exception) { }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moved) {
                        cfg.carBubbleX = p.x
                        cfg.carBubbleY = p.y
                    }
                }
                return true
            }
        })
        try {
            manager.addView(v, p)
        } catch (e: Exception) {
            Registro.w("carro", "janelinha do carro não abriu: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        view = v
        params = p
        wm = manager
        showing = true
        refresh()
        main.removeCallbacks(tick)
        main.postDelayed(tick, 2_000L)
        Registro.i("carro", "janelinha do carro aberta (pneus e motor)")
    }

    private fun close() {
        main.removeCallbacks(tick)
        val v = view ?: return
        try { wm?.removeView(v) } catch (e: Exception) { }
        view = null
        params = null
        showing = false
    }

    private fun refresh() {
        val v = view ?: return
        // na tela do Jarvis os pneus já aparecem no painel
        v.visibility = if (KeepAlive.screenVisible) View.GONE else View.VISIBLE
        val full = CarLink.full
        val quick = CarLink.quick
        val tyres = full?.tyres ?: List(4) { null }
        val alerts = (0..3).map { full?.tyreAlert(it) == true }
        // o motor muda a toda hora no modo HEV: vale a leitura mais nova que trouxe a rotação
        val engine = listOfNotNull(quick, full).filter { it.engineRpm != null }.maxByOrNull { it.at }?.engineOn
        v.show(tyres, alerts, engine)
    }
}
