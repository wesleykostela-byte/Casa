package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Portão na ré (Configurações > Portão), pela marcha que o ajudante do carro lê. **Só pergunta; nunca aciona sozinho.**
 * - **Ré em casa:** ao engatar a ré perto de casa, a janelinha pergunta "Quer que eu abra o portão?" (não precisa do
 *   volante: ela já pergunta e ouve).
 * - **D depois da ré:** pergunta "Quer que eu feche o portão?". Sim fecha (esperando ele terminar de abrir); não deixa.
 *   Pergunta mesmo se o Jarvis acabou de abrir: até a v58 ele calava nos 30 s depois do comando (registro de 11/12,
 *   21:33: D 18 s depois de abrir e nenhuma pergunta).
 * - Responde por voz ou com um sinal de luz alta ([FlashYes]): na ré o sensor de estacionamento apita alto.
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
    /** Depois da ré em casa, o destravar do volante espera o D por até 2 minutos. */
    private const val HOLD_AFTER_REVERSE_MS = 2 * 60_000L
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
        // ré vista antes da posição de casa (logo depois de ligar o carro o GPS ainda está chegando): não gasta a
        // troca de marcha; quando a posição chegar, com a ré ainda engatada, pergunta. Até a v58 a ré ficava
        // "vista" e só perguntava desengatando e engatando de novo (registro de 11/12, 21:33).
        if (gear == "R" && prev != "R" && distanceM == null) return m to Act.NONE
        var mem = m.copy(lastGear = gear ?: m.lastGear)
        if (gear == null) return mem to Act.NONE
        // engatou a ré em casa: começa uma saída
        if (gear == "R" && prev != "R" && distanceM != null && distanceM <= atHomeM) {
            // v85: "nunca perguntou" (0) vale como pode perguntar: com o relógio desde que a central ligou, nos primeiros
            // 2 minutos depois de ligar a conta "agora menos zero" era pequena e a ré logo na partida não perguntava
            val ask = askOpen && (m.askedOpenAt == 0L || now - m.askedOpenAt !in 0..REASK_GAP_MS)
            mem = mem.copy(reverseAt = now, askedCloseAt = 0L, askedOpenAt = if (ask) now else m.askedOpenAt)
            return mem to (if (ask) Act.ASK_OPEN else Act.NONE)
        }
        if (mem.reverseAt == 0L) return mem to Act.NONE
        if (now - mem.reverseAt !in 0..SESSION_MS) return Mem(lastGear = gear, askedOpenAt = mem.askedOpenAt) to Act.NONE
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

    /**
     * v85: as horas da saída de casa (ré, perguntas, ler rápido, fechar depois) vão pelo relógio desde que a central
     * ligou: o relógio da central já voltou uma hora (12 e 13/12), e com o relógio comum uma conta negativa segurava o
     * volante ou adiava o "fechar" por uma hora. A [Mem] fica só na memória, então a troca não perde nada.
     */
    private fun mono(): Long = SystemClock.elapsedRealtime()

    /** true perto de casa: o vigia do carro lê a cada segundo em vez de a cada 5 s. */
    fun wantsFast(): Boolean = mono() < fastUntil

    /** Perguntou "quer que eu feche?" há menos de [ms] (a pergunta de saída de casa não repete). */
    fun askedCloseWithin(ms: Long): Boolean = mem.askedCloseAt != 0L && mono() - mem.askedCloseAt in 0 until ms

    /** Quando o "sim" para fechar vai mandar o comando (esperando o portão terminar de abrir); 0 = nada marcado. */
    @Volatile private var closeAt = 0L

    /**
     * Motivo para o destravar do volante esperar (ele fecha e reabre o app, e o que está na memória se perde), ou
     * null: de ré, saindo de casa esperando o D, ou com o fechamento do portão marcado para daqui a pouco.
     */
    fun holdWheelReset(): String? {
        val now = mono()
        if (closeAt != 0L && now < closeAt + 10_000L) return "o portão vai fechar daqui a pouco"
        val m = mem
        if (m.lastGear == "R") return "carro de ré"
        if (m.reverseAt != 0L && m.askedCloseAt == 0L && now - m.reverseAt < HOLD_AFTER_REVERSE_MS) return "saindo de casa, esperando o D"
        return null
    }

    /** Cada leitura do carro passa por aqui (na linha do vigia do carro). */
    fun onCar(ctx: Context, cfg: Config, s: CarState) {
        val app = ctx.applicationContext
        val now = mono()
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
        // posição de mais de 2 min não serve para dizer onde o carro está agora; sem sinal (garagem coberta), vale a guardada
        // se o carro não andou desde ela, pelo hodômetro (v77)
        // v85: só posição boa do GPS (a da rede pode errar por quilômetros)
        val fix = CarLocation.gateNow(app)
        val d = fix?.let { CarLocation.distanceM(home.first, home.second, it.lat, it.lon) }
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
            // abrir: pergunta na hora, sem ler o portão na internet antes (logo depois de ligar o carro isso levava
            // uns 3 s; e o módulo nem vê o controle remoto, então "aberto" na leitura não quer dizer aberto).
            // Fechar: lê, para não perguntar com o portão fechado.
            val st = if (close) Brain.gateInfo().state else null
            val now = System.currentTimeMillis()
            val skip = when {
                !Brain.gateConfigured() -> "portão não configurado"
                st == GateInfo.State.OFFLINE || st == GateInfo.State.NOT_SET -> "portão ${st?.name}"
                // abrir logo depois de o Jarvis mandar: ele ainda está andando
                !close && now - Brain.lastCommandAt in 0 until TRAVEL_MS -> "o Jarvis acabou de acionar o portão"
                !close && Brain.openedByMeWithin(2 * 60_000L) -> "o Jarvis abriu há menos de 2 minutos"
                close && st == GateInfo.State.CLOSED -> "o portão está fechado (pelo sensor ou marcado à mão)"
                close && st == GateInfo.State.CLOSING -> "o portão já está fechando"
                else -> null
            }
            if (skip != null) {
                Registro.i(TAG, "$why: não pergunto ($skip)")
                return
            }
            val question = if (close) ASK_CLOSE else ASK_OPEN
            Registro.i(TAG, "$why: " + (st?.let { "portão lido como ${it.name}; " } ?: "") + "perguntei: $question")
            Brain.askConfirm(question, close = close, flash = true) {
                if (close) closeWhenStopped(app) else Brain.doGate(close = false, origin = "pergunta da ré")
            }
            Handler(Looper.getMainLooper()).post { OverlayService.ask(app, question) }
        } catch (e: Exception) {
            Registro.w(TAG, "$why: ${e.message}")
        }
    }

    /** "Sim" para fechar: fecha já, ou assim que o portão terminar de abrir (sem parar no meio). */
    private fun closeWhenStopped(app: Context): String {
        // v85: com o relógio da central voltando, a conta dava uma espera de uma hora (e o portão fecharia do nada depois)
        val since = System.currentTimeMillis() - Brain.lastCommandAt
        val wait = if (since in 0 until TRAVEL_MS) TRAVEL_MS - since else 0L
        if (wait <= 0) return Brain.doGate(close = true, origin = "fechar depois da ré")
        closeAt = mono() + wait
        Thread({
            try {
                Thread.sleep(wait)
                Brain.reload(app)
                val r = Brain.doGate(close = true, origin = "fechar depois da ré")
                Registro.i(TAG, "você disse sim; esperei o portão terminar de abrir: $r")
            } catch (e: Exception) {
                Registro.w(TAG, "fechar: ${e.message}")
            } finally {
                closeAt = 0L
            }
        }, "fechar-portao").start()
        Registro.i(TAG, "fecho daqui a ${(wait + 999) / 1000} s, quando o portão terminar de abrir")
        return "Fecho assim que ele terminar de abrir."
    }
}
