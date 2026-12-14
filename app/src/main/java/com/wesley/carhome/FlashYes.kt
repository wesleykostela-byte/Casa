package com.wesley.carhome

import android.content.Context

/**
 * Sinal de luz alta = "sim" (Configurações > Portão). Enquanto o app espera a resposta de uma pergunta dele
 * ("Quer que eu abra o portão?"), lê a luz alta pelo ajudante do carro algumas vezes por segundo. A luz alta
 * ACENDENDO depois da pergunta (um sinal de luz, ou ligar a luz alta) responde "sim". Vale por 1 minuto.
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
    const val WINDOW_MS = 60_000L
    private const val TAG = "sinal de luz"

    /** A luz alta acendeu agora? (de apagada para acesa; sem leitura antes, não conta) */
    fun rising(prev: Int?, now: Int?): Boolean = prev == 0 && now != null && now > 0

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
                    if (rising(prev, v)) {
                        lastYesAt = System.currentTimeMillis()
                        Registro.i(TAG, "luz alta acendeu depois da pergunta (${reads} leituras)")
                        Brain.confirmByFlash(app, id)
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
