package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Os desenhos do carro, iguais na janelinha e na tela do Jarvis: o carrinho visto de cima com a pressão de cada pneu
 * na altura da roda, e o motor a combustão em 3D (laranja com brilho ligado, cinza desligado, apagado sem leitura)
 * com a rotação embaixo.
 */
internal class CarArt(private val ctx: Context) {
    private val density = ctx.resources.displayMetrics.density
    fun dp(v: Float) = v * density

    private fun font(id: Int): Typeface? = try { ctx.resources.getFont(id) } catch (e: Exception) { null }

    val textColor = ctx.getColor(R.color.text)
    val muted = ctx.getColor(R.color.muted)
    private val ambar = ctx.getColor(R.color.ambar)

    private val car = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = CAR_LINE
    }
    private val wheel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CAR_LINE }
    val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = font(R.font.fira_sans_medium)
        textAlign = Paint.Align.CENTER
    }
    val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = font(R.font.fira_sans_regular)
        textAlign = Paint.Align.CENTER
        color = muted
    }
    val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = font(R.font.fira_sans_medium)
        textAlign = Paint.Align.CENTER
    }
    private val engine = Engine3D()

    /**
     * O carrinho no meio de [box] (altura = altura de [box]) e as pressões dos lados, na altura das rodas.
     * [tyres] em kPa (aparecem em psi), [alerts] em âmbar; [numberSp] o tamanho dos números.
     */
    fun drawTyres(c: Canvas, box: RectF, tyres: List<Int?>, alerts: List<Boolean>, numberSp: Float) {
        val bodyH = box.height()
        val bodyW = bodyH * 0.44f
        val cx = box.centerX()
        val body = RectF(cx - bodyW / 2, box.top, cx + bodyW / 2, box.bottom)
        val front = box.top + bodyH * 0.23f
        val rear = box.bottom - bodyH * 0.23f
        val ww = bodyW * 0.13f
        val wh = bodyH * 0.19f
        for (y in listOf(front, rear)) {
            c.drawRoundRect(body.left - ww, y - wh / 2, body.left + ww * 0.25f, y + wh / 2, ww / 2, ww / 2, wheel)
            c.drawRoundRect(body.right - ww * 0.25f, y - wh / 2, body.right + ww, y + wh / 2, ww / 2, ww / 2, wheel)
        }
        val r = bodyW * 0.34f
        c.drawRoundRect(body, r, r, car)
        c.drawLine(body.left + bodyW * 0.16f, box.top + bodyH * 0.31f, body.right - bodyW * 0.16f, box.top + bodyH * 0.31f, car)
        c.drawLine(body.left + bodyW * 0.18f, box.bottom - bodyH * 0.2f, body.right - bodyW * 0.18f, box.bottom - bodyH * 0.2f, car)

        number.textSize = dp(numberSp)
        val leftX = (box.left + body.left - ww) / 2
        val rightX = (body.right + ww + box.right) / 2
        for (i in 0..3) {
            val x = if (i % 2 == 0) leftX else rightX
            val y = if (i < 2) front else rear
            number.color = if (alerts.getOrElse(i) { false }) ambar else textColor
            val t = tyres.getOrNull(i)?.let { CarState.psi(it).toString() } ?: "--"
            c.drawText(t, x, y + number.textSize * 0.35f, number)
        }
    }

    /**
     * O motor em 3D, centrado em [box] e do maior tamanho que couber nele. [on] true = laranja com brilho em volta,
     * false = cinza, null = apagado (sem leitura). [glowMax] limita o raio do brilho (para não passar da borda).
     */
    fun drawEngine(c: Canvas, box: RectF, on: Boolean?, glowMax: Float = Float.MAX_VALUE) = engine.draw(c, box, on, glowMax)

    /** "1.520 rpm" ligado, "desligado", ou "sem leitura". */
    fun engineText(on: Boolean?, rpm: Int?): String = when {
        on == true && rpm != null -> CarState.num(rpm) + " rpm"
        on == true -> "ligado"
        on == false -> "desligado"
        else -> "sem leitura"
    }

    fun engineTextColor(on: Boolean?) = if (on == true) ENGINE_ON else muted

    companion object {
        /** Laranja do motor ligado (o painel do King também pinta o motor de laranja). */
        const val ENGINE_ON = 0xFFFF8A3D.toInt()
        const val ENGINE_OFF = Cores.APAGADO
        const val CAR_LINE = 0xFF4A6386.toInt()
    }
}

/**
 * O motor a combustão em 3D, visto de cima e de lado (vista isométrica). Desenho nosso, não o do painel do carro:
 * cárter, bloco com as nervuras dos cilindros, cabeçote, tampa de válvulas com a tampa de óleo e, na frente, a polia
 * e o alternador. Em cima mais claro, à direita mais escuro, como luz de cima. Pedido do Wesley (12/12): "um
 * motorzinho 3D", só o a combustão (o elétrico, azul no painel, não entra).
 */
internal class Engine3D {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val ridge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var glowKey: Triple<Float, Float, Float>? = null

    fun draw(c: Canvas, box: RectF, on: Boolean?, glowMax: Float) {
        val sc = minOf(box.width() / (maxX - minX), box.height() / (maxY - minY))
        if (sc <= 0f) return
        val w = (maxX - minX) * sc
        val h = (maxY - minY) * sc
        val cx = box.centerX()
        val cy = box.centerY()
        val ox = cx - w / 2 - minX * sc
        val oy = cy - h / 2 - minY * sc
        val base = if (on == true) CarArt.ENGINE_ON else CarArt.ENGINE_OFF
        val col = intArrayOf(shade(base, 1.35f), base, shade(base, 0.72f))
        val size = maxOf(w, h)
        edge.color = shade(base, 0.45f)
        edge.strokeWidth = maxOf(1f, size * 0.016f)

        if (on == true) {
            val r = minOf(size * 0.66f, glowMax)
            if (r > 1f) {
                val key = Triple(cx, cy, r)
                if (key != glowKey) {
                    glow.shader = RadialGradient(
                        cx, cy, r,
                        intArrayOf(alpha(CarArt.ENGINE_ON, 0.45f), alpha(CarArt.ENGINE_ON, 0.16f), alpha(CarArt.ENGINE_ON, 0f)),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                    glowKey = key
                }
                c.drawCircle(cx, cy, r, glow)
            }
        }
        // sem leitura: o desenho inteiro fica transparente de uma vez (sem as sobreposições mais fortes)
        val m = size * 0.05f
        val layer = if (on == null) c.saveLayerAlpha(cx - w / 2 - m, cy - h / 2 - m, cx + w / 2 + m, cy + h / 2 + m, FADED) else -1

        fun poly(f: Face) {
            val p = f.pts
            path.rewind()
            path.moveTo(ox + p[0] * sc, oy + p[1] * sc)
            var i = 2
            while (i < p.size) {
                path.lineTo(ox + p[i] * sc, oy + p[i + 1] * sc)
                i += 2
            }
            path.close()
            fill.color = shade(col[f.kind], f.f)
            c.drawPath(path, fill)
            c.drawPath(path, edge)
        }
        for (f in FACES) poly(f)
        ridge.color = shade(col[TOP], 0.85f)
        ridge.strokeWidth = maxOf(1f, size * 0.022f)
        for (r in RIDGES) c.drawLine(ox + r[0] * sc, oy + r[1] * sc, ox + r[2] * sc, oy + r[3] * sc, ridge)
        for (f in LATE) poly(f)
        if (layer >= 0) c.restoreToCount(layer)
    }

    /** Uma face já vista de frente: pontos (x, y) em unidades do desenho, o lado ([TOP], [LEFT], [RIGHT]) e o tom. */
    private class Face(val pts: FloatArray, val kind: Int, val f: Float)

    private companion object {
        const val TOP = 0
        const val LEFT = 1
        const val RIGHT = 2
        /** Sem leitura: 35% de opacidade. */
        const val FADED = 89

        val C30 = cos(PI / 6).toFloat()

        /** De 3D (x para a direita, y para a esquerda, z para cima) para a tela. */
        fun proj(vararg xyz: Float): FloatArray {
            val out = FloatArray(xyz.size / 3 * 2)
            var j = 0
            var i = 0
            while (i < xyz.size) {
                val x = xyz[i]
                val y = xyz[i + 1]
                val z = xyz[i + 2]
                out[j++] = (x - y) * C30
                out[j++] = (x + y) * 0.5f - z
                i += 3
            }
            return out
        }

        /** Uma caixa: as três faces que aparecem (frente esquerda, frente direita e em cima). */
        fun box3(x0: Float, x1: Float, y0: Float, y1: Float, z0: Float, z1: Float, f: Float = 1f) = listOf(
            Face(proj(x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1), LEFT, f),
            Face(proj(x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1), RIGHT, f),
            Face(proj(x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1), TOP, f),
        )

        /** Círculo deitado, visto de cima (a tampa de óleo). */
        fun circleZ(xc: Float, yc: Float, z: Float, r: Float, n: Int = 24): FloatArray {
            val p = FloatArray(n * 3)
            for (i in 0 until n) {
                val a = 2 * PI * i / n
                p[i * 3] = xc + r * cos(a).toFloat()
                p[i * 3 + 1] = yc + r * sin(a).toFloat()
                p[i * 3 + 2] = z
            }
            return proj(*p)
        }

        /** Círculo em pé na frente do motor (polia e alternador). */
        fun circleX(x: Float, yc: Float, zc: Float, r: Float, n: Int = 32): FloatArray {
            val p = FloatArray(n * 3)
            for (i in 0 until n) {
                val a = 2 * PI * i / n
                p[i * 3] = x
                p[i * 3 + 1] = yc + r * cos(a).toFloat()
                p[i * 3 + 2] = zc + r * sin(a).toFloat()
            }
            return proj(*p)
        }

        /** As peças, de trás para a frente (cada uma cobre a anterior). */
        val FACES: List<Face> = buildList {
            addAll(box3(1.2f, 9.2f, 1f, 5f, -1.6f, 0f, 0.9f)) // cárter
            addAll(box3(0f, 10f, 0f, 6f, 0f, 4.8f)) // bloco
            for (x in floatArrayOf(1.8f, 4.1f, 6.4f, 8.7f)) { // nervuras dos cilindros
                add(Face(proj(x - 0.45f, 6f, 0.9f, x + 0.45f, 6f, 0.9f, x + 0.45f, 6f, 4f, x - 0.45f, 6f, 4f), LEFT, 0.78f))
            }
            addAll(box3(0.4f, 9.6f, 0.6f, 5.4f, 4.8f, 6.3f, 1.02f)) // cabeçote
            addAll(box3(0.9f, 9.1f, 1.2f, 4.8f, 6.3f, 7.3f, 1.08f)) // tampa de válvulas
        }

        /** Os dois frisos em cima da tampa de válvulas. */
        val RIDGES: List<FloatArray> = listOf(2.2f, 3.8f).map { y -> proj(1.4f, y, 7.3f, 7f, y, 7.3f) }

        /** Por cima de tudo: tampa de óleo, polia (com o miolo) e alternador. */
        val LATE: List<Face> = listOf(
            Face(circleZ(8f, 3f, 7.3f, 0.7f), LEFT, 0.9f),
            Face(circleZ(8f, 3f, 7.9f, 0.7f), TOP, 1.1f),
            Face(circleX(10.05f, 3.3f, 2.2f, 1.55f), RIGHT, 0.8f),
            Face(circleX(10.08f, 3.3f, 2.2f, 0.55f), RIGHT, 1.15f),
            Face(circleX(10.05f, 1.3f, 4.4f, 0.8f), RIGHT, 0.8f),
        )

        val minX: Float
        val maxX: Float
        val minY: Float
        val maxY: Float

        init {
            var x0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (f in FACES + LATE) {
                var i = 0
                while (i < f.pts.size) {
                    x0 = minOf(x0, f.pts[i]); x1 = maxOf(x1, f.pts[i])
                    y0 = minOf(y0, f.pts[i + 1]); y1 = maxOf(y1, f.pts[i + 1])
                    i += 2
                }
            }
            minX = x0; maxX = x1; minY = y0; maxY = y1
        }

        /** Clareia (f > 1, na direção do branco) ou escurece (f < 1) uma cor. */
        fun shade(c: Int, f: Float): Int {
            fun ch(v: Int) = (if (f >= 1f) v + (255 - v) * (f - 1f) else v * f).toInt().coerceIn(0, 255)
            return (c and 0xFF000000.toInt()) or (ch((c shr 16) and 0xFF) shl 16) or (ch((c shr 8) and 0xFF) shl 8) or ch(c and 0xFF)
        }

        fun alpha(c: Int, a: Float): Int = (c and 0x00FFFFFF) or ((a * 255).toInt().coerceIn(0, 255) shl 24)
    }
}

/** A janelinha flutuante: o carrinho com os pneus, o motor e a rotação, um embaixo do outro. */
class CarBubbleView(ctx: Context) : View(ctx) {
    private val art = CarArt(ctx)
    private var tyres: List<Int?> = List(4) { null }
    private var alerts: List<Boolean> = List(4) { false }
    private var engine: Boolean? = null
    private var rpm: Int? = null

    /** [tyres] em kPa, [alerts] por pneu, [engine] null = sem leitura, [rpm] a rotação. */
    fun show(tyres: List<Int?>, alerts: List<Boolean>, engine: Boolean?, rpm: Int? = null) {
        if (tyres == this.tyres && alerts == this.alerts && engine == this.engine && rpm == this.rpm) return
        this.tyres = tyres
        this.alerts = alerts
        this.engine = engine
        this.rpm = rpm
        invalidate()
    }

    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PANEL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = art.dp(1f)
        color = ctx.getColor(R.color.contorno)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(art.dp(WIDTH_DP).toInt(), art.dp(HEIGHT_DP).toInt())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = art.dp(16f)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, panel)
        c.drawRoundRect(0.5f, 0.5f, w - 0.5f, h - 0.5f, r, r, border)
        art.drawTyres(c, RectF(art.dp(4f), art.dp(10f), w - art.dp(4f), art.dp(80f)), tyres, alerts, numberSp = 22f)
        art.small.textSize = art.dp(10f)
        c.drawText("psi", w / 2, art.dp(91f), art.small)
        val div = art.dp(99f)
        c.drawLine(art.dp(14f), div, w - art.dp(14f), div, border)
        art.drawEngine(c, RectF(w / 2 - art.dp(34f), art.dp(105f), w / 2 + art.dp(34f), art.dp(153f)), engine, glowMax = art.dp(34f))
        art.label.textSize = art.dp(15f)
        art.label.color = art.engineTextColor(engine)
        c.drawText(art.engineText(engine, rpm), w / 2, art.dp(172f), art.label)
    }

    companion object {
        /** 124 x 184 dp: na tela do King (1920 x 1080, 240 dpi) dá 186 x 276 pixels, 2,5% da tela (pedido de 12/12: menor). */
        const val WIDTH_DP = 124f
        const val HEIGHT_DP = 184f
        private const val PANEL = 0xF0152538.toInt()
    }
}

/**
 * O mesmo desenho no painel da tela do Jarvis (no lugar dos quatro números soltos): o carrinho com os pneus à
 * esquerda e o motor com a rotação à direita, sem fundo.
 */
class CarDashView(ctx: Context, attrs: android.util.AttributeSet? = null) : View(ctx, attrs) {
    private val art = CarArt(ctx)
    private var tyres: List<Int?> = List(4) { null }
    private var alerts: List<Boolean> = List(4) { false }
    private var engine: Boolean? = null
    private var rpm: Int? = null
    /** Sem leitura do motor (o carro não informou), só o carrinho. */
    private var hasEngine = true

    fun show(tyres: List<Int?>, alerts: List<Boolean>, engine: Boolean?, rpm: Int?, hasEngine: Boolean = true) {
        if (tyres == this.tyres && alerts == this.alerts && engine == this.engine && rpm == this.rpm && hasEngine == this.hasEngine) return
        val relayout = hasEngine != this.hasEngine
        this.tyres = tyres
        this.alerts = alerts
        this.engine = engine
        this.rpm = rpm
        this.hasEngine = hasEngine
        if (relayout) requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = art.dp(if (hasEngine) 220f else 128f).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), art.dp(74f).toInt())
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        art.drawTyres(c, RectF(0f, art.dp(4f), art.dp(128f), h - art.dp(4f)), tyres, alerts, numberSp = 21f)
        if (!hasEngine) return
        val ex = art.dp(176f)
        // o brilho vai até a borda de cima da vista, sem ser cortado
        art.drawEngine(c, RectF(ex - art.dp(34f), art.dp(4f), ex + art.dp(34f), art.dp(52f)), engine, glowMax = art.dp(28f))
        art.label.textSize = art.dp(14f)
        art.label.color = art.engineTextColor(engine)
        c.drawText(art.engineText(engine, rpm), ex, h - art.dp(5f), art.label)
    }
}

/**
 * A janelinha do carro por cima de qualquer tela, como os avisos de radar: pneus e motor, com o carro ligado.
 * Pedido do Wesley (12/12). Dá para arrastar, e o lugar fica guardado. Na tela do próprio Jarvis ela some (os pneus
 * já estão no painel). Lê o que o vigia do carro já leu ([CarLink.full] e [CarLink.quick]), sem perguntar ao carro.
 *
 * v75: o pop-up da Estrada. O botão "pop-up" da aba Estrada troca esta janelinha pela maior ([EstradaPopupView]) e vai
 * para a tela inicial (v76); nela, "diminuir" volta para a pequena e "Jarvis" abre a aba Estrada. A pequena continua sendo
 * a de sempre: a maior só vem pelo botão e vale até você diminuir, ou até a próxima viagem (6 horas com o carro
 * desligado). Cada uma guarda o seu lugar.
 */
object CarBubble {
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private var appCtx: Context? = null
    @Volatile private var carOn = false

    /** A janelinha aberta agora é a maior (o pop-up da Estrada). */
    private var big = false

    /** A janelinha está aberta (aí o [CarLive] lê o painel a cada meio segundo, e o motor muda de cor na hora). */
    @Volatile var showing = false
        private set

    /** O carro está ligado (pelo vigia do carro). */
    val carIsOn: Boolean get() = carOn

    /** O pop-up da Estrada (a janelinha maior) está aberto (v79: a plaquinha de velocidade aparece nele). */
    val popupShowing: Boolean get() = showing && big

    /** Leitura nova do painel (do [CarLive], fora da tela): redesenha já, sem esperar o próximo passo de 2 s. */
    fun onReading() {
        if (showing) main.post { refresh() }
    }

    /** A tela do Jarvis abriu ou fechou: mostra ou esconde a janelinha na hora (antes esperava o passo de 2 s). */
    fun screenChanged() {
        if (showing) main.post { refresh() }
    }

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

    /** Abre ou fecha (e escolhe a pequena ou a maior) conforme o carro e as opções. Chame na thread da tela. */
    fun apply(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val wantBig = popupWanted(app, cfg)
        val want = carOn && (cfg.carBubble || wantBig) && Settings.canDrawOverlays(app)
        if (!want) {
            close()
            return
        }
        if (view != null && big != wantBig) close()
        open(app, wantBig)
    }

    /** O pop-up está ligado e ainda vale (até você diminuir, ou até a próxima viagem). */
    private fun popupWanted(app: Context, cfg: Config): Boolean {
        if (!cfg.carPopup) return false
        val trip = try { Viagem.current(app) } catch (e: Exception) { null }
        if (trip != null && trip.startedAt > cfg.carPopupSince) {
            cfg.carPopup = false
            Registro.i("carro", "pop-up da Estrada voltou para a janelinha pequena (viagem nova)")
            return false
        }
        return true
    }

    /** Liga o pop-up da Estrada (o botão "pop-up" da aba Estrada; quem chama vai para a tela inicial). */
    fun popup(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        cfg.carPopup = true
        cfg.carPopupSince = System.currentTimeMillis()
        Registro.i("carro", "pop-up da Estrada ligado")
        main.post { apply(app) }
    }

    /** Volta para a janelinha pequena (o "diminuir" do pop-up). */
    fun shrink(ctx: Context) {
        val app = ctx.applicationContext
        Config(app).carPopup = false
        Registro.i("carro", "pop-up da Estrada: voltei para a janelinha pequena")
        main.post { apply(app) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun open(app: Context, wantBig: Boolean) {
        if (view != null) return
        val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v: View = if (wantBig) EstradaPopupView(app) else CarBubbleView(app)
        val dm = app.resources.displayMetrics
        val bw = ((if (wantBig) EstradaPopupView.WIDTH_DP else CarBubbleView.WIDTH_DP) * dm.density).toInt()
        val bh = ((if (wantBig) EstradaPopupView.HEIGHT_DP else CarBubbleView.HEIGHT_DP) * dm.density).toInt()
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
            val margin = (16 * dm.density).toInt()
            if (wantBig) {
                // o lugar da maior: o que ficou guardado; senão, a mesma borda direita da pequena, na altura dela
                val smallW = (CarBubbleView.WIDTH_DP * dm.density).toInt()
                val smallRight = cfg.carBubbleX.takeIf { it >= 0 }?.let { it + smallW } ?: (dm.widthPixels - margin)
                x = cfg.carPopupX.takeIf { it >= 0 } ?: (smallRight - bw)
                y = cfg.carPopupY.takeIf { it >= 0 } ?: (cfg.carBubbleY.takeIf { it >= 0 } ?: ((dm.heightPixels - bh) / 2))
            } else {
                // o lugar de sempre: na direita, no meio da altura
                x = cfg.carBubbleX.takeIf { it >= 0 } ?: (dm.widthPixels - bw - margin)
                y = cfg.carBubbleY.takeIf { it >= 0 } ?: ((dm.heightPixels - bh) / 2)
            }
            x = x.coerceIn(0, maxOf(0, dm.widthPixels - bw))
            y = y.coerceIn(0, maxOf(0, dm.heightPixels - bh))
        }
        // arrastar: o lugar fica guardado (cada janelinha o seu); um toque sem arrastar nos botões da maior; dois toques
        // seguidos (v76, pedido do Wesley) abrem o Jarvis: a pequena na aba de antes, a maior na aba Estrada
        v.setOnTouchListener(object : View.OnTouchListener {
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            var lastTapAt = 0L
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
                    MotionEvent.ACTION_UP -> if (moved) {
                        if (wantBig) {
                            cfg.carPopupX = p.x
                            cfg.carPopupY = p.y
                        } else {
                            cfg.carBubbleX = p.x
                            cfg.carBubbleY = p.y
                        }
                    } else {
                        val action = (view as? EstradaPopupView)?.actionAt(e.x, e.y) ?: EstradaPopupView.NONE
                        when (action) {
                            EstradaPopupView.SHRINK -> shrink(app)
                            EstradaPopupView.OPEN_JARVIS -> openJarvis(app, Abas.ESTRADA)
                            else -> {
                                val now = android.os.SystemClock.uptimeMillis()
                                if (now - lastTapAt <= DOUBLE_TAP_MS) {
                                    lastTapAt = 0L
                                    openJarvis(app, if (view is EstradaPopupView) Abas.ESTRADA else null)
                                } else {
                                    lastTapAt = now
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> if (moved) {
                        if (wantBig) {
                            cfg.carPopupX = p.x
                            cfg.carPopupY = p.y
                        } else {
                            cfg.carBubbleX = p.x
                            cfg.carBubbleY = p.y
                        }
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
        appCtx = app
        big = wantBig
        showing = true
        refresh()
        CarLive.poke(app)
        main.removeCallbacks(tick)
        main.postDelayed(tick, 2_000L)
        Registro.i("carro", if (wantBig) "pop-up da Estrada aberto (por cima do Waze)" else "janelinha do carro aberta (pneus e motor)")
    }

    /** Dois toques seguidos, no máximo isto entre um e outro. */
    private const val DOUBLE_TAP_MS = 450L

    /**
     * Abre o Jarvis ([tab] = a aba; null = a de antes). O "Jarvis" do pop-up abre a aba Estrada; dois toques na janelinha
     * pequena, a aba de antes. Com o Jarvis na tela, a janelinha some (e volta quando ele sai da frente).
     */
    private fun openJarvis(app: Context, tab: Int?) {
        // v85: com um envio pelo WhatsApp a caminho, abrir o Jarvis tirava o WhatsApp da frente e o Enviar não era apertado
        // (13/12, 18:27: o registro não saiu)
        if (LogShare.busy()) {
            Registro.i("carro", "janelinha: não abri o Jarvis (um envio pelo WhatsApp está a caminho)")
            try {
                android.widget.Toast.makeText(app, "Esperando o WhatsApp enviar. Toque de novo daqui a pouco.", android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { }
            return
        }
        try {
            val intent = android.content.Intent(app, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (tab != null) intent.putExtra(MainActivity.EXTRA_TAB, tab)
            app.startActivity(intent)
            Registro.i("carro", "janelinha: abri o Jarvis" + (tab?.let { " na aba ${Abas.LABELS.getOrElse(it) { "$it" }}" } ?: ""))
        } catch (e: Exception) {
            Registro.w("carro", "janelinha: não consegui abrir o Jarvis: ${e.javaClass.simpleName}")
        }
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
        // na tela do Jarvis os pneus já aparecem no painel. v106: de ré, a janelinha e o pop-up somem (a câmera de ré fica
        // livre) e voltam ao sair da ré
        v.visibility = if (KeepAlive.screenVisible || CarNow.reversing()) View.GONE else View.VISIBLE
        if (v is EstradaPopupView) {
            val app = appCtx ?: return
            v.show(estradaNow(app, withHome = false))
            // v130: com a rota, o pop-up cresce para baixo: se passar da tela, sobe só o que falta (o lugar guardado não muda)
            val p = params
            val alto = v.measuredHeight
            val tela = v.resources.displayMetrics.heightPixels
            if (p != null && alto > 0 && p.y + alto > tela && p.y > 0) {
                p.y = maxOf(0, tela - alto)
                try { wm?.updateViewLayout(v, p) } catch (e: Exception) { }
            }
            return
        }
        if (v !is CarBubbleView) return
        val full = CarLink.full
        val tyres = full?.tyres ?: List(4) { null }
        val alerts = (0..3).map { full?.tyreAlert(it) == true }
        // o motor muda a toda hora no modo HEV: vale a leitura mais nova que trouxe a rotação
        val latest = listOfNotNull(CarLink.live, CarLink.quick, full).filter { it.engineRpm != null }.maxByOrNull { it.gotAt }
        // sem leitura nova há uns segundos: o motor aparece apagado, "sem leitura", em vez de uma cor que pode estar velha
        val limit = if (CarLive.active) CarLive.STALE_MS else CarLive.STALE_SLOW_MS
        val fresh = latest?.takeIf { android.os.SystemClock.elapsedRealtime() - it.gotAt <= limit }
        v.show(tyres, alerts, fresh?.engineOn, fresh?.engineRpm)
    }
}
