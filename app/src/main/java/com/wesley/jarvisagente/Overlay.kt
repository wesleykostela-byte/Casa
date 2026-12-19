package com.wesley.jarvisagente

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/**
 * Camadas desenhadas por cima de tudo (overlay de acessibilidade, sem permissão extra):
 *  - bolha arrastável: toque = liga/desliga a escuta, toque longo = digitar um comando
 *  - pílula de status no topo
 *  - moldura de destaque em volta de um elemento
 */
class Overlay(private val ctx: Context, private val onTap: () -> Unit, private val onLongPress: () -> Unit) {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var bubble: BubbleView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var status: TextView? = null
    private var highlight: HighlightView? = null
    private val hideStatus = Runnable { status?.visibility = View.GONE }
    private val hideHighlight = Runnable { highlight?.clear() }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    fun show() = main.post {
        if (bubble != null) return@post
        addHighlight()
        addStatus()
        addBubble()
    }

    fun hide() = main.post {
        listOf<View?>(bubble, status, highlight).forEach { v -> v?.let { try { wm.removeView(it) } catch (_: Exception) {} } }
        bubble = null; status = null; highlight = null
    }

    // ---------- bolha ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        val size = dp(58f).toInt()
        val v = BubbleView(ctx)
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val b = wm.maximumWindowMetrics.bounds
            x = b.width() - size - dp(8f).toInt()
            y = (b.height() * 0.55f).toInt()
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false
        var longFired = false
        val longPress = Runnable { longFired = true; v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); onLongPress() }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                    moved = false; longFired = false
                    main.postDelayed(longPress, 650)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > dp(8f) || abs(dy) > dp(8f))) { moved = true; main.removeCallbacks(longPress) }
                    if (moved) {
                        lp.x = (startX + dx).toInt(); lp.y = (startY + dy).toInt()
                        try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (!moved && !longFired && e.actionMasked == MotionEvent.ACTION_UP) onTap()
                }
            }
            true
        }
        wm.addView(v, lp)
        bubble = v; bubbleLp = lp
    }

    /** idle | listening | working */
    fun setState(state: String) = main.post { bubble?.setState(state) }

    // ---------- status ----------

    private fun addStatus() {
        val tv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            val p = dp(14f).toInt(); val pv = dp(8f).toInt()
            setPadding(p, pv, p, pv)
            background = GradientDrawable().apply {
                cornerRadius = dp(22f)
                setColor(Color.argb(235, 18, 22, 32))
                setStroke(dp(1f).toInt(), Color.argb(120, 79, 195, 247))
            }
            visibility = View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(36f).toInt()
        }
        tv.maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.8f).toInt()
        wm.addView(tv, lp)
        status = tv
    }

    fun status(text: String, autoHideMs: Long = 0) = main.post {
        val s = status ?: return@post
        main.removeCallbacks(hideStatus)
        s.text = text
        s.visibility = View.VISIBLE
        if (autoHideMs > 0) main.postDelayed(hideStatus, autoHideMs)
    }

    fun hideStatus() = main.post { main.removeCallbacks(hideStatus); status?.visibility = View.GONE }

    // ---------- destaque ----------

    private fun addHighlight() {
        val v = HighlightView(ctx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wm.addView(v, lp)
        highlight = v
    }

    fun highlight(r: Rect, label: String?, ms: Long = 7000) = main.post {
        main.removeCallbacks(hideHighlight)
        highlight?.show(r, label)
        main.postDelayed(hideHighlight, ms)
    }

    fun clearHighlight() = main.post { main.removeCallbacks(hideHighlight); highlight?.clear() }

    fun tapPulse(x: Float, y: Float) = main.post { highlight?.pulse(x, y) }

    // ---------- rótulos numerados / grade ----------

    private val hideMarks = Runnable { highlight?.marks(emptyList(), false) }

    /** Desenha um número em cada retângulo (itens tocáveis) ou a grade numerada. Some sozinho depois de ms. */
    fun showMarks(list: List<Pair<Int, Rect>>, grid: Boolean, ms: Long = 60_000) = main.post {
        main.removeCallbacks(hideMarks)
        highlight?.marks(list, grid)
        if (list.isNotEmpty()) main.postDelayed(hideMarks, ms)
    }

    fun clearMarks() = main.post { main.removeCallbacks(hideMarks); highlight?.marks(emptyList(), false) }

    // ---------- views ----------

    private inner class BubbleView(c: Context) : View(c) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3f) }
        private val core = Paint(Paint.ANTI_ALIAS_FLAG)
        private var state = "idle"
        private var phase = 0f
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        }

        fun setState(s: String) {
            state = s
            if (s == "idle") anim.cancel() else if (!anim.isRunning) anim.start()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = width / 2f - dp(4f)
            val accent = when (state) {
                "listening" -> Color.rgb(239, 83, 80)
                "working" -> Color.rgb(255, 202, 40)
                else -> Color.rgb(79, 195, 247)
            }
            fill.color = Color.argb(230, 12, 18, 30)
            canvas.drawCircle(cx, cy, r, fill)
            ring.color = accent
            ring.alpha = if (state == "idle") 255 else (255 * (1f - phase)).toInt().coerceIn(60, 255)
            canvas.drawCircle(cx, cy, r - dp(1f) + (if (state == "idle") 0f else dp(3f) * phase), ring)
            core.color = accent
            canvas.drawCircle(cx, cy, r * 0.32f, core)
        }
    }

    private inner class HighlightView(c: Context) : View(c) {
        private var rect: RectF? = null
        private var label: String? = null
        private var pulseX = -1f; private var pulseY = -1f; private var pulseT = 0f
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = dp(3.5f); color = Color.rgb(255, 64, 129)
        }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL; color = Color.argb(40, 255, 64, 129)
        }
        private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 235, 59) }
        private val labelTx = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = dp(14f); isFakeBoldText = true }
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3f); color = Color.WHITE }
        private val pulseAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450
            addUpdateListener { pulseT = it.animatedValue as Float; invalidate() }
        }

        fun show(r: Rect, l: String?) {
            val loc = IntArray(2); getLocationOnScreen(loc)
            val pad = dp(6f)
            rect = RectF(r.left - loc[0] - pad, r.top - loc[1] - pad, r.right - loc[0] + pad, r.bottom - loc[1] + pad)
            label = l
            invalidate()
        }

        fun clear() { rect = null; label = null; invalidate() }

        private var marks: List<Pair<Int, RectF>> = emptyList()
        private var grid = false
        private val markBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 235, 59) }
        private val markEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = Color.argb(200, 0, 0, 0) }
        private val markTx = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = dp(13f); isFakeBoldText = true; textAlign = Paint.Align.CENTER }
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = Color.argb(150, 255, 235, 59) }
        private val gridDark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5f); color = Color.argb(110, 0, 0, 0) }
        private val gridLight = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1f); color = Color.argb(220, 255, 255, 255) }

        fun marks(list: List<Pair<Int, Rect>>, g: Boolean) {
            val loc = IntArray(2); getLocationOnScreen(loc)
            marks = list.map { (n, r) -> n to RectF((r.left - loc[0]).toFloat(), (r.top - loc[1]).toFloat(), (r.right - loc[0]).toFloat(), (r.bottom - loc[1]).toFloat()) }
            grid = g
            invalidate()
        }

        private fun drawMarks(canvas: Canvas) {
            if (marks.isEmpty()) return
            val h = dp(19f); val pad = dp(5f); val rad = dp(5f)
            val used = ArrayList<RectF>(marks.size)
            for ((n, r) in marks) {
                val t = n.toString()
                val w = markTx.measureText(t) + 2 * pad
                if (grid) {
                    canvas.drawRect(r, gridDark); canvas.drawRect(r, gridLight)
                    val b = RectF(r.centerX() - w / 2, r.centerY() - h / 2, r.centerX() + w / 2, r.centerY() + h / 2)
                    canvas.drawRoundRect(b, rad, rad, markBg); canvas.drawRoundRect(b, rad, rad, markEdge)
                    canvas.drawText(t, b.centerX(), b.bottom - h * 0.28f, markTx)
                    continue
                }
                canvas.drawRoundRect(r, dp(6f), dp(6f), boxPaint)
                // tenta cantos diferentes para os números não ficarem um em cima do outro
                val spots = listOf(r.left to r.top, r.right - w to r.top, r.left to r.bottom - h, r.right - w to r.bottom - h, r.centerX() - w / 2 to r.centerY() - h / 2)
                var b: RectF? = null
                for ((x, y) in spots) {
                    val cx = x.coerceIn(0f, (width - w).coerceAtLeast(0f)); val cy = y.coerceIn(0f, (height - h).coerceAtLeast(0f))
                    val c = RectF(cx, cy, cx + w, cy + h)
                    if (used.none { RectF.intersects(it, c) }) { b = c; break }
                }
                val box = b ?: RectF(r.left, r.top, r.left + w, r.top + h)
                used.add(box)
                canvas.drawRoundRect(box, rad, rad, markBg); canvas.drawRoundRect(box, rad, rad, markEdge)
                canvas.drawText(t, box.centerX(), box.bottom - h * 0.28f, markTx)
            }
        }

        fun pulse(x: Float, y: Float) {
            val loc = IntArray(2); getLocationOnScreen(loc)
            pulseX = x - loc[0]; pulseY = y - loc[1]
            pulseAnim.cancel(); pulseAnim.start()
        }

        override fun onDraw(canvas: Canvas) {
            drawMarks(canvas)
            rect?.let { r ->
                val rad = dp(14f)
                canvas.drawRoundRect(r, rad, rad, glow)
                canvas.drawRoundRect(r, rad, rad, stroke)
                label?.takeIf { it.isNotBlank() }?.let { t ->
                    val tw = labelTx.measureText(t)
                    val h = dp(26f); val p = dp(10f)
                    var top = r.top - h - dp(6f)
                    if (top < dp(30f)) top = r.bottom + dp(6f)
                    val left = r.left.coerceIn(dp(6f), (width - tw - 2 * p - dp(6f)).coerceAtLeast(dp(6f)))
                    canvas.drawRoundRect(RectF(left, top, left + tw + 2 * p, top + h), dp(8f), dp(8f), labelBg)
                    canvas.drawText(t, left + p, top + h * 0.7f, labelTx)
                }
            }
            if (pulseX >= 0 && pulseAnim.isRunning) {
                pulsePaint.alpha = (255 * (1f - pulseT)).toInt()
                canvas.drawCircle(pulseX, pulseY, dp(10f) + dp(26f) * pulseT, pulsePaint)
            }
        }
    }
}
