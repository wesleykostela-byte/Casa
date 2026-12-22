package com.wesley.casanatv

import org.json.JSONObject

/**
 * v15: quando avisar sobre o portão (sem Android, para testar): esquecido aberto, e aberto de madrugada. Recebe cada leitura
 * e diz o que avisar. A memória cabe numa linha de texto ([guardar]), para o tempo aberto não recomeçar com o app.
 */
class RegraPortao(guardado: String = "") {
    /** As escolhas do site (Ajustes, no banco em ajustes/portao). */
    data class Ajuste(
        val esquecido: Boolean = true,
        val minutos: Int = 10,
        val madrugada: Boolean = true,
        /** A janela da madrugada: das [de] às [ate] horas. */
        val de: Int = 23,
        val ate: Int = 5,
    ) {
        fun naJanela(hora: Int): Boolean = when {
            de == ate -> true
            de < ate -> hora in de until ate
            else -> hora >= de || hora < ate
        }

        companion object {
            fun ler(json: String?): Ajuste {
                val o = try {
                    JSONObject(json ?: "{}")
                } catch (e: Exception) {
                    JSONObject()
                }
                val p = Ajuste()
                return Ajuste(
                    o.optBoolean("esquecido", p.esquecido),
                    o.optInt("minutos", p.minutos).coerceIn(2, 240),
                    o.optBoolean("madrugada", p.madrugada),
                    o.optInt("de", p.de).coerceIn(0, 23),
                    o.optInt("ate", p.ate).coerceIn(0, 23),
                )
            }
        }
    }

    sealed class Aviso {
        /** Aberto há [minutos]. */
        data class Esquecido(val minutos: Int) : Aviso()
        /** Fechou, depois de um aviso de esquecido; ficou aberto [minutos]. */
        data class Fechou(val minutos: Int) : Aviso()
        /** Abriu dentro da janela da madrugada. */
        object Abriu : Aviso()
    }

    /** Desde quando está aberto; 0 = fechado, ou ainda não vi. */
    @Volatile var abertoDesde = 0L
        private set
    /** O Wesley disse no site que vai deixar aberto: sem avisos até fechar. */
    @Volatile var quieto = false
        private set
    private var avisos = 0
    private var ultimoAviso = 0L
    /** Já vi o portão fechado: só assim uma leitura de aberto quer dizer que ele abriu. */
    private var viuFechado = false

    init {
        val p = guardado.split('|')
        if (p.size == 5) {
            abertoDesde = p[0].toLongOrNull() ?: 0L
            avisos = p[1].toIntOrNull() ?: 0
            ultimoAviso = p[2].toLongOrNull() ?: 0L
            quieto = p[3] == "1"
            viuFechado = p[4] == "1"
        }
    }

    fun guardar(): String = listOf(abertoDesde, avisos, ultimoAviso, if (quieto) 1 else 0, if (viuFechado) 1 else 0).joinToString("|")

    /** Uma leitura: [aberto] (null = sem leitura: nada muda) às [hora] horas. */
    fun passo(agora: Long, aberto: Boolean?, hora: Int, aj: Ajuste): List<Aviso> {
        if (aberto == null) return emptyList()
        val out = ArrayList<Aviso>()
        if (!aberto) {
            if (abertoDesde != 0L && avisos > 0) out += Aviso.Fechou(minutos(agora))
            abertoDesde = 0L
            avisos = 0
            ultimoAviso = 0L
            quieto = false
            viuFechado = true
            return out
        }
        // o relógio andou para trás (acertou a hora): conta de novo a partir de agora
        if (abertoDesde > agora) abertoDesde = agora
        if (abertoDesde == 0L) {
            abertoDesde = agora
            if (viuFechado && aj.madrugada && aj.naJanela(hora)) out += Aviso.Abriu
            viuFechado = false
        }
        if (aj.esquecido && !quieto && agora >= proximo(aj)) {
            avisos++
            ultimoAviso = agora
            out += Aviso.Esquecido(minutos(agora))
        }
        return out
    }

    /** O primeiro aviso com os minutos escolhidos; outro meia hora depois; daí em diante, de hora em hora. */
    private fun proximo(aj: Ajuste): Long = when (avisos) {
        0 -> abertoDesde + aj.minutos * 60_000L
        1 -> ultimoAviso + 30 * 60_000L
        else -> ultimoAviso + 60 * 60_000L
    }

    private fun minutos(agora: Long): Int = Math.round((agora - abertoDesde) / 60_000.0).toInt().coerceAtLeast(1)

    /** "Vou deixar aberto": só vale com ele aberto, e até fechar. */
    fun calar() {
        if (abertoDesde != 0L) quieto = true
    }

    companion object {
        /** "10 min", "1 h", "1 h 25 min". */
        fun tempo(minutos: Int): String {
            val h = minutos / 60
            val m = minutos % 60
            return when {
                h == 0 -> "$m min"
                m == 0 -> "$h h"
                else -> "$h h $m min"
            }
        }
    }
}
