package com.wesley.carhome

/**
 * O motor no registro, só quando muda: o modo de energia (o número da central e se ele é o EV), se o motor gira e, na
 * leitura completa (a cada minuto), o estado do motor, se está gerando e o estado de energia. Serve para conferir no
 * carro qual informação diz que o motor está parado no modo EV (12/12: no EV o motor aparecia ligado).
 */
internal object EngineLog {
    private var lastShort: String? = null
    private var lastFull: String? = null

    /** Chamado a cada leitura do carro que chega pelo ajudante; [full] = a leitura completa. */
    @Synchronized
    fun check(s: CarState, full: Boolean) {
        line(s, full)?.let { Registro.i("carro", it) }
    }

    /** Para os testes: como o app recém-aberto (nada anotado ainda). */
    @Synchronized
    internal fun forget() {
        lastShort = null
        lastFull = null
    }

    /** A linha do registro, se algo mudou desde a última (null = nada novo). */
    @Synchronized
    internal fun line(s: CarState, full: Boolean): String? {
        val j = s.json
        fun v(k: String): String = if (j.has(k) && !j.isNull(k)) j.opt(k).toString() else "?"
        if (!j.has("modo_energia") && s.engineRpm == null) return null
        val turning = (s.engineRpm ?: 0) > 0
        val short = "${v("modo_energia")}|${s.evMode}|$turning|${j.optBoolean("motor_sem_sinal")}"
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
