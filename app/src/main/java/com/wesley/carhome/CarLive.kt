package com.wesley.carhome

import android.content.Context
import android.os.SystemClock

/**
 * Velocidade, marcha, rotação, bateria e tanque quase na hora (pedido do Wesley, 12/12). Com o carro ligado e a tela
 * do Jarvis ou a janelinha do carro aparecendo, pede ao ajudante só esses números ("painel", umas seis perguntas ao
 * carro) a cada meio segundo; em P e parado, a cada segundo (v74). Uma leitura por vez: se uma demorar mais de meio segundo, a próxima espera o mesmo
 * tanto, então o ritmo cai sozinho e nada acumula. Com o carro desligado ou nada na tela, para.
 *
 * É também o vigia das leituras. Em 12/12 a velocidade ficou presa em 84 km/h até o app ser reaberto: o carro parou
 * de responder e o ajudante não foi reaberto. Agora, sem leitura boa por 6 s com o carro ligado, o ajudante é
 * reaberto e isso vai para o registro; a tela apaga o número velho ([STALE_MS]). A cada 10 minutos de uso, o
 * registro mostra quanto as leituras levaram.
 */
object CarLive {
    const val PERIOD_MS = 500L

    /**
     * Com o carro em P e parado, uma leitura por segundo basta (v74, pedido do Wesley): metade do trabalho para a
     * central, que já trabalha no limite na partida (fila de 26 nos 8 núcleos em 13/12, 10:12).
     */
    const val PARKED_PERIOD_MS = 1_000L

    /** v106: com a abertura aparecendo (ela tem de sumir na hora em que a marcha sai do P). */
    const val INTRO_PERIOD_MS = 250L
    private const val TIMEOUT_MS = 2_500

    /** Sem leitura nova há tanto tempo, com esta leitura rodando: o número fica apagado na tela. */
    const val STALE_MS = 5_000L

    /** O mesmo, quando só o vigia lê (a cada 5 s). */
    const val STALE_SLOW_MS = 15_000L

    /** Sem leitura boa há tanto tempo, com o carro ligado: reabre o ajudante. */
    const val RESTART_AFTER_MS = 6_000L

    private const val STATS_MS = 10 * 60_000L

    @Volatile private var thread: Thread? = null

    /** O carro está ligado (o vigia do carro avisa a cada leitura). */
    @Volatile var carOn = false

    /** A leitura a cada meio segundo está rodando agora. */
    val active: Boolean get() = thread != null

    /** Liga a leitura rápida, se for a hora (carro ligado e tela ou janelinha aparecendo). Pode chamar à vontade. */
    fun poke(ctx: Context) {
        val app = ctx.applicationContext
        if (!wanted(app)) return
        synchronized(this) {
            if (thread != null) return
            thread = Thread({ loop(app) }, "painel-rapido").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun wanted(app: Context): Boolean =
        carOn && (KeepAlive.screenVisible || CarBubble.showing || Painel.visible || Abertura.showing || OverlayService.cardShowing) &&
            Config(app).carEnabled

    /**
     * v90: com a aba Estrada aberta na tela, o painel traz também o ACC, a faixa e as luzes para a visão do carro
     * ("painel cena"); fora dela (o pop-up por cima do Waze, as outras abas), só o painel de sempre. v94: e com a tela do
     * painel de instrumentos aparecendo ([Painel.visible]).
     */
    internal fun panelCommand(): String =
        if ((KeepAlive.screenVisible && Abas.current == Abas.ESTRADA) || Painel.visible) "painel cena" else "painel"

    private fun loop(app: Context) {
        var lastOk = SystemClock.elapsedRealtime()
        var stalled = false
        var lastError = ""
        var parked = false
        // v85: o desligar já avisado ao vigia nesta volta, e se estava parado em P (para a chave da BYD)
        var offPoked = false
        var parkedForStart: Boolean? = null
        try {
            while (wanted(app)) {
                val t0 = SystemClock.elapsedRealtime()
                var carMs = -1L
                val ok = try {
                    val r = CarLink.request(app, panelCommand(), TIMEOUT_MS)
                    carMs = r.optLong("ms_carro", -1L)
                    val st = CarState(r)
                    val good = r.optBoolean("ok") && (st.speed != null || st.gear != null || st.engineRpm != null)
                    if (!good) lastError = r.optString("problema").ifBlank { r.optString("erro") }.ifBlank { "sem números do carro" }
                    if (good) {
                        parked = isParked(st.gear, st.speed)
                        // v85: o carro desligou: o vigia (a cada 5 s) confere já, antes de a BYD fechar o app (uns 2 s depois)
                        if (st.on == false && carOn && !offPoked) {
                            offPoked = true
                            CarWatch.checkNow(app)
                        } else if (st.on == true) {
                            offPoked = false
                        }
                        // v85: parou em P agora: a chave da BYD de inicialização automática, se ficou pendente
                        val p = CarWatch.parkedNow(st.gear, st.speed)
                        if (CarWatch.justParked(parkedForStart, p)) CarWatch.onParked(app)
                        if (p != null) parkedForStart = p
                    }
                    good
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    // v109 (auditoria EST-06): um erro do próprio app (não do carro) fica anotado
                    if (e !is CarException) Falhas.anota("leitura do painel", e)
                    false
                }
                val now = SystemClock.elapsedRealtime()
                val took = now - t0
                Stats.add(now, took, carMs, ok, parked)
                if (ok) {
                    if (stalled) Registro.i("carro", "a leitura do carro voltou depois de ${(now - lastOk) / 1000} s")
                    stalled = false
                    lastOk = now
                    CarBubble.onReading()
                } else if (now - lastOk >= RESTART_AFTER_MS) {
                    if (!stalled) {
                        stalled = true
                        Registro.w("carro", "a leitura do carro parou há ${(now - lastOk) / 1000} s ($lastError)")
                    }
                    // v106 (auditoria EST-02): com um comando em andamento (o ar esperando o carro confirmar), a fila do
                    // ajudante está ocupada; reabrir agora derrubaria o comando no meio
                    if (!CarLink.commandRunning()) CarLink.restart(app, "a leitura do carro parou ($lastError)")
                }
                Stats.lineIfDue(now)?.let { Registro.i("carro", it) }
                // v79: a plaquinha de velocidade (GPS rápido e a leitura do Waze) anda junto com a leitura do painel
                parte("plaquinha de velocidade") { Limite.tick(app, CarLink.live?.speed) }
                // v129: com o painel de instrumentos projetado, meio segundo mesmo em P (ele sai na hora em que a marcha sai do P)
                Thread.sleep(delayAfter(ok, took, parked && !Painel.visible, Abertura.showing))
            }
        } catch (e: InterruptedException) {
        } finally {
            synchronized(this) { thread = null }
            parte("plaquinha de velocidade (parar)") { Limite.idle(app) }
        }
    }

    /** Em P e parado (a marcha e a velocidade da última leitura boa). */
    internal fun isParked(gear: String?, speed: Double?): Boolean = gear == "P" && (speed ?: 0.0) < 1.0

    /**
     * Quanto esperar até a próxima leitura: meio segundo (1 s em P) menos o que esta levou. Se levou mais que isso,
     * espera o mesmo tanto (com o carro lento, o ritmo cai pela metade); se falhou, 1 s.
     */
    internal fun delayAfter(ok: Boolean, tookMs: Long, parked: Boolean = false, intro: Boolean = false): Long {
        // v106: com a abertura na tela, 4 leituras por segundo mesmo em P (ela some na hora em que a marcha sai do P)
        val period = if (intro) INTRO_PERIOD_MS else if (parked) PARKED_PERIOD_MS else PERIOD_MS
        return when {
            !ok -> 1_000L
            tookMs >= period -> tookMs.coerceAtMost(5_000L)
            else -> period - tookMs
        }
    }

    /** O tempo das leituras, para o registro a cada 10 minutos de uso: assim dá para ver no carro quanto custam. */
    internal object Stats {
        private var since = 0L
        private var count = 0
        private var fails = 0
        private var sum = 0L
        private var max = 0L
        private var carSum = 0L
        private var carCount = 0
        private var parkedCount = 0

        @Synchronized
        fun add(now: Long, tookMs: Long, carMs: Long, ok: Boolean, parked: Boolean = false) {
            if (count == 0 && fails == 0) since = now
            if (ok) {
                count++
                if (parked) parkedCount++
                sum += tookMs
                if (tookMs > max) max = tookMs
                if (carMs >= 0) {
                    carSum += carMs
                    carCount++
                }
            } else {
                fails++
            }
        }

        /** A linha do registro, se já passaram 10 minutos desde a primeira leitura contada (e zera a conta). */
        @Synchronized
        fun lineIfDue(now: Long): String? {
            if (count + fails == 0 || now - since < STATS_MS) return null
            val min = (now - since) / 60_000L
            val avg = if (count > 0) sum / count else 0L
            val car = if (carCount > 0) " (${carSum / carCount} ms no carro)" else ""
            val inP = if (parkedCount > 0) " ($parkedCount em P, uma por segundo)" else ""
            val line = "leitura do painel nos últimos $min min: $count leituras$inP, média de $avg ms$car, máxima de $max ms, " +
                when (fails) {
                    0 -> "nenhuma falhou"
                    1 -> "1 falhou"
                    else -> "$fails falharam"
                }
            since = 0L
            count = 0
            fails = 0
            sum = 0L
            max = 0L
            carSum = 0L
            carCount = 0
            parkedCount = 0
            return line
        }
    }
}
