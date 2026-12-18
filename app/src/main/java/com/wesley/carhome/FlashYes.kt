package com.wesley.carhome

import android.content.Context

/**
 * Sinal de luz alta = "sim" (Configurações > Portão). Enquanto o app espera a resposta de uma pergunta do portão
 * ("Quer que eu abra o portão?"), lê a luz alta pelo ajudante do carro algumas vezes por segundo. Um sinal curto (acesa
 * por até 1,2 s) depois da pergunta responde "sim". v106: vale por 20 s, só nas perguntas do portão e devagar (antes
 * qualquer acender valia por 1 minuto, em qualquer pergunta).
 *
 * Por que: na ré, com o portão perto do carro, o sensor de estacionamento apita alto e o reconhecimento de voz
 * não entende a resposta (registro de 11/12, 21:31). A central informa a luz alta: 1 acesa, 0 apagada
 * (diagnósticos de 11/12, 21:22 e 21:34).
 *
 * Andar com a luz alta já acesa não responde nada: a primeira leitura só marca o ponto de partida, e conta só
 * a passagem de apagada para acesa.
 */
object FlashYes {
    const val POLL_MS = 150L
    /** v106: 20 s (era 1 minuto): ligar a luz alta para enxergar, bem depois da pergunta, não responde mais. */
    const val WINDOW_MS = 20_000L
    /** v106: um sinal de verdade (aceso por até 1,2 s), não ligar a luz alta e deixar. */
    const val MAX_ON_MS = 1_200L
    private const val TAG = "sinal de luz"

    /** A luz alta acendeu agora? (de apagada para acesa; sem leitura antes, não conta) */
    fun rising(prev: Int?, now: Int?): Boolean = prev == 0 && now != null && now > 0

    /** v106: a luz alta apagou agora, depois de acesa por até [MAX_ON_MS] (um sinal curto)? [riseAt] 0 = não viu acender. */
    fun shortFlashEnded(prev: Int?, now: Int?, riseAt: Long, at: Long): Boolean =
        prev != null && prev > 0 && now == 0 && riseAt > 0L && at - riseAt in 0..MAX_ON_MS

    private val lock = Any()
    @Volatile private var watching = 0L
    @Volatile private var running = false

    /** true enquanto lê a luz alta (o vigia do carro deixa a leitura completa para depois). */
    val active: Boolean get() = running

    @Volatile private var lastYesAt = 0L

    /** Um sinal de luz respondeu "sim" há menos de [ms]? (os dois sinais não chamam o Jarvis logo depois) */
    fun answeredWithin(ms: Long): Boolean = System.currentTimeMillis() - lastYesAt < ms

    /** Começa a ler a luz alta para a pergunta [id] (se a opção estiver ligada). */
    fun watch(ctx: Context, id: Long) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!cfg.gateFlashYes || !cfg.carEnabled) return
        synchronized(lock) {
            watching = id
            if (running) return
            running = true
        }
        Thread({ loop(app) }, "sinal-de-luz").apply { isDaemon = true }.start()
    }

    private fun loop(app: Context) {
        var id = -1L
        var prev: Int? = null
        var riseAt = 0L
        var misses = 0
        var reads = 0
        try {
            while (true) {
                synchronized(lock) {
                    if (!Brain.flashWaiting(watching)) {
                        running = false
                        return
                    }
                    // pergunta nova: novo ponto de partida
                    if (watching != id) {
                        id = watching
                        prev = null
                        riseAt = 0L
                    }
                }
                val v = try {
                    // v85: 3 s (com 1,5 s, a central ocupada respondia tarde, e duas demoras seguidas reabriam o ajudante bem
                    // na hora da resposta)
                    val r = CarLink.request(app, "farol", 3000)
                    if (r.optBoolean("ok")) r.optInt("farol_alto", -1).takeIf { it >= 0 } else null
                } catch (e: Exception) {
                    null
                }
                if (v == null) {
                    if (++misses >= 8) {
                        Registro.i(TAG, "a central não informou a luz alta agora: o sinal de luz não vale para esta pergunta")
                        synchronized(lock) {
                            // não fica tentando: só volta com a próxima pergunta
                            if (watching == id) {
                                running = false
                                return
                            }
                        }
                        misses = 0
                    }
                } else {
                    misses = 0
                    reads++
                    val at = System.currentTimeMillis()
                    if (rising(prev, v)) riseAt = at
                    if (shortFlashEnded(prev, v, riseAt, at)) {
                        riseAt = 0L
                        // v106: andando rápido não é resposta para o portão (é sinal para outro carro)
                        // v116 (auditoria USO2-04): sem a velocidade de agora, lê o carro; sem conseguir, não vale (antes
                        // valia a qualquer velocidade)
                        val speed = CarNow.fresh(3_000L)?.speed ?: CarNow.readNow(app)?.speed
                        if (speed == null) {
                            Registro.i(TAG, "sinal de luz sem a velocidade do carro: não vale como \"sim\"")
                        } else if (speed > GateFlash.MAX_KMH) {
                            Registro.i(TAG, "sinal de luz a ${speed.toInt()} km/h: não vale como \"sim\"")
                        } else {
                            lastYesAt = at
                            Registro.i(TAG, "sinal de luz depois da pergunta (${reads} leituras)")
                            Brain.confirmByFlash(app, id)
                        }
                    } else if (prev != null && prev > 0 && v == 0) {
                        riseAt = 0L
                    }
                    prev = v
                }
                Thread.sleep(POLL_MS)
            }
        } catch (e: InterruptedException) {
            synchronized(lock) { running = false }
        } catch (e: Throwable) {
            Registro.w(TAG, "parou: ${e.javaClass.simpleName}: ${e.message}")
            synchronized(lock) { running = false }
        }
    }
}
