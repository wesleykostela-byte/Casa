package com.wesley.casanatv

import java.io.IOException
import java.io.InterruptedIOException

/**
 * O portão pela TV. A TV fica dentro de casa, então não há a trava de distância do carro: o botão da TV vale como o
 * controle do portão. A lógica de acionar é a do carro (Brain.doGateLocked): no módulo da Garen, UM comando só (o
 * contrário do valor atual do gate1, que já é um pulso); nos outros, open/close ou o liga/desliga.
 */
class Portao(private val aj: Ajustes) {
    enum class Pos { FECHADO, ABERTO, ANDANDO, DESCONHECIDO }

    data class Info(val pos: Pos, val erro: String? = null, val em: Long = System.currentTimeMillis())

    @Volatile private var cliente: Tuya? = null

    /** Quando a TV acionou por último (para não apertar duas vezes seguidas e para saber que está andando). */
    @Volatile var ultimoComando = 0L
        private set

    private fun tuya(): Tuya? {
        if (!aj.portaoPronto) return null
        val url = aj.tuyaUrl
        val id = aj.tuyaId
        val sec = aj.tuyaSecret
        cliente?.takeIf { it.sameConfig(url, id, sec) }?.let { return it }
        return Tuya(url, id, sec, aj.guardaTuya).also { cliente = it }
    }

    /** Esquece o cliente e o jeito guardado de falar com o módulo (depois de mudar a configuração). */
    fun recomecar() {
        cliente?.forget(aj.portaoId)
        cliente = null
    }

    /** Confere o Access ID e o Secret. Lança erro com o motivo. */
    fun testar() {
        val t = tuya() ?: throw IOException("faltam o Access ID, o Secret ou o ID do portão")
        t.testConnection()
    }

    fun online(): Boolean? = tuya()?.online(aj.portaoId)

    private fun asBool(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is String -> if (v.equals("true", true)) true else if (v.equals("false", true)) false else null
        else -> null
    }

    /** O "botão" do módulo da Garen (gate1, gate2...), ou null se não for esse módulo. */
    private fun gatilho(p: Tuya.Profile): String? {
        val bools = p.funcs.filter { Tuya.isBool(it.type) }.map { it.code }
        if (aj.portaoCodigo in bools && Regex("^gate\\d+$").matches(aj.portaoCodigo)) return aj.portaoCodigo
        return if ("gate1" in bools) "gate1" else null
    }

    /** Onde o portão está agora. Lê a Tuya (fora da thread da tela). */
    fun ler(): Info {
        val t = tuya() ?: return Info(Pos.DESCONHECIDO, "O portão ainda não foi configurado.")
        val id = aj.portaoId
        return try {
            val p = t.profile(id)
            val st = t.readState(id)
            val g = gatilho(p)
            if (g != null) Info(posGaren(asBool(st["${g}_fca"]), asBool(st["${g}_fcf"])))
            else {
                val sensor = st.entries.firstOrNull { (k, v) -> asBool(v) != null && k.lowercase() in SENSORES }
                when (asBool(sensor?.value)) {
                    true -> Info(Pos.ABERTO)
                    false -> Info(Pos.FECHADO)
                    null -> Info(Pos.DESCONHECIDO)
                }
            }
        } catch (e: Exception) {
            Info(Pos.DESCONHECIDO, motivo(e))
        }
    }

    private fun posGaren(fca: Boolean?, fcf: Boolean?): Pos {
        if (fca == null || fcf == null) return Pos.DESCONHECIDO
        val mapa = when (aj.portaoSensor) {
            "normal" -> "normal"
            "desligado" -> return Pos.DESCONHECIDO
            else -> "invertido"
        }
        val noFechado = if (mapa == "invertido") fca else fcf
        val noAberto = if (mapa == "invertido") fcf else fca
        val andando = System.currentTimeMillis() - ultimoComando in 0 until ANDAR_MS
        return when {
            noFechado && !noAberto -> Pos.FECHADO
            noAberto && !noFechado -> Pos.ABERTO
            noAberto && noFechado -> Pos.ANDANDO
            // o sensor de aberto deste módulo nunca avisa: os dois desligados = aberto, ou andando logo depois do comando
            andando -> Pos.ANDANDO
            else -> Pos.ABERTO
        }
    }

    /**
     * Aciona o portão (como o botão do controle). Devolve a frase para a tela. Lança erro só se não souber o motivo.
     * Fora da thread da tela.
     */
    @Synchronized
    fun acionar(): String {
        val t = tuya() ?: return "O portão ainda não foi configurado. Abra Configurar (botão ≡)."
        val id = aj.portaoId
        val agora = System.currentTimeMillis()
        if (agora - ultimoComando in 0 until ESPERA_MS) return "Calma: o portão acabou de receber um comando."
        var enviado = false
        try {
            val p = t.profile(id)
            val st = try { t.readState(id) } catch (e: Exception) { emptyMap() }
            val g = gatilho(p)
            if (g != null) {
                val pos = posGaren(asBool(st["${g}_fca"]), asBool(st["${g}_fcf"]))
                val atual = asBool(st[g]) == true
                enviado = true
                t.send(id, g, !atual)
                ultimoComando = System.currentTimeMillis()
                return when (pos) {
                    Pos.FECHADO -> "Abrindo o portão."
                    Pos.ABERTO -> "Fechando o portão."
                    else -> "Acionei o portão."
                }
            }
            val sensor = st.entries.firstOrNull { (k, v) -> asBool(v) != null && k.lowercase() in SENSORES }
            val aberto = asBool(sensor?.value)
            val fechar = aberto == true
            val control = p.funcs.firstOrNull { Tuya.isEnum(it.type) && it.values.contains("\"open\"") && it.values.contains("\"close\"") }
            if (control != null) {
                enviado = true
                t.send(id, control.code, if (fechar) "close" else "open")
                ultimoComando = System.currentTimeMillis()
                return if (fechar) "Fechando o portão." else "Abrindo o portão."
            }
            val bools = p.funcs.filter { Tuya.isBool(it.type) }
            val code = when {
                bools.isEmpty() || bools.any { it.code == aj.portaoCodigo } -> aj.portaoCodigo
                else -> bools.firstOrNull { it.code.startsWith("switch") }?.code ?: bools.first().code
            }
            val garagem = sensor != null || p.category == "ckmkzq"
            val modo = aj.portaoModo.let { if (it == "auto") (if (garagem) "abre_fecha" else "pulso") else it }
            enviado = true
            when (modo) {
                "abre_fecha" -> t.send(id, code, !fechar)
                "alternar" -> t.send(id, code, asBool(st[code]) != true)
                else -> t.pulse(id, code)
            }
            ultimoComando = System.currentTimeMillis()
            return when (aberto) {
                true -> "Fechando o portão."
                false -> "Abrindo o portão."
                null -> "Acionei o portão."
            }
        } catch (e: Exception) {
            if (enviado && e is InterruptedIOException) {
                // o comando saiu e a resposta não veio: pode ter acionado (não apertar de novo logo em seguida)
                ultimoComando = System.currentTimeMillis()
                return "Mandei o comando, mas a Tuya não confirmou. Olhe o portão antes de apertar de novo."
            }
            return motivo(e)
        }
    }

    companion object {
        /** Quanto tempo depois de um comando o portão ainda pode estar andando (no registro do carro ele levou uns 15 s). */
        const val ANDAR_MS = 30_000L
        /** Um segundo comando logo depois do primeiro pararia o portão no meio. */
        const val ESPERA_MS = 4_000L
        private val SENSORES = listOf("doorcontact_state", "door_state", "contact_state", "door_contact_state")

        fun motivo(e: Exception): String {
            val m = e.message.orEmpty()
            return when {
                m.contains("permission", true) || m.contains("1106") ->
                    "A Tuya não deu permissão para comandar o portão (deixe o portão como Controllable na plataforma da Tuya)."
                m.contains("offline", true) || m.contains("2001") -> "O módulo do portão está sem internet."
                m.contains("sign invalid", true) || m.contains("1004") -> "O Access Secret da Tuya está errado."
                m.contains("clientId", true) || m.contains("1005") -> "O Access ID da Tuya está errado."
                e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException ->
                    "A TV está sem internet para falar com o portão."
                else -> "Não consegui falar com o portão: $m"
            }
        }
    }
}
