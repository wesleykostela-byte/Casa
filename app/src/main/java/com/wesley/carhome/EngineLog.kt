package com.wesley.carhome

/**
 * O motor no registro, só quando muda: o modo de energia (o número da central e se ele é o EV), se o motor gira e, na
 * leitura completa (a cada minuto), o estado do motor, se está gerando e o estado de energia. Serve para conferir no
 * carro qual informação diz que o motor está parado no modo EV (12/12: no EV o motor aparecia ligado).
 */
internal object EngineLog {
    private var lastShort: String? = null
    private var lastFull: String? = null

    // v86: o liga e desliga do motor (no HEV ele liga e desliga a cada minuto ou dois na estrada) vira um resumo a cada
    // 10 minutos. Em 14/12 foram 217 linhas de motor em 3 horas de viagem.
    private const val WINDOW_MS = 10 * 60_000L
    private var winStart = 0L
    private var lastAt = 0L
    private var lastOn: Boolean? = null
    private var starts = 0
    private var onMs = 0L
    private var seenMs = 0L

    /** Chamado a cada leitura do carro que chega pelo ajudante; [full] = a leitura completa. */
    @Synchronized
    fun check(s: CarState, full: Boolean) {
        line(s, full)?.let { Registro.i("carro", it) }
        summary(s.engineOn, android.os.SystemClock.elapsedRealtime())?.let { Registro.i("carro", it) }
    }

    /** Para os testes: como o app recém-aberto (nada anotado ainda). */
    @Synchronized
    internal fun forget() {
        lastShort = null
        lastFull = null
        winStart = 0L
        lastAt = 0L
        lastOn = null
        starts = 0
        onMs = 0L
        seenMs = 0L
    }

    /**
     * Conta as partidas do motor e o tempo ligado ([on] = o motor ligado, como a tela mostra; [now] = relógio desde que a
     * central ligou). A cada 10 minutos devolve o resumo; null antes disso, ou se o motor ficou parado o tempo todo.
     */
    @Synchronized
    internal fun summary(on: Boolean?, now: Long): String? {
        if (winStart == 0L || now < winStart) {
            winStart = now
            lastAt = now
            lastOn = on
            starts = 0
            onMs = 0L
            seenMs = 0L
            return null
        }
        // uma falta de leituras (app fechado, central dormindo) não conta como motor ligado nem desligado
        val dt = (now - lastAt).coerceIn(0L, 60_000L)
        if (lastOn != null) {
            seenMs += dt
            if (lastOn == true) onMs += dt
        }
        if (on == true && lastOn == false) starts++
        lastAt = now
        if (on != null) lastOn = on
        if (now - winStart < WINDOW_MS) return null
        val text = if (starts > 0 || onMs > 0L) {
            val pct = if (seenMs > 0L) Math.round(onMs * 100.0 / seenMs) else 0L
            "motor nos últimos 10 min: ligou $starts vez(es), ligado $pct% do tempo"
        } else {
            null
        }
        winStart = now
        starts = 0
        onMs = 0L
        seenMs = 0L
        return text
    }

    /** A linha do registro, se algo mudou desde a última (null = nada novo). */
    @Synchronized
    internal fun line(s: CarState, full: Boolean): String? {
        val j = s.json
        fun v(k: String): String = if (j.has(k) && !j.isNull(k)) j.opt(k).toString() else "?"
        if (!j.has("modo_energia") && s.engineRpm == null) return null
        // v86: sem o "gira ou não" na conta do que mudou: o liga e desliga vai no resumo de 10 minutos ([summary])
        val short = "${v("modo_energia")}|${s.evMode}|${j.optBoolean("motor_sem_sinal")}"
        // v85: sem o "estado de energia" na conta do que mudou: ele troca quase a cada minuto (0, 2, 5: a bateria dando ou
        // recebendo energia) e em 13/12 fez 432 das ~1.070 linhas do dia. Ele continua escrito quando a linha sai.
        val fullKey = if (full) "$short|${v("motor_estado")}|${v("gerando")}" else null
        val changed = short != lastShort || (fullKey != null && fullKey != lastFull)
        lastShort = short
        if (fullKey != null) lastFull = fullKey
        if (!changed) return null
        val ev = when (s.evMode) {
            true -> " (EV)"
            false -> " (não é EV)"
            null -> ""
        }
        val rpm = when {
            j.optBoolean("motor_sem_sinal") -> "rotação sem sinal do motor (8191, vale como parado)"
            else -> s.engineRpm?.let { if (it > 0) "rotação ${CarState.num(it)} rpm" else "rotação 0" } ?: "rotação ?"
        }
        val shown = when (s.engineOn) {
            true -> "na tela: ligado"
            false -> "na tela: desligado"
            null -> "na tela: sem leitura"
        }
        var text = "motor: modo de energia ${v("modo_energia")}$ev, $rpm, $shown"
        if (full) {
            text += "; estado do motor ${v("motor_estado")}, potência ${v("motor_potencia")}, gerando ${v("gerando")}, " +
                "estado de energia ${v("estado_energia")}, modo de operação ${v("modo_operacao")}"
        }
        return text
    }
}
