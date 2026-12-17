package com.wesley.carhome

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A abertura do Mark 100 (v100, pedido do Wesley em 15/12): quando o carro liga, o Jarvis aparece sozinho por cima da
 * tela, por uns 3 segundos, com a bolinha acendendo dentro de um mostrador, o nome, o "Mark" da versão e "sistemas
 * online" falado. Depois some e a tela de antes continua (é uma janela por cima, não abre o app).
 *
 * Só na partida de verdade: não quando a central reabre o app com o carro ligado, nem duas vezes em 20 minutos. Não
 * aparece fora do P e some na hora se a marcha sair do P: ao ligar em casa ele costuma já engatar a ré, e a câmera de ré
 * não pode ficar coberta. A abertura da própria BYD continua igual.
 */
object Abertura {
    const val DURATION_MS = 2_900L
    /** A voz fala no meio da animação (quando a bolinha acende). */
    private const val VOICE_AT_MS = 1_250L
    /** Uma partida com menos que isto desde a última abertura não abre de novo. */
    const val MIN_GAP_MS = 20 * 60_000L
    /** O app reaberto até isto depois de o carro ser visto ligado não é partida. */
    const val RESTART_ON_MS = 3 * 60_000L
    const val LINE = "Sistemas online."

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var view: AberturaView? = null
    private var voice: Voice? = null

    /** A frase desta abertura saiu direto pela voz embutida (sem um [Voice]): para parar junto se ela sumir antes. */
    private var localSpeech = false

    /** A abertura está na tela agora (o [CarLive] lê o carro rápido para ela sumir se a marcha sair do P). */
    val showing: Boolean get() = view != null

    /**
     * A primeira leitura com o carro ligado é uma partida de verdade? [was] = o vigia já tinha visto o carro (null = app
     * recém-aberto); [seenOnAt] = quando o carro foi visto ligado pela última vez antes desta leitura (relógio desde que a
     * central ligou; 0 = desligar visto).
     */
    internal fun realStart(was: Boolean?, on: Boolean, seenOnAt: Long, now: Long): Boolean =
        on && was != true && (was == false || !KeepAlive.recentWithin(seenOnAt, now, RESTART_ON_MS))

    /** Pode abrir agora: ligada em Configurações, longe da última abertura, parado em P. */
    /** v106: sem leitura nova da marcha há mais que isso, a abertura some (na dúvida, a câmera de ré fica livre). */
    const val STALE_MS = 1_200L
    /** O tempo de a primeira leitura rápida chegar, logo depois de aparecer. */
    const val GRACE_MS = 1_500L

    internal fun allowed(on: Boolean, lastAt: Long, now: Long, gear: String?, speed: Double?): Boolean =
        on && (now - lastAt !in 0 until MIN_GAP_MS) && gear == "P" && (speed ?: 0.0) < 1.0

    /** Chamado pelo vigia na primeira leitura de uma partida de verdade. */
    fun onCarStart(ctx: Context, s: CarState) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val now = System.currentTimeMillis()
        if (!allowed(cfg.introOn, cfg.introAt, now, s.gear, s.speed)) {
            if (cfg.introOn && s.gear != "P") Registro.i("abertura", "o carro ligou fora do P (${s.gear ?: "sem marcha"}): sem abertura")
            return
        }
        if (!Settings.canDrawOverlays(app)) return
        cfg.introAt = now
        main.post { show(app) }
    }

    /**
     * Mostra a abertura (também pelo botão de teste em Configurações, [test]: aí não some por falta de leitura do carro).
     * Chame na thread da tela.
     */
    fun show(ctx: Context, test: Boolean = false) {
        val app = ctx.applicationContext
        if (view != null) return
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = AberturaView(app, markOf(app))
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            wm.addView(v, p)
        } catch (e: Exception) {
            Registro.w("abertura", "não consegui aparecer por cima: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        view = v
        Registro.i("abertura", "Mark ${markOf(app)}: abertura na partida")
        try { CarLive.poke(app) } catch (e: Exception) { }
        // v107 (auditoria EST-09): com a voz embutida, a abertura não carrega a voz na partida (uns 3 s de processador na hora
        // mais pesada da central): fala a frase já gravada (fica gravada depois da primeira vez que a voz carrega) ou a voz
        // já carregada; sem nenhuma das duas, fica sem a fala desta vez. Com a voz da central, como antes.
        val embedded = try { Config(app).embeddedVoice } catch (e: Throwable) { true }
        val vc = if (embedded) null else try { Voice(app) } catch (e: Throwable) { null }
        voice = vc
        localSpeech = false
        main.postDelayed({
            if (view !== v) return@postDelayed
            when {
                vc != null -> vc.speak(LINE, "abertura", flush = true)
                LocalTts.ready || LocalTts.recorded(app, LINE) -> {
                    localSpeech = true
                    try { LocalTts.speak(app, LINE, flush = true) { } } catch (e: Throwable) { }
                }
                else -> Registro.i("abertura", "sem a fala desta vez: a voz embutida ainda não carregou (a frase fica gravada para as próximas)")
            }
        }, VOICE_AT_MS)
        main.postDelayed({ close(app, v, "fim") }, DURATION_MS)
        // a marcha saiu do P (ré, D) ou o carro andou: some na hora. v106: na dúvida, some também: enquanto ela aparece o
        // painel lê a marcha 4 vezes por segundo, e sem leitura nova há mais de 1,2 s ela não fica tapando a câmera de ré
        val shownAt = SystemClock.elapsedRealtime()
        val watch = object : Runnable {
            override fun run() {
                if (view !== v) return
                val s = CarNow.latest()
                val now = SystemClock.elapsedRealtime()
                val age = s?.let { CarNow.ageMs(it, now) } ?: Long.MAX_VALUE
                if (age < 5_000L && (s!!.gear != null && s.gear != "P" || (s.speed ?: 0.0) >= 1.0)) {
                    close(app, v, "a marcha saiu do P (${s.gear})")
                    return
                }
                if (!test && age > STALE_MS && now - shownAt > GRACE_MS) {
                    close(app, v, "sem leitura nova da marcha")
                    return
                }
                main.postDelayed(this, 100L)
            }
        }
        main.postDelayed(watch, 100L)
    }

    private fun close(app: Context, v: AberturaView, why: String) {
        if (view !== v) return
        view = null
        try { (app.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (e: Exception) { }
        if (why != "fim") {
            voice?.stop()
            if (localSpeech) try { LocalTts.stop() } catch (e: Throwable) { }
            Registro.i("abertura", "sumiu antes do fim: $why")
        }
        // a voz termina a frase e é liberada depois
        val vc = voice
        voice = null
        main.postDelayed({ vc?.shutdown() }, 4_000L)
    }

    /** O "Mark" é o número da versão instalada (a 100 é o Mark 100). */
    internal fun markOf(ctx: Context): Int = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
        if (code > 1) code else 100
    } catch (e: Exception) {
        100
    }
}

/**
 * O desenho da abertura, quadro a quadro pelo tempo desde que apareceu: o fundo escurece, um mostrador de 60 traços se
 * acende em volta, a bolinha nasce no meio com um clarão, e o nome, o Mark e "sistemas online" (digitado) entram ao
 * lado (deitada) ou embaixo (em pé). No fim tudo some junto.
 */
class AberturaView(ctx: Context, private val mark: Int) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private fun font(id: Int): Typeface? = try { context.resources.getFont(id) } catch (e: Exception) { null }
    private val light = font(R.font.fira_sans_light)
    private val regular = font(R.font.fira_sans_regular)
    private val semibold = font(R.font.fira_sans_semibold)

    private val bg = ctx.getColor(R.color.bg)
    private val ciano = ctx.getColor(R.color.ciano)
    private val textColor = ctx.getColor(R.color.text)
    private val muted = ctx.getColor(R.color.muted)
    private val line = ctx.getColor(R.color.contorno)

    private val orb = OrbArt(ctx)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arc = RectF()
    private val start = SystemClock.uptimeMillis()

    /** Para os testes: desenha o quadro deste instante (ms desde o começo). */
    internal var frozenMs: Long? = null

    private fun clamp01(v: Float) = v.coerceIn(0f, 1f)
    private fun ramp(ms: Float, from: Float, to: Float) = clamp01((ms - from) / (to - from))
    private fun easeOut(x: Float) = 1f - (1f - x) * (1f - x) * (1f - x)
    private fun easeOutBack(x: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        return 1f + c3 * (x - 1f) * (x - 1f) * (x - 1f) + c1 * (x - 1f) * (x - 1f)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val ms = (frozenMs ?: (SystemClock.uptimeMillis() - start)).toFloat()
        val total = Abertura.DURATION_MS.toFloat()
        // tudo some junto nos últimos 450 ms
        val out = 1f - ramp(ms, total - 450f, total)
        val wide = w > h * 1.2f

        // o fundo: escurece rápido, quase opaco
        fill.color = bg
        fill.alpha = (235 * ramp(ms, 0f, 260f) * out).toInt()
        c.drawRect(0f, 0f, w, h, fill)

        // o mostrador: à esquerda do meio (deitada) ou em cima (em pé)
        val dialR = if (wide) min(h * 0.30f, w * 0.17f) else min(w * 0.30f, h * 0.17f)
        val cx = if (wide) w * 0.36f else w / 2f
        val cy = if (wide) h / 2f else h * 0.36f

        // o anel se desenha em volta, de cima no sentido do relógio
        val ringP = easeOut(ramp(ms, 120f, 720f))
        if (ringP > 0f) {
            arc.set(cx - dialR, cy - dialR, cx + dialR, cy + dialR)
            stroke.color = ciano
            stroke.alpha = (150 * out).toInt()
            stroke.strokeWidth = dp(2f)
            c.drawArc(arc, -90f, 360f * ringP, false, stroke)
        }
        // os 60 traços: acendem um a um, como um ponteiro varrendo o mostrador
        for (i in 0 until 60) {
            val litAt = 280f + i * 8f
            val lit = ramp(ms, litAt, litAt + 120f)
            val major = i % 5 == 0
            val a = Math.toRadians((i * 6 - 90).toDouble())
            val r0 = dialR + dp(10f)
            val r1 = dialR + dp(if (major) 24f else 17f)
            stroke.strokeWidth = dp(if (major) 3f else 2f)
            stroke.color = if (lit > 0f) ciano else line
            stroke.alpha = ((if (lit > 0f) 90 + 165 * lit else 70f * ramp(ms, 100f, 400f)) * out).toInt().coerceIn(0, 255)
            c.drawLine(
                cx + (r0 * cos(a)).toFloat(), cy + (r0 * sin(a)).toFloat(),
                cx + (r1 * cos(a)).toFloat(), cy + (r1 * sin(a)).toFloat(), stroke,
            )
        }

        // a bolinha nasce no meio (com um pouco de mola) e pulsa enquanto a voz fala
        val grow = easeOutBack(ramp(ms, 700f, 1_200f))
        if (grow > 0f) {
            val speaking = ms in 1_250f..2_350f
            val t = ms / 1000f
            val energy = if (speaking) JarvisOrbView.speech(t) else 0.2f
            // a camada só em volta da bolinha (a tela inteira pesaria a cada quadro)
            val box = dialR * 1.3f
            c.saveLayerAlpha(cx - box, cy - box, cx + box, cy + box, (255 * out).toInt())
            orb.draw(c, cx, cy, dialR * 0.58f, if (speaking) OrbArt.Mode.SPEAKING else OrbArt.Mode.IDLE, energy, t, grow.coerceAtLeast(0.01f))
            c.restore()
        }
        // o clarão: um anel que se abre quando ela acende
        val flash = ramp(ms, 1_120f, 1_520f)
        if (flash > 0f && flash < 1f) {
            stroke.color = ciano
            stroke.alpha = (220 * (1f - flash) * out).toInt()
            stroke.strokeWidth = dp(6f) * (1f - flash) + dp(1f)
            c.drawCircle(cx, cy, dialR * (0.6f + 0.9f * easeOut(flash)), stroke)
        }

        // os textos: o nome, o Mark e "sistemas online" (digitado)
        val nameSize = if (wide) min(dp(64f), h * 0.14f) else min(dp(56f), w * 0.13f)
        val markSize = nameSize * 0.42f
        val statusSize = nameSize * 0.34f
        val tx: Float
        val ty: Float
        val align: Paint.Align
        if (wide) {
            tx = cx + dialR + dp(64f)
            ty = cy - nameSize * 0.15f
            align = Paint.Align.LEFT
        } else {
            tx = w / 2f
            ty = cy + dialR + dp(40f) + nameSize
            align = Paint.Align.CENTER
        }
        val nameIn = easeOut(ramp(ms, 950f, 1_350f))
        if (nameIn > 0f) {
            text.textAlign = align
            text.typeface = semibold
            text.textSize = nameSize
            text.color = textColor
            text.alpha = (255 * nameIn * out).toInt()
            text.letterSpacing = 0.04f
            c.drawText("Jarvis", tx + (if (wide) dp(18f) * (1f - nameIn) else 0f), ty, text)
        }
        val markIn = easeOut(ramp(ms, 1_150f, 1_550f))
        if (markIn > 0f) {
            text.typeface = regular
            text.textSize = markSize
            text.color = ciano
            text.alpha = (255 * markIn * out).toInt()
            text.letterSpacing = 0.12f
            c.drawText("Mark $mark", tx, ty + markSize * 1.55f, text)
        }
        // "sistemas online": uma letra a cada 32 ms, com um ponto aceso na frente
        val status = "sistemas online"
        val typed = ((ms - 1_450f) / 32f).toInt().coerceIn(0, status.length)
        if (typed > 0) {
            text.typeface = light
            text.textSize = statusSize
            text.color = muted
            text.alpha = (255 * out).toInt()
            text.letterSpacing = 0.02f
            val sy = ty + markSize * 1.55f + statusSize * 1.9f
            val shown = status.substring(0, typed)
            val dotR = statusSize * 0.22f
            if (align == Paint.Align.LEFT) {
                fill.color = ciano
                fill.alpha = (255 * out).toInt()
                c.drawCircle(tx + dotR, sy - statusSize * 0.32f, dotR, fill)
                c.drawText(shown, tx + dotR * 2f + dp(10f), sy, text)
            } else {
                c.drawText(shown, tx, sy, text)
            }
        }

        if (frozenMs == null && ms < total && ValueAnimator.areAnimatorsEnabled()) postInvalidateOnAnimation()
        else if (frozenMs == null && ms < total) postInvalidateDelayed(max(16L, (total - ms).toLong() / 4))
    }
}
