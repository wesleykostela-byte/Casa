package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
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
    @Volatile private var lastAskAt = 0L
    @Volatile private var checking = false
    @Volatile private var cfg: Config? = null

    /** Cada posição nova do carro passa por aqui (na thread da tela: só contas rápidas). */
    fun onLocation(ctx: Context, lat: Double, lon: Double, accuracy: Float) {
        val c = cfg ?: Config(ctx.applicationContext).also { cfg = it }
        val home = c.home() ?: return
        if (accuracy > 150f) return
        val d = CarLocation.distanceM(home.first, home.second, lat, lon)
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
        if (checking || System.currentTimeMillis() - lastAskAt < MIN_GAP_MS) return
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
        lastAskAt = System.currentTimeMillis()
        Registro.i("casa", "perguntei: $question")
        Brain.askConfirm(question, close) { Brain.doGate(close, origin = if (close) "pergunta ao sair" else "pergunta ao chegar") }
        Handler(Looper.getMainLooper()).post { OverlayService.ask(ctx, question) }
    }
}
