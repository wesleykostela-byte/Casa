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

    /** De ré agora (leitura de até 3 s): as janelas do Jarvis não podem cobrir a câmera. */
    fun reversing(): Boolean = fresh(3_000L)?.gear == "R"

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
