package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/**
 * Vigia do carro, rodando junto com o serviço fixo do app:
 * - a cada 5 s lê o básico (ligado, janelas, portas) e a cada minuto lê tudo (para a barra de cima); velocidade,
 *   rotação, bateria e tanque para a tela vêm do [CarLive], a cada meio segundo;
 * - quando o carro é desligado com janela aberta, avisa e oferece fechar; com o porta-malas ou o capô
 *   aberto, avisa. Nada é acionado sem você dizer sim.
 * Sem o ajudante do carro (ADB desligado), tenta de novo a cada minuto.
 */
object CarWatch {
    private const val FAST_MS = 5_000L
    private const val SLOW_MS = 60_000L
    private const val WARN_GAP_MS = 5 * 60_000L

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var wasOn: Boolean? = null
    @Volatile private var lastFullAt = 0L
    @Volatile private var lastWarnAt = 0L
    @Volatile private var noPowerLogged = false
    @Volatile private var fails = 0

    fun start(ctx: Context) {
        if (thread != null) return
        val app = ctx.applicationContext
        val t = HandlerThread("vigia-carro").also { it.start() }
        thread = t
        handler = Handler(t.looper).also { h ->
            // central recém-ligada: deixa ela terminar de ligar antes de abrir o ajudante; acordando (ou o app reaberto
            // para destravar o volante), começa em 1 s e com a leitura curta, para a ré em casa já ser vista (registro
            // de 11/12, 21:33: ligou o carro e já engatou a ré). A leitura completa fica para uns 10 s depois.
            val justBooted = android.os.SystemClock.elapsedRealtime() < 3 * 60_000L
            lastFullAt = android.os.SystemClock.elapsedRealtime() - SLOW_MS + 10_000L
            h.postDelayed({ tick(app) }, if (justBooted) 20_000L else 1_000L)
        }
    }

    private fun tick(app: Context) {
        // a velocidade, a rotação, a bateria e o tanque da tela e da janelinha vêm do CarLive (a cada meio segundo)
        var next = FAST_MS
        try {
            val cfg = Config(app)
            if (!cfg.carEnabled) {
                next = SLOW_MS
                // funções do carro desligadas: fecha o ajudante, se ele estiver aberto
                FlashWatch.carOn = false
                CarLive.carOn = false
                CarBubble.car(app, false)
                if (wasOn != null) {
                    wasOn = null
                    CarLink.stop(app)
                }
            } else {
                // pelo relógio desde que a central ligou: o horário do carro pode pular (em 12/12 voltou uma hora)
                val now = android.os.SystemClock.elapsedRealtime()
                // lendo a luz alta (sinal de luz = sim): a leitura completa, mais demorada, espera
                val full = now - lastFullAt >= SLOW_MS && !FlashYes.active
                val r = CarLink.request(app, if (full) "ler" else "resumo", 15_000)
                fails = 0
                if (full) lastFullAt = now
                val s = CarState(r)
                if (!s.hasData) next = SLOW_MS
                check(app, cfg, s)
                if (s.hasData) {
                    try { GateAuto.onCar(app, cfg, s) } catch (e: Exception) { }
                    try { AutoApp.onCar(app, cfg, s) } catch (e: Exception) { }
                    // perto de casa: a cada segundo, para a ré abrir o portão na hora
                    if (GateAuto.wantsFast()) next = 1_000L
                }
            }
        } catch (e: Exception) {
            if (wasOn == true) {
                // carro ligado: tenta de novo logo e, na segunda falha seguida, reabre o ajudante (antes esperava um
                // minuto e não reabria; em 12/12 a velocidade ficou presa em 84 km/h)
                next = FAST_MS
                if (++fails >= 2) CarLink.restart(app, "o vigia do carro ficou sem resposta (${e.message})")
            } else {
                next = SLOW_MS
            }
        }
        CarLive.poke(app)
        handler?.postDelayed({ tick(app) }, next)
    }

    private fun check(app: Context, cfg: Config, s: CarState) {
        val on = s.on
        if (on == null) {
            if (!noPowerLogged && s.hasData) {
                noPowerLogged = true
                Registro.w("carro", "o carro não informa se está ligado: sem aviso de janela aberta ao desligar")
            }
            return
        }
        val was = wasOn
        wasOn = on
        FlashWatch.carOn = on
        CarLive.carOn = on
        CarBubble.car(app, on)
        if (was == true && !on) {
            Registro.i("carro", "carro desligado; janelas ${s.windows}, portas ${s.doors}")
            if (cfg.carWarnOff) warn(app, s)
        }
    }

    /** Monta o aviso de "desligou com algo aberto" e pergunta se fecha as janelas. */
    private fun warn(app: Context, s: CarState) {
        if (System.currentTimeMillis() - lastWarnAt < WARN_GAP_MS) return
        val open = s.openWindows(min = 5)
        val others = listOfNotNull(
            if (s.doors.getOrNull(5) == 1) "o porta-malas" else null,
            if (s.doors.getOrNull(4) == 1) "o capô" else null,
        )
        if (open.isEmpty() && others.isEmpty()) return
        lastWarnAt = System.currentTimeMillis()
        val text = warningText(open, others)
        Registro.i("carro", "aviso: $text")
        Brain.reload(app)
        if (open.isNotEmpty()) {
            Brain.askConfirm(text, close = true) { CarVoice.windows(app, keyFor(open), "fechar", null) }
        }
        Handler(Looper.getMainLooper()).post { OverlayService.ask(app, text) }
    }

    /** "Ficou aberta a janela do motorista. Quer que eu feche?" e companhia. */
    fun warningText(open: List<Int>, others: List<String>): String {
        val parts = mutableListOf<String>()
        if (open.isNotEmpty()) {
            val name = CarState.windowsName(open)
            val plural = open.size > 1
            parts += "Atenção: " + (if (plural) "ficaram abertas $name." else "ficou aberta $name.")
        }
        if (others.isNotEmpty()) {
            val start = if (parts.isEmpty()) "Atenção: " else ""
            parts += start + CarState.joinPt(others).replaceFirstChar { c -> if (start.isEmpty()) c.uppercaseChar() else c } +
                (if (others.size > 1) " estão abertos." else " está aberto.")
        }
        if (open.isNotEmpty()) parts += if (open.size > 1) "Quer que eu feche as janelas?" else "Quer que eu feche a janela?"
        return parts.joinToString(" ")
    }

    /** As janelas abertas como o nome que [CarVoice.windows] entende. */
    private fun keyFor(open: List<Int>): String =
        CarVoice.WHICH.entries.firstOrNull { it.value == open.sorted() }?.key ?: "todas"
}
