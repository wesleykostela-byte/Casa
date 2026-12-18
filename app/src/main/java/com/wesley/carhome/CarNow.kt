package com.wesley.carhome

import android.content.Context
import android.os.SystemClock

/**
 * v106 (auditoria de 17/12): a leitura mais nova do carro e o que ela diz agora, num lugar só, para as regras de
 * segurança (a câmera de ré livre, o portão pelo sinal de luz, o painel de instrumentos). A idade é pelo relógio desde
 * que a central ligou, que não pula quando o horário do carro muda.
 */
object CarNow {
    /** Desde quando o carro está ligado (relógio desde que a central ligou); 0 = desligado ou sem saber. */
    @Volatile var onAt = 0L

    /** A leitura mais nova entre a do painel, a do vigia e a completa. */
    fun latest(): CarState? = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt }

    fun ageMs(s: CarState, now: Long = SystemClock.elapsedRealtime()): Long = (now - s.gotAt).coerceAtLeast(0L)

    /** A leitura mais nova, se tiver até [maxAgeMs]. */
    fun fresh(maxAgeMs: Long): CarState? = latest()?.takeIf { ageMs(it) <= maxAgeMs }

    /** v116: uma ré lida vale até uma leitura nova dizer outra marcha, por no máximo 2 minutos sem leitura. */
    const val REVERSE_HOLD_MS = 2 * 60_000L

    /** A leitura mais nova que trouxe a marcha. */
    fun lastGear(): CarState? = newestGear(listOfNotNull(CarLink.live, CarLink.quick, CarLink.full))

    internal fun newestGear(states: List<CarState>): CarState? = states.filter { it.gear != null }.maxByOrNull { it.gotAt }

    /**
     * De ré agora: as janelas do Jarvis não podem cobrir a câmera.
     * v116 (auditoria USO2-04): a última marcha lida conta até uma leitura nova dizer outra. Antes só valia uma leitura de
     * até 3 s, e na partida (com as leituras atrasando) as janelas voltavam por instantes por cima da câmera de ré.
     */
    fun reversing(now: Long = SystemClock.elapsedRealtime()): Boolean = reversingIn(listOfNotNull(CarLink.live, CarLink.quick, CarLink.full), now)

    internal fun reversingIn(states: List<CarState>, now: Long): Boolean =
        newestGear(states)?.let { it.gear == "R" && ageMs(it, now) <= REVERSE_HOLD_MS } ?: false

    /**
     * Lê o carro agora (até [timeoutMs]) para uma decisão de segurança: a marcha e a velocidade de agora, não as de
     * alguns segundos atrás. Null = não deu para ler. Fora da linha da tela.
     */
    fun readNow(ctx: Context, timeoutMs: Int = 2_500): CarState? = try {
        CarState(CarLink.request(ctx.applicationContext, "painel", timeoutMs)).takeIf { it.gear != null || it.speed != null }
    } catch (e: Exception) {
        null
    }

    /** Há quanto tempo o carro está ligado (null = desligado ou sem saber). */
    fun onForMs(now: Long = SystemClock.elapsedRealtime()): Long? = onAt.takeIf { it > 0L }?.let { (now - it).coerceAtLeast(0L) }
}
