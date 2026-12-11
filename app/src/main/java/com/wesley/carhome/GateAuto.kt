package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Portão automático na ré (Configurações > Portão), pela marcha e pela velocidade que o ajudante do carro lê:
 * - **Ré em casa:** ao engatar a ré perto de casa, lê o portão na hora e, se ele estiver FECHADO, abre sozinho e
 *   avisa "Abrindo o portão." Não depende do volante nem da voz.
 * - **D depois da ré:** pergunta "Quer que eu feche o portão?". Sim fecha; não deixa aberto (você pode estar
 *   voltando para dentro).
 * - **Sem resposta:** fecha sozinho quando o carro passa de 15 km/h no D, já a uns 40 m de casa.
 *
 * O módulo usa o mesmo botão para abrir e fechar: antes de agir, o portão é sempre lido na hora, e nada é mandado
 * enquanto ele ainda pode estar andando (até 30 s depois do último comando, para não parar no meio).
 */
object GateAuto {
    const val AT_HOME_M = 100f
    const val CLOSE_SPEED_KMH = 15.0
    const val CLOSE_AWAY_M = 40f
    /** Perto de casa o vigia do carro lê a marcha a cada segundo (para pegar a ré na hora). */
    const val FAST_ZONE_M = 300f
    /** A saída de ré vale por 5 minutos: depois disso, um D não pergunta nada. */
    const val SESSION_MS = 5 * 60_000L
    /** Não abre sozinho de novo antes de 2 minutos (manobra na garagem). */
    const val REOPEN_GAP_MS = 2 * 60_000L
    private const val TRAVEL_MS = 30_000L
    const val QUESTION = "Quer que eu feche o portão?"
    private const val TAG = "portão automático"

    enum class Act { NONE, OPEN, ASK, CLOSE }

    /** O que o vigia lembra da saída de casa (sem Android: dá para testar). */
    data class Mem(
        val lastGear: String? = null,
        val reverseAt: Long = 0L,
        val openedAt: Long = 0L,
        val askedAt: Long = 0L,
        val declined: Boolean = false,
        val closedAt: Long = 0L,
    )

    /**
     * Um passo do vigia: a marcha, a velocidade e a distância de casa de agora. Devolve o que lembrar e o que fazer.
     * [atHomeM] = até onde conta como "em casa" (100 m, ou o limite do portão se for menor).
     */
    fun decide(
        m: Mem, now: Long, gear: String?, speed: Double?, distanceM: Float?, atHomeM: Float,
        autoOpen: Boolean, autoClose: Boolean,
    ): Pair<Mem, Act> {
        val prev = m.lastGear
        var mem = m.copy(lastGear = gear ?: m.lastGear)
        if (gear == null) return mem to Act.NONE
        // engatou a ré em casa: começa uma saída
        if (gear == "R" && prev != "R" && distanceM != null && distanceM <= atHomeM) {
            val open = autoOpen && now - m.openedAt > REOPEN_GAP_MS
            mem = mem.copy(reverseAt = now, askedAt = 0L, declined = false, closedAt = 0L, openedAt = if (open) now else m.openedAt)
            return mem to (if (open) Act.OPEN else Act.NONE)
        }
        if (mem.reverseAt == 0L) return mem to Act.NONE
        if (now - mem.reverseAt > SESSION_MS) return Mem(lastGear = gear, openedAt = mem.openedAt) to Act.NONE
        if (!autoClose || mem.closedAt != 0L) return mem to Act.NONE
        // depois da ré, engatou o D (ou S/M, para a frente): pergunta uma vez
        val forward = gear == "D" || gear == "S" || gear == "M"
        val wasForward = prev == "D" || prev == "S" || prev == "M"
        if (forward && !wasForward && mem.askedAt == 0L) return mem.copy(askedAt = now) to Act.ASK
        // perguntou, ninguém disse não, e o carro está indo embora: fecha
        val going = forward && (speed ?: 0.0) >= CLOSE_SPEED_KMH && (distanceM == null || distanceM >= CLOSE_AWAY_M)
        if (mem.askedAt != 0L && !mem.declined && going) return mem.copy(closedAt = now) to Act.CLOSE
        return mem to Act.NONE
    }

    /** Tudo que muda [mem] passa por esta trava (o vigia do carro e a resposta "não" chegam de linhas diferentes). */
    private val lock = Any()
    @Volatile private var mem = Mem()
    @Volatile private var fastUntil = 0L
    private val exec = Executors.newSingleThreadExecutor()

    private fun update(f: (Mem) -> Mem) { synchronized(lock) { mem = f(mem) } }

    /** true perto de casa: o vigia do carro lê a cada segundo em vez de a cada 5 s. */
    fun wantsFast(): Boolean = System.currentTimeMillis() < fastUntil

    /** Cada leitura do carro passa por aqui (na linha do vigia do carro). */
    fun onCar(ctx: Context, cfg: Config, s: CarState) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (s.on == false) {
            update { Mem(openedAt = it.openedAt) }
            return
        }
        val home = cfg.home()
        val autoOpen = cfg.gateAutoReverse
        val autoClose = cfg.gateAutoClose
        if (home == null || (!autoOpen && !autoClose)) {
            update { it.copy(lastGear = s.gear ?: it.lastGear) }
            return
        }
        val fix = CarLocation.lastFix(app)
        // posição de mais de 2 min não serve para dizer onde o carro está agora
        val d = fix?.takeIf { it.ageMs < 120_000L }?.let { CarLocation.distanceM(home.first, home.second, it.lat, it.lon) }
        if (d != null && d <= FAST_ZONE_M) fastUntil = now + 20_000L
        val atHome = minOf(AT_HOME_M, cfg.homeRadius.toFloat())
        val act = synchronized(lock) {
            val (next, a) = decide(mem, now, s.gear, s.speed, d, atHome, autoOpen, autoClose)
            mem = next
            a
        }
        val where = d?.let { "${it.roundToInt()} m de casa" } ?: "sem posição recente"
        when (act) {
            Act.NONE -> Unit
            Act.OPEN -> exec.execute { openOnReverse(app, where) }
            Act.ASK -> exec.execute { askClose(app) }
            Act.CLOSE -> exec.execute { closeNow(app, "sem resposta, e o carro a ${(s.speed ?: 0.0).roundToInt()} km/h ($where)") }
        }
    }

    private fun openOnReverse(app: Context, where: String) {
        try {
            Brain.reload(app)
            val st = Brain.gateInfo().state
            if (st != GateInfo.State.CLOSED) {
                Registro.i(TAG, "ré em casa ($where): portão ${st.name}, não aciono")
                return
            }
            val r = Brain.doGate(close = false)
            Registro.i(TAG, "ré em casa ($where): portão fechado -> $r")
            say(app, if (r.startsWith("Abrindo")) "Abrindo o portão." else r)
        } catch (e: Exception) {
            Registro.w(TAG, "ré em casa: ${e.message}")
        }
    }

    private fun askClose(app: Context) {
        try {
            Brain.reload(app)
            val st = Brain.gateInfo().state
            if (st == GateInfo.State.CLOSED || st == GateInfo.State.CLOSING || st == GateInfo.State.OFFLINE || st == GateInfo.State.NOT_SET) {
                Registro.i(TAG, "D depois da ré: portão ${st.name}, não pergunto")
                update { it.copy(closedAt = System.currentTimeMillis()) }
                return
            }
            Registro.i(TAG, "D depois da ré: portão ${st.name}, perguntei se fecho")
            Brain.askConfirm(QUESTION, close = true, onNo = {
                update { it.copy(declined = true) }
                Registro.i(TAG, "você disse não: deixo o portão aberto")
            }) {
                update { it.copy(closedAt = System.currentTimeMillis()) }
                closeWhenStopped(app, "você disse sim")
            }
            Handler(Looper.getMainLooper()).post { OverlayService.ask(app, QUESTION) }
        } catch (e: Exception) {
            Registro.w(TAG, "D depois da ré: ${e.message}")
        }
    }

    /** "Sim" na pergunta: fecha já, ou assim que o portão terminar de abrir (sem parar no meio). */
    private fun closeWhenStopped(app: Context, why: String): String {
        val wait = TRAVEL_MS - (System.currentTimeMillis() - Brain.lastCommandAt)
        if (wait <= 0) return Brain.doGate(close = true)
        exec.execute { closeNow(app, "$why (esperei o portão terminar de abrir)") }
        return "Fecho assim que ele terminar de abrir."
    }

    private fun closeNow(app: Context, why: String) {
        try {
            Brain.cancelConfirm(QUESTION)
            val wait = TRAVEL_MS - (System.currentTimeMillis() - Brain.lastCommandAt)
            if (wait > 0) Thread.sleep(wait)
            Brain.reload(app)
            val st = Brain.gateInfo().state
            if (st != GateInfo.State.OPEN && st != GateInfo.State.PARTLY && st != GateInfo.State.OPENING) {
                Registro.i(TAG, "$why: portão ${st.name}, não aciono")
                return
            }
            val r = Brain.doGate(close = true)
            Registro.i(TAG, "$why: $r")
            say(app, if (r.startsWith("Fechando")) "Fechando o portão." else r)
        } catch (e: Exception) {
            Registro.w(TAG, "fechar: ${e.message}")
        }
    }

    /** Fala curta sem abrir a janelinha (com a câmera de ré na tela, ela não deve cobrir a imagem). */
    private fun say(app: Context, text: String) {
        try {
            if (Config(app).embeddedVoice) LocalTts.speak(app, text, flush = false) {}
        } catch (e: Exception) { }
    }
}
