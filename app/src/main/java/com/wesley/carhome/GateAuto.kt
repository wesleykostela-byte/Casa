package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Portão na ré (Configurações > Portão), pela marcha que o ajudante do carro lê. **Só pergunta; nunca aciona sozinho.**
 * - **Ré em casa:** ao engatar a ré perto de casa, a janelinha pergunta "Quer que eu abra o portão?" (não precisa do
 *   volante: ela já pergunta e ouve).
 * - **D depois da ré:** pergunta "Quer que eu feche o portão?". Sim fecha (esperando ele terminar de abrir); não deixa.
 *
 * Por que não aciona sozinho (v56 acionava): o módulo do portão não avisa quando o portão é mexido pelo controle
 * (registro de 11/12: aberto pelo Jarvis às 19h19, fechado pelo controle, e o sensor seguiu "fora do fechado" até as
 * 20h19). Com o mesmo botão para abrir e fechar, um comando automático pode fazer o contrário do que parece: fechar o
 * portão com o carro saindo de ré, ou abrir um portão que você já fechou. Quem confirma é você, olhando o portão.
 */
object GateAuto {
    const val AT_HOME_M = 100f
    /** Perto de casa o vigia do carro lê a marcha a cada segundo (para perguntar na hora da ré). */
    const val FAST_ZONE_M = 300f
    /** A saída de ré vale por 5 minutos: depois disso, um D não pergunta nada. */
    const val SESSION_MS = 5 * 60_000L
    /** Não pergunta de novo na ré antes de 2 minutos (manobra na garagem). */
    const val REASK_GAP_MS = 2 * 60_000L
    private const val TRAVEL_MS = 30_000L
    const val ASK_OPEN = "Quer que eu abra o portão?"
    const val ASK_CLOSE = "Quer que eu feche o portão?"
    private const val TAG = "portão na ré"

    enum class Act { NONE, ASK_OPEN, ASK_CLOSE }

    /** O que o vigia lembra da saída de casa (sem Android: dá para testar). */
    data class Mem(
        val lastGear: String? = null,
        val reverseAt: Long = 0L,
        val askedOpenAt: Long = 0L,
        val askedCloseAt: Long = 0L,
    )

    /**
     * Um passo do vigia: a marcha e a distância de casa de agora. Devolve o que lembrar e o que perguntar.
     * [atHomeM] = até onde conta como "em casa" (100 m, ou o limite do portão se for menor).
     */
    fun decide(
        m: Mem, now: Long, gear: String?, distanceM: Float?, atHomeM: Float,
        askOpen: Boolean, askClose: Boolean,
    ): Pair<Mem, Act> {
        val prev = m.lastGear
        var mem = m.copy(lastGear = gear ?: m.lastGear)
        if (gear == null) return mem to Act.NONE
        // engatou a ré em casa: começa uma saída
        if (gear == "R" && prev != "R" && distanceM != null && distanceM <= atHomeM) {
            val ask = askOpen && now - m.askedOpenAt > REASK_GAP_MS
            mem = mem.copy(reverseAt = now, askedCloseAt = 0L, askedOpenAt = if (ask) now else m.askedOpenAt)
            return mem to (if (ask) Act.ASK_OPEN else Act.NONE)
        }
        if (mem.reverseAt == 0L) return mem to Act.NONE
        if (now - mem.reverseAt > SESSION_MS) return Mem(lastGear = gear, askedOpenAt = mem.askedOpenAt) to Act.NONE
        if (!askClose || mem.askedCloseAt != 0L) return mem to Act.NONE
        // depois da ré, engatou o D (ou S/M, para a frente): pergunta uma vez
        val forward = gear == "D" || gear == "S" || gear == "M"
        val wasForward = prev == "D" || prev == "S" || prev == "M"
        if (forward && !wasForward) return mem.copy(askedCloseAt = now) to Act.ASK_CLOSE
        return mem to Act.NONE
    }

    /** Tudo que muda [mem] passa por esta trava (o vigia do carro e as respostas chegam de linhas diferentes). */
    private val lock = Any()
    @Volatile private var mem = Mem()
    @Volatile private var fastUntil = 0L
    private val exec = Executors.newSingleThreadExecutor()

    /** true perto de casa: o vigia do carro lê a cada segundo em vez de a cada 5 s. */
    fun wantsFast(): Boolean = System.currentTimeMillis() < fastUntil

    /** Perguntou "quer que eu feche?" há menos de [ms] (a pergunta de saída de casa não repete). */
    fun askedCloseWithin(ms: Long): Boolean = mem.askedCloseAt != 0L && System.currentTimeMillis() - mem.askedCloseAt < ms

    /** Cada leitura do carro passa por aqui (na linha do vigia do carro). */
    fun onCar(ctx: Context, cfg: Config, s: CarState) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (s.on == false) {
            synchronized(lock) { mem = Mem(askedOpenAt = mem.askedOpenAt) }
            return
        }
        val home = cfg.home()
        val askOpen = cfg.gateAskReverse
        val askClose = cfg.gateAskDrive
        if (home == null || (!askOpen && !askClose)) {
            synchronized(lock) { mem = mem.copy(lastGear = s.gear ?: mem.lastGear) }
            return
        }
        val fix = CarLocation.lastFix(app)
        // posição de mais de 2 min não serve para dizer onde o carro está agora
        val d = fix?.takeIf { it.ageMs < 120_000L }?.let { CarLocation.distanceM(home.first, home.second, it.lat, it.lon) }
        if (d != null && d <= FAST_ZONE_M) fastUntil = now + 20_000L
        val atHome = minOf(AT_HOME_M, cfg.homeRadius.toFloat())
        val act = synchronized(lock) {
            val (next, a) = decide(mem, now, s.gear, d, atHome, askOpen, askClose)
            mem = next
            a
        }
        val where = d?.let { "${it.roundToInt()} m de casa" } ?: "sem posição recente"
        when (act) {
            Act.NONE -> Unit
            Act.ASK_OPEN -> exec.execute { ask(app, close = false, "ré em casa ($where)") }
            Act.ASK_CLOSE -> exec.execute { ask(app, close = true, "D depois da ré ($where)") }
        }
    }

    private fun ask(app: Context, close: Boolean, why: String) {
        try {
            Brain.reload(app)
            val st = Brain.gateInfo().state
            // sem portão ou sem internet não adianta perguntar; e se o Jarvis acabou de mandar, ele ainda está andando
            val skip = when {
                st == GateInfo.State.OFFLINE || st == GateInfo.State.NOT_SET -> "portão ${st.name}"
                System.currentTimeMillis() - Brain.lastCommandAt < TRAVEL_MS -> "o Jarvis acabou de acionar o portão"
                !close && Brain.openedByMeWithin(2 * 60_000L) -> "o Jarvis abriu há menos de 2 minutos"
                close && st == GateInfo.State.CLOSED -> "o sensor diz fechado"
                else -> null
            }
            if (skip != null) {
                Registro.i(TAG, "$why: não pergunto ($skip)")
                return
            }
            val question = if (close) ASK_CLOSE else ASK_OPEN
            Registro.i(TAG, "$why: portão lido como ${st.name}; perguntei: $question")
            Brain.askConfirm(question, close = close) {
                if (close) closeWhenStopped(app) else Brain.doGate(close = false)
            }
            Handler(Looper.getMainLooper()).post { OverlayService.ask(app, question) }
        } catch (e: Exception) {
            Registro.w(TAG, "$why: ${e.message}")
        }
    }

    /** "Sim" para fechar: fecha já, ou assim que o portão terminar de abrir (sem parar no meio). */
    private fun closeWhenStopped(app: Context): String {
        val wait = TRAVEL_MS - (System.currentTimeMillis() - Brain.lastCommandAt)
        if (wait <= 0) return Brain.doGate(close = true)
        exec.execute {
            try {
                Thread.sleep(wait)
                Brain.reload(app)
                val r = Brain.doGate(close = true)
                Registro.i(TAG, "você disse sim; esperei o portão terminar de abrir: $r")
            } catch (e: Exception) {
                Registro.w(TAG, "fechar: ${e.message}")
            }
        }
        return "Fecho assim que ele terminar de abrir."
    }
}
