package com.wesley.carhome

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.util.AttributeSet
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import android.view.WindowManager
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * v94 (15/12): o painel de instrumentos (8,8 polegadas no King) é uma segunda tela do mesmo Android da central. O botão
 * flutuante do Electro já levou o Jarvis para lá, mas com o desenho da central (abas e cartões), espremido. Aqui ficam a
 * tela própria do painel ([PainelView]), que se ajusta ao tamanho que a central der (a BYD não publica a resolução; o
 * registro anota as telas), e o teste de o próprio Jarvis mandar essa tela para o painel ([send]), sem o botão do Electro.
 *
 * v96: em 15/12 a v94 abriu a tela do painel como uma tela do Android lá (1280x480, 320 dpi); 3 s depois o carro tirou
 * ela e, meio segundo depois, um outro processo fechou o Jarvis à força ("Force stopping ... from pid"). Agora a tela do
 * painel é uma janela do Jarvis por cima da tela do painel (como o Electro mostra o que manda para lá), sem abrir tela
 * nenhuma do Android lá.
 */
object Painel {
    private const val TAG = "painel"

    /** Quantas telas do painel estão aparecendo (o Jarvis levado para lá pelo Electro, a janela do painel). */
    private val showing = AtomicInteger(0)

    /** Uma tela do painel está aparecendo: a leitura do carro continua rápida e traz a cena (ACC, faixa, luzes). */
    val visible: Boolean get() = showing.get() > 0

    internal fun shown(on: Boolean) {
        if (on) showing.incrementAndGet() else showing.updateAndGet { maxOf(0, it - 1) }
    }

    @Volatile private var janela: View? = null
    @Volatile private var janelaWm: WindowManager? = null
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

    /** A janela do painel que o Jarvis abriu está aparecendo (ou o painel está ligando para ela, v129). */
    fun open(): Boolean = janela != null || PainelProjecao.estado == PainelProjecao.Estado.LIGANDO ||
        PainelProjecao.estado == PainelProjecao.Estado.NO_AR

    /** v106: o painel do Jarvis pode ficar na tela? Ligado, em P e parado. */
    internal fun parkedForPanel(gear: String?, speed: Double?, on: Boolean?): Boolean = on != false && gear == "P" && (speed ?: 0.0) < 1.0

    /**
     * v117: por que o Jarvis não pode ficar no painel agora (null = pode: ligado, em P e parado, com leitura de até 2 s).
     * A mesma regra para a janela aberta pelo Jarvis e para a tela levada pelo Electro.
     */
    internal fun whyNotNow(): String? {
        val st = CarNow.fresh(2_000L)
        return when {
            st == null -> "a leitura do carro parou"
            !parkedForPanel(st.gear, st.speed, st.on) -> "o carro saiu do P (${st.gear})"
            else -> null
        }
    }

    /** v106: confere a cada atualização da janela; fora do P, sem leitura há mais de 2 s ou desligado, tira. Na linha da tela. */
    internal fun guard() {
        if (janela == null) return
        val why = whyNotNow() ?: return
        Registro.i(TAG, "$why: tirei a tela do painel (ela só fica parado em P)")
        close()
    }

    /** Tira a janela do painel e devolve o painel original (v129). Na linha da tela. */
    fun close(ctx: Context? = null) {
        val app = ctx?.applicationContext ?: janela?.context?.applicationContext
        if (app != null) PainelProjecao.desligar(app)
        val v = janela ?: return
        try {
            janelaWm?.removeView(v)
        } catch (e: Exception) {
        }
        janela = null
        janelaWm = null
        Registro.i(TAG, "tirei a tela do painel")
    }

    /**
     * v96: pela voz ("tira do painel", "manda para o painel"). A janela é aberta e fechada na linha da tela: daqui espera
     * até 3 s por ela.
     */
    fun byVoice(ctx: Context, acao: String): String {
        val app = ctx.applicationContext
        val feito = java.util.concurrent.CountDownLatch(1)
        val ligado = java.util.concurrent.CountDownLatch(1)
        var resposta: String? = null
        var out = "Não consegui mexer no painel."
        val job = Runnable {
            out = try {
                when (acao) {
                    "tirar" -> if (open()) {
                        close(app)
                        "Tirei do painel: ele volta ao original."
                    } else "Não abri nada no painel. Se foi pelo Electro, tire pelo botão dele."
                    "mostrar" -> if (open()) "Já está no painel." else send(app) { r -> resposta = r; ligado.countDown() }
                    else -> "Não ficou claro se é para mostrar ou tirar do painel."
                }
            } catch (e: Exception) {
                "Não consegui mexer no painel: ${e.message}"
            }
            feito.countDown()
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            job.run()
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post(job)
            feito.await(3, java.util.concurrent.TimeUnit.SECONDS)
            // v129: ligar o painel leva uns segundos; a voz espera para dizer se deu certo
            if (out == LIGANDO && ligado.await(25, java.util.concurrent.TimeUnit.SECONDS)) out = resposta ?: out
        }
        return out
    }

    const val LIGANDO = "Ligando o painel. Leva uns 5 segundos."

    /**
     * v96: mostra a tela do painel ([PainelView]) numa janela do Jarvis por cima da tela do painel de instrumentos (a
     * mesma licença da janelinha: aparecer por cima dos apps). Não abre tela nenhuma do Android lá: em 15/12 o carro tirou
     * a tela aberta em 3 s e fechou o Jarvis à força.
     *
     * v129: antes de abrir a janela, pede à central para o painel mostrar essa tela ([PainelProjecao]); sem o pedido a
     * janela abria e não aparecia nada. Leva uns segundos: devolve o que dizer agora, e [fim] recebe o resultado (na linha
     * da tela). Na linha da tela.
     */
    fun send(ctx: Context, fim: (String) -> Unit = {}): String {
        val app = ctx.applicationContext
        // v106 (auditoria): a janela cobre o painel de instrumentos inteiro (velocímetro e luzes de alerta originais). Até ser
        // conferida no carro, só aparece parado em P, e sai sozinha ao sair do P, com a leitura do carro parada ou desligando
        val st = CarNow.fresh(2_000L)
        if (st == null || !parkedForPanel(st.gear, st.speed, st.on)) {
            Registro.i(TAG, "não mandei para o painel: ${if (st == null) "sem leitura recente do carro" else "fora do P (${st.gear})"}")
            return "Por segurança, só mostro no painel com o carro ligado e parado em P."
        }
        if (PainelProjecao.estado == PainelProjecao.Estado.DESLIGANDO) return "O painel ainda está voltando ao original. Tente de novo em uns segundos."
        Registro.i(TAG, "mandar para o painel; telas: " + describe(try { telas(app) } catch (e: Exception) { emptyList() }))
        if (!Settings.canDrawOverlays(app)) {
            Registro.w(TAG, "sem a licença de aparecer por cima dos apps")
            return "Falta liberar o Jarvis para aparecer por cima dos outros apps."
        }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        PainelProjecao.ligar(
            app,
            abrir = { t -> naLinhaDaTela(main) { abrirJanela(app, t) } },
            fechar = { main.post { close(app) } },
            fim = { r ->
                Registro.i(TAG, r)
                main.post { fim(r) }
            },
        )
        return LIGANDO
    }

    /** Roda [f] na linha da tela e espera (até 5 s) o resultado: null = deu certo, texto = por que não. */
    private fun naLinhaDaTela(main: android.os.Handler, f: () -> String?): String? {
        val feito = java.util.concurrent.CountDownLatch(1)
        var r: String? = "A tela da central demorou demais."
        main.post {
            r = try { f() } catch (e: Exception) { "Não consegui abrir a janela do painel: ${e.message}" }
            feito.countDown()
        }
        feito.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return r
    }

    /** Abre a janela do Jarvis na tela [t]. Null = abriu; texto = por que não. Na linha da tela. */
    private fun abrirJanela(app: Context, t: Tela): String? {
        whyNotNow()?.let { return "Tirei do painel: $it." }
        val display = (app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(t.id)
            ?: return "A tela do painel sumiu."
        return try {
            val dctx = app.createDisplayContext(display)
            val wm = dctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = PainelView(dctx)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE,
            )
            lp.title = "Jarvis no painel"
            wm.addView(v, lp)
            janela = v
            janelaWm = wm
            Registro.i(TAG, "janela do painel aberta na tela ${t.id} (${t.w}x${t.h}, ${t.dpi} dpi)")
            null
        } catch (e: Exception) {
            Registro.w(TAG, "a central não deixou abrir a janela na tela ${t.id}: ${e.javaClass.simpleName}: ${e.message}")
            "A central não deixou mostrar no painel."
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
            // v106: a janela do Jarvis no painel só fica parado em P
            try { Painel.guard() } catch (e: Exception) { }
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
