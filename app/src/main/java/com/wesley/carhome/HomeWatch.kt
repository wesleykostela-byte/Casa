package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt

/**
 * Vigia a distância de casa com a posição que o app já acompanha (só com a casa salva):
 * - chegando (de mais de 600 m para menos de 300 m, ou menos que o limite do portão em Configurações,
 *   se ele for menor): pergunta se quer abrir o portão, já perto o bastante para ele abrir;
 * - saindo (de menos de 100 m para mais de 150 m) com o portão aberto: avisa e oferece fechar,
 *   ainda dentro do limite de distância do portão.
 * As folgas entre as distâncias evitam perguntar de novo com o GPS pulando. Nada é acionado sem
 * você dizer sim.
 */
object HomeWatch {
    private const val HOME_M = 100f
    private const val LEFT_M = 150f
    private const val ARRIVE_M = 300f
    private const val AWAY_M = 600f
    private const val MIN_GAP_MS = 3 * 60_000L

    @Volatile private var wasHome = false
    @Volatile private var wasAway = false
    @Volatile private var lastAskAt = 0L
    @Volatile private var checking = false
    @Volatile private var cfg: Config? = null

    /** Cada posição nova do carro passa por aqui (na thread da tela: só contas rápidas). */
    fun onLocation(ctx: Context, lat: Double, lon: Double, accuracy: Float) {
        val c = cfg ?: Config(ctx.applicationContext).also { cfg = it }
        val home = c.home() ?: return
        if (accuracy > 150f) return
        val d = CarLocation.distanceM(home.first, home.second, lat, lon)
        // pergunta só quando o portão já pode abrir (limite de distância em Configurações)
        val arrive = minOf(ARRIVE_M, c.homeRadius.toFloat())
        val away = maxOf(AWAY_M, arrive + 300f)
        when {
            d <= HOME_M -> { wasHome = true; wasAway = false }
            d >= away -> { wasAway = true; wasHome = false }
        }
        if (wasAway && d <= arrive) {
            wasAway = false
            if (c.gateAskOnArrival) check(ctx, arriving = true, d)
        }
        // saindo: só com posição boa (GPS), para o carro parado na garagem não "sair" com o sinal pulando
        if (wasHome && d >= LEFT_M && accuracy <= 50f) {
            wasHome = false
            if (c.gateWarnOnLeave) check(ctx, arriving = false, d)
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
                Registro.i("casa", "${if (arriving) "chegando" else "saindo"} (${d.roundToInt()} m de casa); portão: ${s.name}")
                if (arriving) {
                    if (s != GateInfo.State.OPEN && s != GateInfo.State.OPENING &&
                        s != GateInfo.State.OFFLINE && s != GateInfo.State.NOT_SET
                    ) {
                        ask(app, "Chegando em casa. Quer que eu abra o portão?", close = false)
                    }
                } else if (s == GateInfo.State.OPEN || s == GateInfo.State.OPENING || s == GateInfo.State.PARTLY) {
                    ask(app, "O portão ficou aberto. Quer que eu feche?", close = true)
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
        Brain.askConfirm(question, close) { Brain.doGate(close) }
        Handler(Looper.getMainLooper()).post { OverlayService.ask(ctx, question) }
    }
}
