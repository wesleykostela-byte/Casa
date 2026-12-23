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
    /** v106: o ritmo com o carro desligado há mais de 2 minutos. */
    private const val OFF_MS = 15_000L

    /** v117 (auditoria EST2-02): desligado há mais de 2 minutos: entre as leituras de 15 s, só a leve a cada 5 s. */
    @Volatile private var offQuiet = false
    /** Quando foi a última leitura normal (relógio desde que a central ligou). */
    @Volatile private var lastOffTickAt = 0L
    @Volatile private var offSince = 0L
    private const val WARN_GAP_MS = 5 * 60_000L

    private var thread: HandlerThread? = null
    @Volatile private var handler: Handler? = null
    @Volatile private var wasOn: Boolean? = null
    @Volatile private var lastFullAt = 0L
    @Volatile private var lastWarnAt = 0L
    @Volatile private var noPowerLogged = false
    @Volatile private var fails = 0
    @Volatile private var lastOdo = -1
    /** Estava parado em P na leitura anterior (null = ainda não sei); para a chave da BYD na hora de parar (v85). */
    @Volatile private var wasParked: Boolean? = null
    /** Quando o "carro ligado" foi guardado no disco pela última vez (v85). */
    @Volatile private var seenOnSavedAt = 0L

    @Volatile private var appCtx: Context? = null
    /** A conferência é sempre este mesmo objeto: nunca há duas na fila (v85, por causa do [checkNow]). */
    private val tickRunnable = Runnable { appCtx?.let { tick(it) } }
    /** O painel pediu para conferir já (viu o carro desligar) enquanto uma conferência rodava. */
    @Volatile private var checkSoon = false

    fun start(ctx: Context) {
        if (thread != null) return
        val app = ctx.applicationContext
        appCtx = app
        val t = HandlerThread("vigia-carro").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        // central recém-ligada: deixa ela terminar de ligar antes de abrir o ajudante; acordando (ou o app reaberto
        // para destravar o volante), começa em 1 s e com a leitura curta, para a ré em casa já ser vista (registro
        // de 11/12, 21:33: ligou o carro e já engatou a ré). A leitura completa fica para uns 10 s depois.
        // v121 (pedido do Wesley em 19/12: "depois que o app liga e eu dou sinal de luz, demora para aceitar"): com a central
        // recém-ligada, a primeira leitura vem em 5 s (eram 20 s, e até lá os dois sinais não eram vistos), e a completa,
        // com o hodômetro que libera a posição guardada de casa para o portão, logo na segunda (uns 5 s depois)
        val justBooted = android.os.SystemClock.elapsedRealtime() < 3 * 60_000L
        lastFullAt = android.os.SystemClock.elapsedRealtime() - SLOW_MS + 4_000L
        schedule(if (justBooted) 5_000L else 1_000L)
    }

    /** Agenda a próxima conferência (tirando a que estiver na fila: uma só por vez). */
    private fun schedule(delayMs: Long) {
        val h = handler ?: return
        synchronized(this) {
            h.removeCallbacks(tickRunnable)
            h.postDelayed(tickRunnable, if (checkSoon) 0L else delayMs)
        }
    }

    /**
     * Confere o carro agora (v85): o painel (a cada meio segundo) viu o carro desligar. A BYD fecha o app uns 2 s depois
     * de desligar o carro e o vigia (a cada 5 s) perdia o desligar: em 13/12 o "carro desligado" só foi visto em 3 das 9
     * vezes, e o aviso de janela aberta não vinha.
     */
    fun checkNow(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
        val h = handler ?: return
        synchronized(this) {
            checkSoon = true
            h.removeCallbacks(tickRunnable)
            h.post(tickRunnable)
        }
    }

    private fun tick(app: Context) {
        // esta conferência atende um pedido de "conferir já" que tenha chegado antes dela
        checkSoon = false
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
                // v117 (segunda auditoria, EST2-02): desligado há mais de 2 minutos, a leitura completa sai a cada 15 s, mas a
                // cada 5 s vai só o "painel" (leve), para ver a partida sem esperar 15 s quando o aviso do sistema não vem
                // (com a central já acordada, por exemplo depois de carregar)
                if (offQuiet && now - lastOffTickAt < OFF_MS) {
                    val p = try { CarState(CarLink.request(app, "painel", 3_000)) } catch (e: Exception) { null }
                    if (p?.on != true) {
                        try { CarLive.poke(app) } catch (e: Exception) { }
                        schedule(FAST_MS)
                        return
                    }
                    Registro.i("carro", "partida vista pela leitura leve (o aviso do sistema não veio)")
                }
                lastOffTickAt = now
                // lendo a luz alta (sinal de luz = sim): a leitura completa, mais demorada, espera
                val full = now - lastFullAt >= SLOW_MS && !FlashYes.active
                val r = CarLink.request(app, if (full) "ler" else "resumo", 15_000)
                fails = 0
                if (full) lastFullAt = now
                val s = CarState(r)
                if (!s.hasData) next = SLOW_MS
                // o hodômetro guardado: a trava do portão sem GPS confere se o carro andou desde a última posição (v77)
                s.odometer?.let { if (it != lastOdo) { lastOdo = it; cfg.lastOdo = it } }
                check(app, cfg, s)
                // a conta da viagem (aba Viagem): tempo, motor, EV x HEV, hodômetro e tanque
                if (s.hasData) parte("viagem") { Viagem.onReading(app, s, full) }
                // v100: a autonomia até o destino (o posto no caminho), na leitura completa (o tanque vem nela)
                if (s.hasData && full && s.on == true) parte("posto no caminho") { PostoNoCaminho.onReading(app, cfg, s) }
                // v101: o estado do carro para o app do celular (a cada minuto ligado)
                if (s.hasData) parte("celular") { Celular.onReading(app, s) }
                // a última hora (a cada 10 s) e os pneus (a cada 2 horas), para as abas Última hora e Pneus
                if (s.hasData) {
                    val newest = listOfNotNull(CarLink.live, CarLink.full)
                    parte("última hora") {
                        UltimaHora.onReading(
                            app, s,
                            battery = newest.filter { it.battery != null }.maxByOrNull { it.gotAt }?.battery,
                            fuel = newest.filter { it.fuel != null }.maxByOrNull { it.gotAt }?.fuel,
                        )
                    }
                    if (full) parte("pneus") { PneusLog.onReading(app, s) }
                }
                if (s.hasData) {
                    parte("portão na ré") { GateAuto.onCar(app, cfg, s) }
                    // v93: a saída de casa começa a 200 m de casa (o portão fica para trás)
                    parte("saída de casa") { SaidaDeCasa.maybeRun(app, "a 200 m de casa") }
                    parte("app de radar") { AutoApp.onCar(app, cfg, s) }
                    // v87: andando, a captura do ACC (a cada segundo, numa linha própria)
                    parte("captura do ACC") { AccCaptura.onCar(app, cfg, s) }
                    // perto de casa: a cada segundo, para a ré abrir o portão na hora
                    if (GateAuto.wantsFast()) next = 1_000L
                }
                // v106 (auditoria EST-07): desligado há mais de 2 minutos (a central acordada, carregando), lê a cada 15 s em vez
                // de 5 s; a partida chega pelo aviso do sistema ([BootReceiver] chama [checkNow]) e a leitura volta ao normal
                if (s.on == false) {
                    if (offSince == 0L) offSince = now
                    // v117: em vez de dormir 15 s, a próxima é a leve de 5 s (veja [offQuiet])
                    offQuiet = now - offSince >= 2 * 60_000L && next == FAST_MS && !Brain.hasQuestion()
                } else {
                    offSince = 0L
                    offQuiet = false
                }
            }
        } catch (e: Exception) {
            // v106 (auditoria EST-06): um erro do próprio app (não do carro) fica anotado
            if (e !is CarException) Falhas.anota("vigia", e)
            if (wasOn == true) {
                // carro ligado: tenta de novo logo e, na segunda falha seguida, reabre o ajudante (antes esperava um
                // minuto e não reabria; em 12/12 a velocidade ficou presa em 84 km/h)
                next = FAST_MS
                // v118 (auditoria EST-02): não no meio de um comando (o ar, as janelas): a demora é dele
                if (++fails >= 2 && !CarLink.commandRunning()) CarLink.restart(app, "o vigia do carro ficou sem resposta (${e.message})")
            } else {
                next = SLOW_MS
            }
        }
        try { CarLive.poke(app) } catch (e: Exception) { }
        schedule(next)
    }

    /** Tanto tempo depois de o carro ser visto ligado, a primeira leitura "desligado" do app reaberto conta como desligar (v85). */
    const val RESTART_OFF_MS = 90_000L

    /**
     * O app reabriu (a BYD fecha o app ao desligar o carro) e a primeira leitura diz desligado: o carro estava ligado há
     * pouco ([seenOnAt], pelo relógio desde que a central ligou)? Então foi desligado agora e o aviso vale (v85).
     */
    internal fun offAfterRestart(was: Boolean?, on: Boolean, seenOnAt: Long, now: Long): Boolean =
        was == null && !on && KeepAlive.recentWithin(seenOnAt, now, RESTART_OFF_MS)

    /** Parado em P (menos de 3 km/h), pela marcha e velocidade; null = sem a marcha. */
    internal fun parkedNow(gear: String?, speed: Double?): Boolean? = if (gear == null) null else gear == "P" && (speed ?: 0.0) < 3.0

    /** Acabou de parar em P (antes andando ou fora de P)? A primeira leitura do app não conta. */
    internal fun justParked(before: Boolean?, now: Boolean?): Boolean = before == false && now == true

    @Volatile private var lastParkedTrigger = 0L

    /**
     * Parou em P (pelo vigia ou pelo painel): a chave da inicialização automática da BYD, se ficou pendente depois de uma
     * atualização, só pode ser desligada assim (v85; em 13/12 a única parada em P, no posto, passou sem conferir). No
     * máximo uma vez a cada 10 s, mesmo vista pelos dois.
     */
    internal fun onParked(app: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            if (KeepAlive.recentWithin(lastParkedTrigger, now, 10_000L)) return
            lastParkedTrigger = now
        }
        try { InicioAutomatico.maybeRun(app, "parou em P") } catch (e: Throwable) { }
        try { SaidaDeCasa.onParked(app) } catch (e: Throwable) { }
    }

    private fun seenOnAt(app: Context): Long = try { Config.prefsOf(app).getLong(KEY_SEEN_ON, 0L) } catch (e: Exception) { 0L }

    private fun clearSeenOn(app: Context) {
        seenOnSavedAt = 0L
        try { Config.prefsOf(app).edit().remove(KEY_SEEN_ON).commit() } catch (e: Exception) { }
    }

    private const val KEY_SEEN_ON = "v85_serv_carro_visto_ligado"

    private fun check(app: Context, cfg: Config, s: CarState) {
        val on = s.on
        if (on == null) {
            if (!noPowerLogged && s.hasData) {
                noPowerLogged = true
                Registro.w("carro", "o carro não informa se está ligado: sem aviso de janela aberta ao desligar")
            }
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        var was = wasOn
        // v85: a BYD fechou o app logo depois de desligar o carro, antes de o vigia ver: a primeira leitura do app reaberto
        // diz desligado, e o carro estava ligado há menos de 90 s. Vale como o desligar (uma vez só).
        if (was == null && !on && offAfterRestart(was, on, seenOnAt(app), now)) {
            was = true
            Registro.i("carro", "o carro foi desligado enquanto a central fechava o app (visto ao reabrir)")
        }
        // v100: quando o carro tinha sido visto ligado antes desta leitura (a abertura só na partida de verdade)
        val prevSeenOn = if (on && was != true) seenOnAt(app) else 0L
        wasOn = on
        FlashWatch.carOn = on
        CarLive.carOn = on
        CarBubble.car(app, on)
        // v85: ligado, guardado no disco (no máximo a cada 20 s) para o desligar não se perder quando a BYD fechar o app
        if (on && !KeepAlive.recentWithin(seenOnSavedAt, now, 20_000L)) {
            seenOnSavedAt = now
            try { Config.prefsOf(app).edit().putLong(KEY_SEEN_ON, now).apply() } catch (e: Exception) { }
        }
        // v85: parou em P agora (a chave da BYD de inicialização automática, se ficou pendente)
        val parked = parkedNow(s.gear, s.speed)
        // v116 (auditoria USO2-01): parado em casa (para o portão pelo sinal de luz saber que é "saindo de casa")
        if (on) try { HomeWatch.onCarReading(app, s.gear, s.speed) } catch (e: Exception) { }
        if (justParked(wasParked, parked)) onParked(app)
        if (parked != null) wasParked = parked
        // v106: desde quando está ligado (o portão pelo sinal de luz vale nos primeiros minutos, saindo de casa)
        if (on && was != true) CarNow.onAt = android.os.SystemClock.elapsedRealtime()
        if (!on) CarNow.onAt = 0L
        // v78: a saída de casa confere uns 20 s depois de ligar
        if (on && was != true) SaidaDeCasa.carOn(app)
        if (on && was != true) try { Celular.onCarOn(app) } catch (e: Exception) { }
        // v130: a rota que ficou no meio (o posto, o almoço, o app fechado pela central) continua na partida; ao desligar (ou
        // com o app reaberto com o carro já desligado), ela fica guardada
        if (on && was != true) parte("rota na partida") { Navegador.onCarOn(app) }
        if (!on && was != false) parte("rota no desligar") { Navegador.onCarOff(app) }
        if (!on) SaidaDeCasa.carOff()
        // v100: a abertura do Mark 100, só na partida de verdade (não no app reaberto com o carro ligado)
        if (Abertura.realStart(was, on, prevSeenOn, now)) {
            try { Abertura.onCarStart(app, s) } catch (e: Exception) { Falhas.anota("abertura", e) }
        }
        // v100: o pneu perdendo pressão aos poucos, uns 40 s depois de ligar (depois da abertura e do alerta do carro)
        if (on && was != true) leakCheckAt = now + LEAK_DELAY_MS
        if (!on) leakCheckAt = 0L
        if (was == true && !on) {
            // primeiro apaga o "ligado" do disco: se a BYD fechar o app agora, o app reaberto não avisa de novo
            clearSeenOn(app)
            // v101: o celular fica sabendo já (a BYD fecha o app uns 2 s depois)
            parte("celular no desligar") { Celular.onCarOff(app) }
            Registro.i("carro", "carro desligado; janelas ${s.windows}, portas ${s.doors}")
            if (cfg.carWarnOff) warn(app, s)
        }
        // v74: carro desligado com o volante parado (a central fechou e reabriu o app ao desligar): destrava já, com a tela
        // apagada, para o volante estar pronto na partida. Só com duas leituras seguidas de desligado: acordando na partida,
        // a primeira leitura ainda pode dizer desligado.
        if (!on && was == false) KeepAlive.carOff(app)
        // ligou (ou o app abriu com o carro ligado): confere os pneus na primeira leitura que trouxer os pneus
        if (on && was != true) tyreCheckUntil = android.os.SystemClock.elapsedRealtime() + TYRE_CHECK_MS
        if (!on) tyreCheckUntil = 0L
        if (on) {
            parte("aviso de pneu") { checkTyres(app, cfg, s) }
            parte("aviso de tanque") { checkFuel(app, cfg, s) }
            if (leakCheckAt != 0L && now >= leakCheckAt) {
                leakCheckAt = 0L
                parte("pneu perdendo pressão") { checkSlowLeak(app, cfg) }
            }
        }
    }

    /** v100: quando conferir o pneu perdendo pressão aos poucos (relógio desde que a central ligou; 0 = nada marcado). */
    @Volatile private var leakCheckAt = 0L
    private const val LEAK_DELAY_MS = 40_000L
    /** v100: o mesmo aviso de pneu perdendo pressão no máximo uma vez a cada 20 horas. */
    private const val LEAK_EVERY_MS = 20 * 60 * 60_000L

    /**
     * v100 ("Jarvis que avisa sozinho"): pela leitura dos pneus dos últimos 7 dias ([PneusLog]), um pneu que perde pressão
     * devagar, antes do alerta do carro. Falado uma vez por dia, ao ligar.
     */
    private fun checkSlowLeak(app: Context, cfg: Config) {
        if (!cfg.warnTyres) return
        val now = System.currentTimeMillis()
        if (now - cfg.leakWarnAt in 0 until LEAK_EVERY_MS) return
        val text = PneusLog.leakWarning(PneusLog.snapshot(app), now) ?: return
        cfg.leakWarnAt = now
        Registro.i("carro", "pneu perdendo pressão aos poucos: $text")
        Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
    }

    /** Até quando conferir os pneus depois de ligar (a leitura completa, com os pneus, vem uns 10 s depois). */
    @Volatile private var tyreCheckUntil = 0L
    private const val TYRE_CHECK_MS = 3 * 60_000L
    /** Um aviso igual (tanque, pneu) no máximo a cada 3 horas, mesmo se a central reabrir o app. */
    private const val SAME_WARN_MS = 3 * 60 * 60_000L

    private fun checkTyres(app: Context, cfg: Config, s: CarState) {
        if (tyreCheckUntil == 0L) return
        if (android.os.SystemClock.elapsedRealtime() > tyreCheckUntil) { tyreCheckUntil = 0L; return }
        // os pneus ainda não vieram nesta leitura (a curta não traz): espera a próxima
        if (s.tyreStates.all { it == null } && s.leaks.all { it == null }) return
        tyreCheckUntil = 0L
        val text = tyreWarning(s) ?: return
        Registro.i("carro", "pneus ao ligar: $text")
        if (!cfg.warnTyres) return
        val now = System.currentTimeMillis()
        if (now - cfg.tyreWarnAt in 0 until SAME_WARN_MS) return
        cfg.tyreWarnAt = now
        Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
    }

    private fun checkFuel(app: Context, cfg: Config, s: CarState) {
        val pct = s.fuel ?: return
        if (pct >= FUEL_LOW_PCT || pct <= 0) return
        val now = System.currentTimeMillis()
        if (now - cfg.fuelWarnAt in 0 until SAME_WARN_MS) return
        cfg.fuelWarnAt = now
        val text = fuelWarning(pct, s.fuelRange)
        Registro.i("carro", "tanque baixo: $text" + if (cfg.warnFuel) "" else " (aviso falado desligado)")
        if (!cfg.warnFuel) return
        Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
    }

    /** Abaixo disto o tanque é avisado (v70). */
    const val FUEL_LOW_PCT = 15

    /**
     * "Atenção: o tanque está com 12%, cerca de 6 litros. Pela BYD, dá uns 70 km com o combustível." v106 (auditoria): a
     * autonomia é a da BYD (que erra bastante), então a frase diz de onde vem.
     */
    fun fuelWarning(pct: Int, rangeKm: Int?): String {
        val liters = kotlin.math.round(CarState.TANK_L * pct.coerceIn(0, 100) / 100.0).toInt()
        val amount = if (liters < 1) "menos de 1 litro" else "cerca de $liters ${if (liters == 1) "litro" else "litros"}"
        return "Atenção: o tanque está com $pct%, $amount." +
            (rangeKm?.takeIf { it > 0 }?.let { " Pela BYD, dá uns ${CarState.num(it)} km com o combustível." } ?: "")
    }

    /**
     * O aviso de pneu pelo alerta do próprio carro (vazamento ou pressão baixa), ou null se está tudo certo.
     * Pressão alta não é avisada (o carro mostra no painel).
     */
    fun tyreWarning(s: CarState): String? {
        val parts = mutableListOf<String>()
        for (i in 0 until 4) {
            val psi = s.tyres.getOrNull(i)?.let { CarState.psi(it) }
            val at = "no pneu ${CarState.TYRE[i]}" + (psi?.let { ", com $it psi" } ?: "")
            when {
                s.leaks.getOrNull(i) == 1 -> parts += "vazamento rápido $at"
                s.leaks.getOrNull(i) == 2 -> parts += "vazamento lento $at"
                s.tyreStates.getOrNull(i) == 2 -> parts += "pressão baixa $at"
            }
        }
        if (parts.isEmpty()) return null
        return "Atenção: " + CarState.joinPt(parts) + "."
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
