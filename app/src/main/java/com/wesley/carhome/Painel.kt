package com.wesley.carhome

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * v94 (15/12): o painel de instrumentos (8,8 polegadas no King) é uma segunda tela do mesmo Android da central. O botão
 * flutuante do Electro já levou o Jarvis para lá, mas com o desenho da central (abas e cartões), espremido. Aqui ficam a
 * tela própria do painel ([PainelView]), que se ajusta ao tamanho que a central der (a BYD não publica a resolução; o
 * registro anota as telas), e o teste de o próprio Jarvis mandar essa tela para o painel ([send]), sem o botão do Electro.
 */
object Painel {
    private const val TAG = "painel"

    /** Quantas telas do painel estão aparecendo (o Jarvis levado para lá, a [PainelActivity]). */
    private val showing = AtomicInteger(0)

    /** Uma tela do painel está aparecendo: a leitura do carro continua rápida e traz a cena (ACC, faixa, luzes). */
    val visible: Boolean get() = showing.get() > 0

    internal fun shown(on: Boolean) {
        if (on) showing.incrementAndGet() else showing.updateAndGet { maxOf(0, it - 1) }
    }

    @Volatile private var activity: WeakReference<Activity>? = null
    @Volatile private var telasLogged = false

    /** Uma tela da central: o número, o nome, o tamanho em pixels, a densidade e se é de apresentação (outra tela). */
    data class Tela(val id: Int, val name: String, val w: Int, val h: Int, val dpi: Int, val presentation: Boolean)

    @Suppress("DEPRECATION")
    fun telas(ctx: Context): List<Tela> {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return emptyList()
        val pres = try {
            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }.toSet()
        } catch (e: Exception) {
            emptySet()
        }
        return dm.displays.map { d ->
            val size = Point()
            val m = DisplayMetrics()
            d.getRealSize(size)
            d.getRealMetrics(m)
            Tela(d.displayId, d.name ?: "", size.x, size.y, m.densityDpi, d.displayId in pres)
        }
    }

    /** As telas numa linha do registro ("0 "nome" 1280x720 160 dpi (a central); 2 ..."). */
    internal fun describe(list: List<Tela>): String = if (list.isEmpty()) "nenhuma" else list.joinToString("; ") { t ->
        "${t.id} \"${t.name}\" ${t.w}x${t.h} ${t.dpi} dpi" +
            (if (t.presentation) " (apresentação)" else "") +
            (if (t.id == Display.DEFAULT_DISPLAY) " (a central)" else "")
    }

    /** A tela do painel: a de apresentação que não é a central (a maior); sem ela, a outra mais larga. */
    internal fun pick(list: List<Tela>): Tela? =
        list.filter { it.id != Display.DEFAULT_DISPLAY && it.presentation }.maxByOrNull { it.w.toLong() * it.h }
            ?: list.filter { it.id != Display.DEFAULT_DISPLAY && it.w > 0 && it.h > 0 }.maxByOrNull { it.w.toFloat() / it.h }

    /** Anota as telas da central no registro, uma vez por abertura do app. */
    fun logTelasOnce(ctx: Context) {
        if (telasLogged) return
        telasLogged = true
        try {
            Registro.i(TAG, "telas: " + describe(telas(ctx)))
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui ler as telas: ${e.message}")
        }
    }

    /** A tela em que [a] está não é a da central (o Electro, ou o Jarvis, levou para o painel). */
    @Suppress("DEPRECATION")
    fun onSecondary(a: Activity): Boolean = try {
        a.windowManager.defaultDisplay.displayId != Display.DEFAULT_DISPLAY
    } catch (e: Exception) {
        false
    }

    /** "tela 2 (1920x720)": onde [a] está, para o registro. */
    @Suppress("DEPRECATION")
    fun where(a: Activity): String = try {
        val d = a.windowManager.defaultDisplay
        val p = Point()
        d.getRealSize(p)
        "tela ${d.displayId} (${p.x}x${p.y})"
    } catch (e: Exception) {
        "tela ?"
    }

    internal fun attach(a: Activity) {
        activity = WeakReference(a)
    }

    internal fun detach(a: Activity) {
        if (activity?.get() === a) activity = null
    }

    /** A tela do painel que o Jarvis abriu ([PainelActivity]) está aberta. */
    fun open(): Boolean = activity?.get()?.let { !it.isFinishing } == true

    /** Fecha a tela do painel que o Jarvis abriu. */
    fun close() {
        activity?.get()?.let {
            Registro.i(TAG, "fechei a tela do painel")
            it.finish()
        }
        activity = null
    }

    /**
     * Manda a tela do painel ([PainelActivity]) para o painel: primeiro pelo Android (abrir a tela numa outra tela); se a
     * central não deixar, pelo ADB da própria central ("am start --display"). Devolve o que aconteceu, para mostrar.
     * Chame fora da linha da tela: o ADB pode demorar.
     */
    fun send(ctx: Context): String {
        val app = ctx.applicationContext
        val list = try { telas(app) } catch (e: Exception) { emptyList() }
        Registro.i(TAG, "mandar para o painel; telas: " + describe(list))
        val t = pick(list) ?: return "Não achei a tela do painel: a central mostrou ${list.size} tela" + (if (list.size == 1) "." else "s.")
        val intent = Intent(app, PainelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(t.id)
            app.startActivity(intent, opts.toBundle())
            Registro.i(TAG, "abri a tela do painel na tela ${t.id} (${t.w}x${t.h}) pelo Android")
            return "Mandei para o painel."
        } catch (e: Exception) {
            Registro.w(TAG, "o Android não deixou abrir na tela ${t.id}: ${e.javaClass.simpleName}: ${e.message}; tento pelo ADB")
        }
        return try {
            val out = LocalAdb.run(app, 20) { adb ->
                adb.shell("am start --display ${t.id} -n ${app.packageName}/.PainelActivity").allOutput.trim()
            }
            Registro.i(TAG, "pelo ADB na tela ${t.id}: ${out.take(160)}")
            if (out.contains("Error", ignoreCase = true) || out.contains("Exception")) "A central recusou: ${out.take(120)}"
            else "Mandei para o painel."
        } catch (e: Exception) {
            Registro.w(TAG, "pelo ADB também não deu: ${e.message}")
            "Não consegui mandar para o painel."
        }
    }
}

/**
 * A tela do painel (v94): só o que se lê de relance, grande, em qualquer tamanho. Larga (o painel do King): a velocidade
 * com a plaquinha na esquerda, a visão do carro no meio (a estrada, o carro da frente, as linhas e as setas) e o ACC e a
 * marcha na direita. Estreita: a visão inteira, com a velocidade e o ACC por cima. Sem toque: o painel não tem.
 *
 * Lê o carro sozinha a cada meio segundo enquanto aparece, mesmo com a central mostrando outro app ([live]).
 */
class PainelView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private val cena = CenaArt(art)
    private var data: EstradaData? = null
    private val clip = Path()
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    /** false nos testes: não lê o carro nem conta como painel aparecendo. */
    var live = true

    private var framePending = false
    private val frame = Runnable {
        framePending = false
        invalidate()
    }

    private val refresh = object : Runnable {
        override fun run() {
            try {
                show(estradaNow(context, withHome = false))
            } catch (e: Exception) {
            }
            postDelayed(this, REFRESH_MS)
        }
    }

    fun show(d: EstradaData) {
        data = d
        contentDescription = describe(d)
        invalidate()
    }

    /** O que um leitor de tela fala (e o que os testes conferem). */
    internal fun describe(d: EstradaData): String {
        val sb = StringBuilder("Painel: ")
        sb.append(d.speed?.let { "$it km/h" } ?: "sem velocidade")
        d.limit?.let { sb.append(", máxima ").append(it) }
        val s = d.scene
        if (s != null) {
            if (s.accActive) sb.append(", ACC").append(s.accSet?.let { " $it" } ?: "")
            else if (s.accStandby) sb.append(", ACC em espera")
            s.leadText?.let { sb.append(", ").append(it) }
        }
        d.gear?.let { sb.append(", marcha ").append(it) }
        return sb.toString()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!live) return
        Painel.shown(true)
        CarLive.poke(context)
        removeCallbacks(refresh)
        post(refresh)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(refresh)
        removeCallbacks(frame)
        framePending = false
        if (live) Painel.shown(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val d = data ?: EMPTY
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        c.drawColor(art.bg)
        val s = d.scene ?: Cena(speed = d.speed?.toDouble())
        if (w / h >= WIDE) wide(c, d, s, w, h) else narrow(c, d, s, w, h)
        if (cena.nextFrameMs > 0 && !framePending) {
            framePending = true
            postDelayed(frame, cena.nextFrameMs)
        }
    }

    /** Larga: velocidade | visão do carro | ACC e marcha. */
    private fun wide(c: Canvas, d: EstradaData, s: Cena, w: Float, h: Float) {
        val pad = h * 0.06f
        val sceneW = min(w * 0.46f, h * 1.42f)
        val left = (w - sceneW) / 2
        box.set(left, pad, left + sceneW, h - pad)
        scene(c, d, s, box)
        // a velocidade, centrada na coluna da esquerda
        val colL = RectF(pad, pad, left - pad, h - pad)
        val size = min(h * 0.40f, colL.width() * 0.52f)
        val cx = colL.centerX()
        val base = h * 0.47f
        art.text(c, d.speed?.toString() ?: "--", cx, base, size, speedColor(d), art.light, Paint.Align.CENTER, colL.width())
        val unit = if (d.stale && d.speed != null) "km/h · leitura parada" else "km/h"
        art.text(c, unit, cx, base + size * 0.30f, size * 0.20f, art.muted, art.regular, Paint.Align.CENTER, colL.width())
        d.limit?.let { limit ->
            val radius = min(h * 0.13f, colL.width() * 0.2f)
            art.speedSign(c, cx, h * 0.77f, radius, limit, !d.stale && Limite.over(d.speed, limit))
        }
        // o ACC em cima e a marcha embaixo, na coluna da direita
        val colR = RectF(left + sceneW + pad, pad, w - pad, h - pad)
        accChip(c, s, colR.centerX(), colR.top + h * 0.06f, h * 0.10f, colR.width(), Paint.Align.CENTER)
        gapBars(c, s, colR.centerX(), colR.top + h * 0.30f, h, Paint.Align.CENTER)
        d.gear?.let { g ->
            art.text(c, g, colR.centerX(), h * 0.86f, h * 0.30f, if (g == "R") art.ambar else art.text, art.medium, Paint.Align.CENTER, colR.width())
        }
    }

    /** Estreita: a visão inteira, a velocidade e a plaquinha por cima na esquerda e o ACC na direita. */
    private fun narrow(c: Canvas, d: EstradaData, s: Cena, w: Float, h: Float) {
        val pad = min(w, h) * 0.04f
        box.set(pad, pad, w - pad, h - pad)
        scene(c, d, s, box)
        val size = min(h * 0.22f, w * 0.20f)
        val x0 = box.left + pad
        val base = box.top + pad + size * 0.8f
        art.text(c, d.speed?.toString() ?: "--", x0, base, size, speedColor(d), art.light, maxW = box.width() * 0.4f)
        art.text(c, "km/h", x0, base + size * 0.36f, size * 0.22f, art.muted, art.regular)
        d.limit?.let { limit ->
            val radius = size * 0.36f
            art.speedSign(c, x0 + radius, base + size * 0.36f + pad + radius, radius, limit, !d.stale && Limite.over(d.speed, limit))
        }
        accChip(c, s, box.right - pad, box.top + pad, size * 0.26f, box.width() * 0.4f, Paint.Align.RIGHT)
        gapBars(c, s, box.right - pad, box.top + pad + size * 0.55f, size * 1.6f, Paint.Align.RIGHT)
    }

    private fun scene(c: Canvas, d: EstradaData, s: Cena, r: RectF) {
        val rad = min(r.width(), r.height()) * 0.05f
        c.save()
        clip.reset()
        clip.addRoundRect(r, rad, rad, Path.Direction.CW)
        c.clipPath(clip)
        cena.draw(c, r, s, android.os.SystemClock.uptimeMillis(), moving = !d.stale && d.speed != null)
        c.restore()
    }

    /** O ACC: verde com a velocidade programada quando ativo, contornado esperando; nada desligado. */
    private fun accChip(c: Canvas, s: Cena, x: Float, top: Float, size: Float, maxW: Float, align: Paint.Align) {
        if (!s.accActive && !s.accStandby) return
        val label = if (s.accActive) "ACC" + (s.accSet?.takeIf { it in 1..250 }?.let { " $it" } ?: "") else "ACC"
        art.fit(label, size, art.semibold, maxW * 0.8f)
        val tw = art.paint.measureText(label)
        val padX = size * 0.6f
        val ch = size * 1.6f
        val l = when (align) {
            Paint.Align.CENTER -> x - tw / 2 - padX
            Paint.Align.RIGHT -> x - tw - 2 * padX
            else -> x
        }
        val r = RectF(l, top, l + tw + 2 * padX, top + ch)
        val rad = ch * 0.25f
        if (s.accActive) {
            chip.style = Paint.Style.FILL
            chip.color = CenaArt.GREEN
        } else {
            chip.style = Paint.Style.STROKE
            chip.strokeWidth = size * 0.08f
            chip.color = art.muted
        }
        c.drawRoundRect(r, rad, rad, chip)
        art.text(c, label, r.centerX(), r.centerY() + size * 0.36f, art.paint.textSize, if (s.accActive) CHIP_INK else art.muted, art.semibold, Paint.Align.CENTER)
    }

    /** As barras da distância escolhida no ACC (1 a 4), só com o ACC ativo. */
    private fun gapBars(c: Canvas, s: Cena, x: Float, top: Float, scale: Float, align: Paint.Align) {
        val g = s.gap ?: return
        val bw = scale * 0.055f
        val bh = scale * 0.022f
        val gap = scale * 0.014f
        val total = 4 * bw + 3 * gap
        var bx = when (align) {
            Paint.Align.CENTER -> x - total / 2
            Paint.Align.RIGHT -> x - total
            else -> x
        }
        chip.style = Paint.Style.FILL
        for (i in 0 until 4) {
            chip.color = if (i < g) CenaArt.GREEN else CenaArt.BAR_OFF
            c.drawRoundRect(bx, top, bx + bw, top + bh, bh / 2, bh / 2, chip)
            bx += bw + gap
        }
    }

    private fun speedColor(d: EstradaData): Int = if (d.speed == null || d.stale) art.dim else art.text

    companion object {
        /** A partir desta proporção (largura por altura) a tela é larga: três colunas. */
        const val WIDE = 1.7f
        const val REFRESH_MS = 500L
        private const val CHIP_INK = 0xFF08281A.toInt()
        private val EMPTY = EstradaData(
            clock = "", outside = null, speed = null, stale = false, gear = null, engineOn = null, rpm = null, ev = null,
            fuel = null, fuelRange = null, battery = null, evRange = null, tyres = List(4) { null },
            tyreAlerts = List(4) { false }, homeKm = null, range = null,
        )
    }
}
