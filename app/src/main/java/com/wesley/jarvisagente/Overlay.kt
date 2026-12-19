package com.wesley.jarvisagente

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Camadas desenhadas por cima de tudo (overlay de acessibilidade, sem permissão extra):
 *  - bolha arrastável: toque = liga/desliga a escuta, toque longo = digitar um comando
 *  - pílula de status no topo (até 5 linhas para respostas faladas)
 *  - moldura de destaque, pulso de toque, rótulos numerados e grade
 *  - pílula de confirmação com botões "Sim"/"Não" e contagem regressiva (confirm/clearConfirm)
 *  - opcional: aviso de que o USUÁRIO tocou na tela (watchUserTouches), para "assumir o controle"
 *
 * Também é o GestureGuard das Actions (toque injetado nunca cai na bolha nem no "Sim") e o CaptureGuard do
 * ScreenReader (some da captura que vai para o modelo). Todas as funções públicas podem ser chamadas de qualquer
 * thread; as views só são mexidas na thread principal.
 */
class Overlay(private val ctx: Context, private val onTap: () -> Unit, private val onLongPress: () -> Unit) :
    Actions.GestureGuard, ScreenReader.CaptureGuard {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private var bubble: BubbleView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    /** Posição relativa da bolha (0..1 da área livre), para ela continuar no mesmo canto depois de girar a tela. */
    private var bubbleRelX = -1f          // < 0 = ainda não posicionada
    private var bubbleRelY = 0.55f
    private var status: TextView? = null
    private var highlight: HighlightView? = null
    private val hideStatus = Runnable { status?.visibility = View.GONE }
    private val hideHighlight = Runnable { highlight?.clear() }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    fun show() = main.post {
        if (bubble != null) return@post
        // Uma janela que falha (serviço ainda sem token, sistema recusando) não pode derrubar o serviço inteiro:
        // exceção na thread principal mata o processo e o Android pode desligar a acessibilidade do app.
        try { addHighlight() } catch (e: Exception) { JLog.e("OVERLAY", "Destaque não criado", e) }
        try { addStatus() } catch (e: Exception) { JLog.e("OVERLAY", "Pílula não criada", e) }
        try { addBubble() } catch (e: Exception) { JLog.e("OVERLAY", "Bolha não criada", e) }
    }

    fun hide() = main.post {
        main.removeCallbacks(hideStatus); main.removeCallbacks(hideHighlight); main.removeCallbacks(hideMarks)
        main.removeCallbacks(unshield); main.removeCallbacks(showAfterShot)
        removeConfirm()
        watcher?.let { try { wm.removeView(it) } catch (_: Exception) {} }; watcher = null
        bubble?.stop()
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
        }
        placeBubble(lp)
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var moved = false
        var longFired = false
        var ignoring = false
        val longPress = Runnable { longFired = true; v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); onLongPress() }
        v.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                lastOwnTouchAt = e.eventTime
                // Toque injetado pelo próprio agente (grade, toque por coordenada): nunca liga/desliga a escuta.
                ignoring = injectingAt(e.eventTime)
            }
            if (ignoring) {
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) ignoring = false
                return@setOnTouchListener true
            }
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
                        val (maxX, maxY) = bubbleRange(lp.width)
                        lp.x = (startX + dx).toInt().coerceIn(0, maxX); lp.y = (startY + dy).toInt().coerceIn(0, maxY)
                        try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (moved) {
                        val (maxX, maxY) = bubbleRange(lp.width)
                        bubbleRelX = if (maxX > 0) lp.x.toFloat() / maxX else 0f
                        bubbleRelY = if (maxY > 0) lp.y.toFloat() / maxY else 0f
                    }
                    if (!moved && !longFired && e.actionMasked == MotionEvent.ACTION_UP) onTap()
                }
            }
            true
        }
        wm.addView(v, lp)
        bubble = v; bubbleLp = lp
    }

    /** Até onde a bolha pode ir (largura/altura da tela na rotação ATUAL menos o tamanho dela). */
    private fun bubbleRange(size: Int): Pair<Int, Int> {
        val b = wm.maximumWindowMetrics.bounds
        return (b.width() - size).coerceAtLeast(0) to (b.height() - size).coerceAtLeast(0)
    }

    /** Recoloca a bolha na mesma posição relativa (chamado ao criar e quando a tela gira/muda de tamanho). */
    private fun placeBubble(lp: WindowManager.LayoutParams) {
        val (maxX, maxY) = bubbleRange(lp.width)
        if (bubbleRelX < 0f) bubbleRelX = if (maxX > 0) (maxX - dp(8f)).coerceAtLeast(0f) / maxX else 0f   // 1ª vez: perto da borda direita
        lp.x = (bubbleRelX * maxX).toInt().coerceIn(0, maxX)
        lp.y = (bubbleRelY * maxY).toInt().coerceIn(0, maxY)
    }

    private fun relayoutBubble() {
        val v = bubble ?: return
        val lp = bubbleLp ?: return
        placeBubble(lp)
        try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
    }

    /** idle | listening | working */
    fun setState(state: String) = main.post { bubble?.setState(state) }

    /** Some com a bolha por um tempo (print da tela pelo sistema, que é tirado logo depois do comando). */
    fun hideBubbleFor(ms: Long) = main.post {
        hideMask = hideMask or HIDE_SHOT; applyHide()
        main.removeCallbacks(showAfterShot); main.postDelayed(showAfterShot, ms)
    }

    private val showAfterShot = Runnable { hideMask = hideMask and HIDE_SHOT.inv(); applyHide() }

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
        tv.maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.86f).toInt()
        wm.addView(tv, lp)
        status = tv
    }

    /**
     * Mostra um texto na pílula do topo. Linhas: resposta que fica 6 s ou mais na tela (respostas faladas, erros) = até 5;
     * texto sem prazo (pergunta, "Pensando…", frase ouvida) = até 3; avisos rápidos = 2.
     */
    fun status(text: String, autoHideMs: Long = 0,
               maxLines: Int = if (autoHideMs >= 6000L) 5 else if (autoHideMs == 0L) 3 else 2) = main.post {
        val s = status ?: return@post
        main.removeCallbacks(hideStatus)
        s.maxWidth = (wm.maximumWindowMetrics.bounds.width() * 0.86f).toInt()   // a tela pode ter girado
        s.maxLines = maxLines.coerceIn(1, 8)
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

    // ---------- pílula de confirmação (Sim / Não) ----------

    private var confirmView: View? = null
    private var confirmLp: WindowManager.LayoutParams? = null
    private var confirmCb: ((Boolean?) -> Unit)? = null
    private var confirmTick: Runnable? = null

    /**
     * Mostra [question] com os botões "Não · N" e "Sim" numa janela própria (tocável só onde ela está; o resto da tela
     * continua normal). [onAnswer] é chamado UMA vez, na thread principal (não bloqueie nela): true = Sim, false = Não,
     * null = o tempo acabou ([seconds], 3..120) ou outra confirmação tomou o lugar desta.
     * Proteções: toques nos primeiros 400 ms são ignorados (toque que já vinha vindo), toques injetados pelo próprio
     * agente são ignorados (GestureGuard) e toques com a janela encoberta por outra são descartados.
     */
    fun confirm(question: String, seconds: Int, onAnswer: (Boolean?) -> Unit) = main.post {
        finishConfirm(null)                                   // a anterior, se houver, expira
        val secs = seconds.coerceIn(3, 120)
        val shownAt = SystemClock.uptimeMillis()
        val maxW = (wm.maximumWindowMetrics.bounds.width() * 0.9f).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(16f).toInt()
            setPadding(p, dp(12f).toInt(), p, dp(12f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(24f)
                setColor(Color.argb(245, 18, 22, 32))
                setStroke(dp(1.5f).toInt(), Color.argb(200, 255, 202, 40))
            }
        }
        val q = TextView(ctx).apply {
            text = question
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = maxW - dp(32f).toInt()
        }
        fun button(label: String, color: Int) = TextView(ctx).apply {
            text = label
            contentDescription = label
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(104f).toInt(); minHeight = dp(48f).toInt()
            val ph = dp(18f).toInt(); setPadding(ph, 0, ph, 0)
            background = GradientDrawable().apply { cornerRadius = dp(24f); setColor(color) }
            filterTouchesWhenObscured = true
            isClickable = true
        }
        val no = button("Não · $secs", Color.rgb(84, 92, 110))
        val yes = button("Sim", Color.rgb(46, 160, 87))
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10f).toInt(), 0, 0)
            addView(no)
            addView(View(ctx), LinearLayout.LayoutParams(dp(12f).toInt(), 1))
            addView(yes)
        }
        box.addView(q); box.addView(row)
        val answer = { v: Boolean ->
            val now = SystemClock.uptimeMillis()
            if (now - shownAt >= 400 && !injectingAt(now) && confirmView === box) finishConfirm(v)
        }
        no.setOnClickListener { answer(false) }
        yes.setOnClickListener { answer(true) }
        // marca o toque como "da própria pílula" (o vigia de toques não conta) sem impedir o clique
        val stamp = View.OnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) lastOwnTouchAt = e.eventTime; false }
        box.setOnTouchListener(stamp); no.setOnTouchListener(stamp); yes.setOnTouchListener(stamp)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,      // implica NOT_TOUCH_MODAL: toque fora da pílula vai para o app
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(96f).toInt()
            if (shielded) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try { wm.addView(box, lp) } catch (e: Exception) {
            JLog.e("OVERLAY", "Pílula de confirmação não criada", e)
            try { onAnswer(null) } catch (_: Exception) {}
            return@post
        }
        confirmView = box; confirmLp = lp; confirmCb = onAnswer
        var left = secs
        val tick = object : Runnable {
            override fun run() {
                if (confirmView !== box) return
                left--
                if (left <= 0) finishConfirm(null) else { no.text = "Não · $left"; main.postDelayed(this, 1000) }
            }
        }
        confirmTick = tick
        main.postDelayed(tick, 1000)
    }

    /** Tira a pílula SEM chamar o callback (ex.: a resposta veio por voz). */
    fun clearConfirm() = main.post { removeConfirm() }

    private fun finishConfirm(ans: Boolean?) {
        val cb = confirmCb
        removeConfirm()
        if (cb != null) try { cb(ans) } catch (e: Exception) { JLog.e("OVERLAY", "Erro na resposta da confirmação", e) }
    }

    private fun removeConfirm() {
        confirmTick?.let { main.removeCallbacks(it) }
        confirmTick = null; confirmCb = null; confirmLp = null
        confirmView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        confirmView = null
    }

    // ---------- gestos do agente (Actions.GestureGuard) ----------

    private val injecting = AtomicInteger(0)
    @Volatile private var injectFrom = 0L
    @Volatile private var injectTo = 0L
    @Volatile private var shielded = false
    @Volatile private var lastOwnTouchAt = 0L
    private val unshield = Runnable { if (injecting.get() == 0) setShield(false) }

    /** Há (ou acabou de haver) gesto injetado pelo agente no instante t (uptime)? */
    private fun injectingAt(t: Long): Boolean = injecting.get() > 0 || (t >= injectFrom - 50 && t <= injectTo + 300)

    override fun beforeGesture(xs: FloatArray, ys: FloatArray) {
        val now = SystemClock.uptimeMillis()
        if (injecting.getAndIncrement() == 0) injectFrom = now
        injectTo = now + 60_000          // "em andamento" (sem estourar o Long em injectTo + 300)
        var hit = false
        onMainBlocking(150) {
            main.removeCallbacks(unshield)
            val m = dp(12f).toInt()
            hit = listOfNotNull<View>(bubble, confirmView).any { v ->
                val r = screenRect(v); r.inset(-m, -m)
                xs.indices.any { i -> r.contains(xs[i].toInt(), ys[i].toInt()) }
            }
            if (hit) setShield(true)
        }
        // O sistema de entrada só enxerga a janela "não tocável" no próximo quadro.
        if (hit) Thread.sleep(50)
    }

    override fun afterGesture() {
        injectTo = SystemClock.uptimeMillis()
        if (injecting.decrementAndGet() <= 0) {
            injecting.set(0)
            main.postDelayed(unshield, 200)
        }
    }

    private fun setShield(on: Boolean) {
        if (shielded == on) return
        shielded = on
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        listOf(bubble to bubbleLp, confirmView to confirmLp).forEach { (v, lp) ->
            if (v != null && lp != null) {
                lp.flags = if (on) lp.flags or flag else lp.flags and flag.inv()
                try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
            }
        }
    }

    private fun screenRect(v: View): Rect {
        val loc = IntArray(2); v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /** Roda na thread principal e espera (até timeoutMs). Já na principal, roda direto. */
    private fun onMainBlocking(timeoutMs: Long, block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { block(); return }
        val latch = CountDownLatch(1)
        main.post { try { block() } catch (_: Exception) {} finally { latch.countDown() } }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    // ---------- captura para o modelo (ScreenReader.CaptureGuard) ----------

    private var hideMask = 0

    override fun beforeCapture() {
        onMainBlocking(150) { hideMask = hideMask or HIDE_CAPTURE; applyHide() }
        Thread.sleep(50)    // o próximo quadro já sai sem a pílula, a bolha e o destaque
    }

    override fun afterCapture() { main.post { hideMask = hideMask and HIDE_CAPTURE.inv(); applyHide() } }

    private fun applyHide() {
        val a = if (hideMask == 0) 1f else 0f
        bubble?.alpha = a; status?.alpha = a; highlight?.alpha = a
    }

    // ---------- "assumir o controle": o usuário tocou na tela ----------

    private var watcher: View? = null

    /**
     * Enquanto ligado, chama [onUserTouch] (thread principal) a cada toque do USUÁRIO em qualquer lugar da tela
     * (inclusive teclado), sem atrapalhar o toque: janela 1×1 px com FLAG_WATCH_OUTSIDE_TOUCH recebe um ACTION_OUTSIDE
     * por toque. Gestos injetados pelo agente e toques na própria bolha/pílula são descartados. null = desliga.
     * Ligue só enquanto o agente estiver agindo. NÃO testado em aparelho (One UI).
     */
    @SuppressLint("ClickableViewAccessibility")
    fun watchUserTouches(onUserTouch: (() -> Unit)?) = main.post {
        watcher?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        watcher = null
        if (onUserTouch == null) return@post
        val v = View(ctx)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            fitInsetsTypes = 0          // canto da tela (embaixo da barra de status), longe dos gestos de navegação
        }
        v.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                val t = e.eventTime
                if (!injectingAt(t)) main.postDelayed({
                    // toque na própria bolha/pílula chega como "fora" para esta janela: não conta
                    if (watcher === v && abs(lastOwnTouchAt - t) > 120)
                        try { onUserTouch() } catch (ex: Exception) { JLog.e("OVERLAY", "Erro no aviso de toque", ex) }
                }, 80)
            }
            false
        }
        try { wm.addView(v, lp); watcher = v } catch (e: Exception) { JLog.e("OVERLAY", "Vigia de toque não criado", e) }
    }

    // ---------- views ----------

    private inner class BubbleView(c: Context) : View(c) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3f) }
        private val core = Paint(Paint.ANTI_ALIAS_FLAG)
        private var state = "idle"
        /**
         * Animação a ~20 quadros/s em vez de ValueAnimator infinito: o ValueAnimator redesenha na taxa da tela
         * (até 120 Hz no S24 Ultra) durante toda a escuta, e uma janela sempre animando não deixa o painel LTPO baixar.
         */
        private val tick = object : Runnable {
            override fun run() {
                if (state == "idle" || !isAttachedToWindow) return
                invalidate(); postDelayed(this, 50)
            }
        }

        fun setState(s: String) {
            state = s
            removeCallbacks(tick)
            if (s != "idle") post(tick)
            invalidate()
        }

        fun stop() { state = "idle"; removeCallbacks(tick) }

        override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            main.post { relayoutBubble() }    // girou/dobrou: a bolha não pode ficar fora da tela
        }

        override fun onDraw(canvas: Canvas) {
            val phase = if (state == "idle") 0f else (SystemClock.uptimeMillis() % 1100L) / 1100f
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

    private companion object {
        const val HIDE_CAPTURE = 1
        const val HIDE_SHOT = 2
    }
}
