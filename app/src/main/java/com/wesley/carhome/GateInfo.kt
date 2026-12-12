package com.wesley.carhome

/** O que a tela principal mostra do portão, lido dos fins de curso do módulo. */
data class GateInfo(
    val state: State,
    /** Desde quando está assim (hora em que o módulo informou o sensor), se der para saber. */
    val since: Long? = null,
    /** Quando foi lido. */
    val readAt: Long = System.currentTimeMillis(),
    /** Explicação curta quando não dá para mostrar a posição. */
    val note: String? = null,
    /** Marcado à mão na tela (o sensor não tinha avisado): [since] é a hora da marcação. */
    val manual: Boolean = false,
) {
    enum class State {
        OPEN, CLOSED, OPENING, CLOSING,
        /** Parado entre os fins de curso. */
        PARTLY,
        /** Sem leitura confiável dos sensores (ainda não aprendeu, ou o módulo não tem sensor). */
        UNKNOWN,
        /** Módulo sem internet, ou a Tuya não respondeu. */
        OFFLINE,
        /** Portão não configurado. */
        NOT_SET,
    }

    val moving: Boolean get() = state == State.OPENING || state == State.CLOSING
}

/**
 * Marcação à mão do portão: você toca no estado (ou no desenho) e corrige o que a tela mostra, sem acionar nada.
 * Vale até o próximo comando do Jarvis ou até o sensor de fechado mudar.
 */
object GateManual {
    enum class Result { NONE, CLOSED, OPEN, CLEAR }

    /**
     * [state] "fechado", "aberto" ou "" (sem marcação); [base] o sensor de fechado na hora da marcação ("true",
     * "false" ou "" se não deu para ler); [fca] o sensor agora (null = sem leitura).
     */
    fun check(state: String, base: String, fca: Boolean?): Result = when {
        state != "fechado" && state != "aberto" -> Result.NONE
        fca != null && base.isNotEmpty() && fca.toString() != base -> Result.CLEAR
        state == "fechado" -> Result.CLOSED
        else -> Result.OPEN
    }
}

/** Distâncias e horas escritas do jeito que a tela mostra e a voz fala. */
object Fmt {
    private val BR = java.util.Locale("pt", "BR")

    /** "500 metros", "1 quilômetro", "3,2 quilômetros" (para ouvir). */
    fun spokenDistance(m: Float): String {
        if (m < 995) return "${(m / 10).roundToInt() * 10} metros"
        val km = "%.1f".format(BR, m / 1000).removeSuffix(",0")
        return if (km == "1") "1 quilômetro" else "$km quilômetros"
    }

    /** "320 m", "3,2 km" (para ler). */
    fun shortDistance(m: Float): String {
        if (m < 995) return "${(m / 10).roundToInt() * 10} m"
        return "%.1f".format(BR, m / 1000).removeSuffix(",0") + " km"
    }

    /** "07:49". */
    fun clock(ms: Long): String = java.text.SimpleDateFormat("HH:mm", BR).format(java.util.Date(ms))

    /** "07:49" se for hoje, "ontem, 18:20", ou "09/12, 18:20". */
    fun day(ms: Long, now: Long = System.currentTimeMillis()): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        val today = java.util.Calendar.getInstance().apply { timeInMillis = now }
        fun same(a: java.util.Calendar, b: java.util.Calendar) =
            a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) &&
                a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
        if (same(c, today)) return clock(ms)
        today.add(java.util.Calendar.DAY_OF_YEAR, -1)
        if (same(c, today)) return "ontem, " + clock(ms)
        return java.text.SimpleDateFormat("dd/MM", BR).format(java.util.Date(ms)) + ", " + clock(ms)
    }

    private fun Float.roundToInt(): Int = kotlin.math.round(this).toInt()
}
