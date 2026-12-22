package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.roundToInt

/**
 * Vigia a distância de casa com a posição que o app já acompanha (só com a casa salva):
 * - **chegando** (vindo de mais de 600 m): a [Config.gateArriveM] metros de casa (70 por padrão, ajustável em
 *   Configurações, e nunca além do limite do portão) pergunta se quer abrir o portão. Pergunta mesmo que o sensor diga
 *   "aberto": o módulo não avisa quando o portão é fechado pelo controle, então "aberto" pode ser engano;
 * - **saindo** (de menos de 100 m para mais de 150 m) com o portão fora do fechado: oferece fechar, ainda dentro do
 *   limite de distância do portão (a não ser que a ré já tenha perguntado, veja [GateAuto]).
 * As folgas entre as distâncias evitam perguntar de novo com o GPS pulando. Nada é acionado sem você dizer sim.
 */
object HomeWatch {
    const val HOME_M = 100f
    const val LEFT_M = 150f
    const val AWAY_M = 600f
    /** Chegou perto (até 150 m) e não passou da distância da pergunta em 3 min: está em casa, não pergunta mais. */
    const val SETTLE_MS = 3 * 60_000L
    private const val MIN_GAP_MS = 3 * 60_000L
    /** v106: depois de um comando do portão (sinal de luz, botão, voz), as perguntas esperam o portão terminar. */
    const val AFTER_COMMAND_MS = 3 * 60_000L
    /** v116 (auditoria USO2-01): "parado em casa" é até 3 km/h (ou em P) a até 60 m da casa salva. */
    const val STILL_KMH = 3.0
    const val STILL_M = 60f
    /** v116: saindo de casa = parado em casa há até 2 minutos. */
    const val LEAVE_MS = 2 * 60_000L

    enum class Event { NONE, ARRIVING, LEAVING }

    /** O que o vigia lembra entre uma posição e outra (sem Android: dá para testar). */
    data class Watch(val wasAway: Boolean = false, val wasHome: Boolean = false, val nearSince: Long = 0L)

    /**
     * Um passo: a distância de casa de agora (e a precisão do GPS). [arrive] = distância da pergunta da chegada.
     * Até a v56, chegar a menos de 100 m apagava o "vinha de longe" antes da pergunta: com a pergunta a 70 m ela nunca
     * apareceria. Agora só a própria pergunta (ou 3 min parado perto de casa) apaga.
     */
    fun step(w: Watch, d: Float, accuracy: Float, now: Long, arrive: Float): Pair<Watch, Event> {
        var s = w
        val away = maxOf(AWAY_M, arrive + 300f)
        if (d >= away) s = Watch(wasAway = true, wasHome = false, nearSince = 0L)
        if (d <= LEFT_M && s.nearSince == 0L) s = s.copy(nearSince = now)
        if (d > LEFT_M && d < away && s.nearSince != 0L && !s.wasHome) s = s.copy(nearSince = 0L)
        if (s.wasAway && s.nearSince != 0L && now - s.nearSince > SETTLE_MS) s = s.copy(wasAway = false)
        if (s.wasAway && d <= arrive) return s.copy(wasAway = false, wasHome = d <= HOME_M || s.wasHome) to Event.ARRIVING
        if (d <= HOME_M) s = s.copy(wasHome = true)
        // saindo: só com posição boa (GPS), para o carro parado na garagem não "sair" com o sinal pulando
        if (s.wasHome && d >= LEFT_M && accuracy <= 50f) return s.copy(wasHome = false, nearSince = 0L) to Event.LEAVING
        return s to Event.NONE
    }

    @Volatile private var watch = Watch()
    /** v106: a espera é separada para a chegada e a saída (passar em frente de casa fazia a da saída ser descartada). */
    @Volatile private var lastArriveAskAt = 0L
    @Volatile private var lastLeaveAskAt = 0L
    /** v106: as últimas distâncias de casa (hora pelo relógio de parede, metros), para saber se está chegando. */
    private val recent = ArrayDeque<Pair<Long, Float>>()

    /**
     * Chegando agora? Sem casa salva ou sem posições, false.
     * v116 (auditoria USO2-01): a distância caindo agora: as posições de 4 a 12 s antes da mais nova estavam todas pelo
     * menos 6 m mais longe, e nenhuma dos últimos 12 s estava mais perto que a de agora (5 m de folga para o GPS). Antes
     * bastava alguma de 5 a 60 s atrás estar 15 m mais longe: passando em frente de casa, continuava "chegando" depois de
     * passar, em todo o raio de 200 m. (Perto de casa o GPS vem a cada segundo.)
     */
    fun approaching(now: Long = System.currentTimeMillis()): Boolean = synchronized(recent) { approachingIn(recent.toList(), now) }

    internal fun approachingIn(list: List<Pair<Long, Float>>, now: Long): Boolean {
        val cur = list.lastOrNull() ?: return false
        if (now - cur.first > 15_000L) return false
        val before = list.filter { (t, _) -> cur.first - t in 4_000L..12_000L }
        if (before.isEmpty() || before.any { (_, d) -> d < cur.second + 6f }) return false
        return list.none { (t, d) -> cur.first - t in 0L..12_000L && d < cur.second - 5f }
    }

    /** v116: a última vez que o carro estava parado em casa (relógio desde que a central ligou; 0 = nunca). */
    @Volatile private var stillAtHomeAt = 0L

    /**
     * v116 (auditoria USO2-01): cada leitura do carro passa por aqui (no vigia do carro): parado (em P ou até 3 km/h) a até
     * 60 m de casa marca a hora. É o que diz "saindo de casa" para o portão pelo sinal de luz: passar em frente sem parar
     * não marca.
     */
    fun onCarReading(ctx: Context, gear: String?, speedKmh: Double?) {
        if (!stillNow(gear, speedKmh)) return
        val c = cfg ?: Config(ctx.applicationContext).also { cfg = it }
        val home = c.home() ?: return
        val fix = CarLocation.gateNow(ctx) ?: return
        if (CarLocation.distanceM(home.first, home.second, fix.lat, fix.lon) <= STILL_M) stillAtHomeAt = SystemClock.elapsedRealtime()
    }

    internal fun stillNow(gear: String?, speedKmh: Double?): Boolean = gear == "P" || (speedKmh != null && speedKmh <= STILL_KMH)

    /** Parado em casa há até [ms]: esperando o portão abrir, ou saindo há pouco. */
    fun stillAtHomeWithin(ms: Long = LEAVE_MS, now: Long = SystemClock.elapsedRealtime()): Boolean =
        stillAtHomeAt > 0L && now - stillAtHomeAt in 0..ms

    /** O vigia acha que o carro está em casa (chegou a até 100 m e ainda não saiu a mais de 150 m com GPS bom). */
    fun atHome(): Boolean = watch.wasHome
    @Volatile private var checking = false
    @Volatile private var cfg: Config? = null

    /** Cada posição nova do carro passa por aqui (na thread da tela: só contas rápidas). */
    fun onLocation(ctx: Context, lat: Double, lon: Double, accuracy: Float) {
        val c = cfg ?: Config(ctx.applicationContext).also { cfg = it }
        val home = c.home() ?: return
        if (accuracy > 150f) return
        val d = CarLocation.distanceM(home.first, home.second, lat, lon)
        if (d <= PortaoCasa.NEAR_M) PortaoCasa.near()      // v128: perto de casa, a TV já tem de estar respondendo
        synchronized(recent) {
            val now = System.currentTimeMillis()
            recent.addLast(now to d)
            while (recent.isNotEmpty() && (now - recent.first().first > 90_000L || recent.size > 120)) recent.removeFirst()
        }
        // a pergunta só aparece onde o portão já pode abrir (limite de distância em Configurações)
        val arrive = minOf(c.gateArriveM.toFloat(), c.homeRadius.toFloat())
        val ev = synchronized(this) {
            val (next, e) = step(watch, d, accuracy, System.currentTimeMillis(), arrive)
            watch = next
            e
        }
        when (ev) {
            Event.ARRIVING -> if (c.gateAskOnArrival) check(ctx, arriving = true, d)
            Event.LEAVING -> if (c.gateWarnOnLeave && !GateAuto.askedCloseWithin(5 * 60_000L)) check(ctx, arriving = false, d)
            Event.NONE -> Unit
        }
    }

    private fun check(ctx: Context, arriving: Boolean, d: Float) {
        val now = System.currentTimeMillis()
        val last = if (arriving) lastArriveAskAt else lastLeaveAskAt
        if (checking || now - last in 0 until MIN_GAP_MS) return
        // v106: um comando acabou de ser mandado (o sinal de luz, por exemplo): o sensor ainda não sabe para onde o portão
        // foi, e um "sim" agora apertaria de novo (reabrindo o que acabou de fechar)
        val sinceCommand = now - Brain.lastCommandAt
        if (sinceCommand in 0 until AFTER_COMMAND_MS) {
            if (arriving) {
                Registro.i("casa", "chegando: o portão foi acionado há pouco; não pergunto")
                return
            }
            // v116 (auditoria USO2-01): saindo, o aviso não é descartado (era justo depois de o portão ser acionado que ele
            // fazia falta): o sensor é conferido de novo quando o portão já deve ter parado, se o carro não voltou
            val wait = AFTER_COMMAND_MS - sinceCommand + 2_000L
            Registro.i("casa", "saindo: o portão foi acionado há pouco; confiro o sensor de novo em ${wait / 1000} s")
            val app = ctx.applicationContext
            Handler(Looper.getMainLooper()).postDelayed({ if (!atHome()) check(app, arriving = false, d) }, wait)
            return
        }
        checking = true
        val app = ctx.applicationContext
        Thread {
            try {
                Brain.reload(app)
                // saindo: dá tempo de o portão fechar, se você fechou pelo controle ao passar
                if (!arriving) Thread.sleep(10_000)
                val s = Brain.gateInfo().state
                Registro.i("casa", "${if (arriving) "chegando" else "saindo"} (${d.roundToInt()} m de casa); portão lido como ${s.name}")
                val unusable = s == GateInfo.State.OFFLINE || s == GateInfo.State.NOT_SET
                if (arriving) {
                    // pergunta mesmo com o sensor dizendo "aberto": ele não vê o fechamento pelo controle
                    if (!unusable && s != GateInfo.State.OPENING && !Brain.openedByMeWithin(10 * 60_000L)) {
                        ask(app, "Chegando em casa. Quer que eu abra o portão?", close = false)
                    }
                } else if (!unusable && s != GateInfo.State.CLOSED && s != GateInfo.State.CLOSING) {
                    ask(app, "O portão pode ter ficado aberto. Quer que eu feche?", close = true)
                }
            } catch (e: Exception) {
                Registro.w("casa", "vigia de casa: ${e.message}")
            } finally {
                checking = false
            }
        }.start()
    }

    private fun ask(ctx: Context, question: String, close: Boolean) {
        if (close) lastLeaveAskAt = System.currentTimeMillis() else lastArriveAskAt = System.currentTimeMillis()
        Registro.i("casa", "perguntei: $question")
        Brain.askConfirm(question, close, flash = true) { Brain.doGate(close, origin = if (close) "pergunta ao sair" else "pergunta ao chegar") }
        Handler(Looper.getMainLooper()).post { OverlayService.ask(ctx, question) }
    }
}
