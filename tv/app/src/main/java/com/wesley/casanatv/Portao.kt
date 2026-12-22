package com.wesley.casanatv

import com.wesley.nuvem.PortaoFio
import java.io.IOException
import java.io.InterruptedIOException

/**
 * v15: fala com o módulo direto pela rede de casa ([Direto]) quando a ligação está de pé; senão, pela nuvem da Tuya.
 *
 * O portão pela TV. A TV fica dentro de casa, então não há a trava de distância do carro: o botão da TV vale como o
 * controle do portão. A lógica de acionar é a do carro (Brain.doGateLocked): no módulo da Garen, UM comando só (o
 * contrário do valor atual do gate1, que já é um pulso); nos outros, open/close ou o liga/desliga.
 */
class Portao(private val aj: Ajustes) {
    enum class Pos { FECHADO, ABERTO, ANDANDO, DESCONHECIDO }

    data class Info(val pos: Pos, val erro: String? = null, val em: Long = System.currentTimeMillis())

    @Volatile private var cliente: Tuya? = null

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
    fun ler(): Info = (lerDireto() ?: lerDaTuya()).also { if (it.pos != Pos.DESCONHECIDO) ultima = it }

    /** O botão e os valores de agora pela ligação direta; null = ela não está de pé, ou o módulo não disse o que preciso. */
    private fun direto(): Pair<String, Map<String, Any?>>? {
        val st = Direto.portao?.estado() ?: return null
        val g = aj.portaoCodigo.takeIf { it in st && Regex("^gate\\d+$").matches(it) } ?: "gate1".takeIf { it in st } ?: return null
        return if (asBool(st[g]) == null || asBool(st["${g}_fca"]) == null) null else g to st
    }

    /** O fim de curso de aberto deste módulo nunca avisa; se ele nem vier na resposta, vale "desligado". */
    private fun posDireta(g: String, st: Map<String, Any?>): Pos =
        posGaren(asBool(st["${g}_fca"]), asBool(st["${g}_fcf"]) ?: (if (aj.portaoSensor == "normal") null else false))

    /** v17: os valores de agora para o carro; o fim de curso de aberto, se o módulo não o mandou, vai como a tela da TV o lê. */
    fun paraOCarro(): Map<String, Any?>? = direto()?.let { (g, st) -> completo(g, st, aj.portaoSensor) }

    /** O módulo está respondendo pela rede de casa e diz tudo o que preciso: ler não gasta consulta da nuvem. */
    fun temDireto(): Boolean = direto() != null

    private fun lerDireto(): Info? = direto()?.let { (g, st) -> Info(posDireta(g, st)) }

    /** v17: onde o portão está pela ligação direta, sem nunca ir à nuvem (o carro está esperando). */
    fun ondeEsta(): Pos = lerDireto()?.pos ?: Pos.DESCONHECIDO

    private fun lerDaTuya(): Info {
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
     * v14: o estado antes de acionar. O valor de agora do botão diz qual valor é um pulso: sem ele, o comando ia às cegas e
     * podia não mexer o portão, com a tela dizendo "Acionei". Lê outra vez; falhando de novo, o erro sobe e a tela conta.
     */
    private fun lerParaAcionar(t: Tuya, id: String, botao: String?): Map<String, Any?> {
        val primeiro = try { t.readState(id) } catch (e: Exception) { emptyMap() }
        if (botao == null || asBool(primeiro[botao]) != null) return primeiro
        return t.readState(id)
    }

    /**
     * Aciona o portão (como o botão do controle). [mostrado] = o que a tela dizia na hora do aperto: se o portão está do
     * outro jeito, não mexe e avisa (v14: a leitura da tela pode ter alguns minutos). Devolve a frase para a tela. Lança
     * erro só se não souber o motivo. Fora da thread da tela.
     */
    fun acionar(mostrado: Pos? = null): String = synchronized(UM_POR_VEZ) {
        when {
            !aj.portaoPronto -> "O portão ainda não foi configurado. Abra Configurar (botão ≡)."
            System.currentTimeMillis() - ultimoComando in 0 until ESPERA_MS -> "Calma: o portão acabou de receber um comando."
            else -> acionarDireto(mostrado) ?: acionarPelaNuvem(mostrado)
        }
    }

    /** O que a tela diz depois de um comando que saiu, conforme onde o portão estava. */
    private fun frase(antes: Pos): String = when (antes) {
        Pos.FECHADO -> "Abrindo o portão."
        Pos.ABERTO -> "Fechando o portão."
        else -> "Acionei o portão."
    }

    /** Pela rede de casa. null = a ligação não está de pé, ou caiu antes de o comando sair: aí vai pela nuvem. */
    private fun acionarDireto(mostrado: Pos?): String? {
        if (direto() == null || Direto.portao?.atualizar() != true) return null
        val (g, st) = direto() ?: return null
        val pos = posDireta(g, st)
        if (pos != Pos.DESCONHECIDO) ultima = Info(pos)
        discorda(mostrado, pos)?.let { return it }
        val confirmou = try {
            Direto.portao?.mandar(g, asBool(st[g]) != true) ?: return null
        } catch (e: IOException) {
            return null
        }
        ultimoComando = System.currentTimeMillis()
        return if (confirmou) frase(pos) else "Mandei o comando, mas o portão não confirmou. Olhe o portão antes de apertar de novo."
    }

    /**
     * v15: o botão do site, que só fecha: com o portão já fechado, andando ou sem leitura, não mexe. Devolve se deu certo e a
     * frase.
     */
    fun fechar(): Pair<Boolean, String> {
        val i = ler()
        return when (i.pos) {
            Pos.FECHADO -> true to "O portão já está fechado."
            Pos.ANDANDO -> false to "O portão está andando. Espere ele parar."
            Pos.DESCONHECIDO -> false to (i.erro ?: "O sensor não diz se o portão está aberto: não mexi.")
            Pos.ABERTO -> acionar(Pos.ABERTO).let { m -> (m.startsWith("Fechando") || m.contains("já está fechado")) to m }
        }
    }

    /** v17: um pulso pedido pelo carro ([PortaoDoCarro]): um comando de cada vez, com a tela da TV e o site. */
    fun pulsarPeloCarro(codigo: String, valor: Boolean): PortaoFio.Resposta = synchronized(UM_POR_VEZ) {
        pulsar(Direto.portao, codigo, valor) { ultimoComando = System.currentTimeMillis() }
    }

    private fun acionarPelaNuvem(mostrado: Pos?): String {
        val t = tuya() ?: return "O portão ainda não foi configurado. Abra Configurar (botão ≡)."
        val id = aj.portaoId
        var enviado = false
        try {
            val p = t.profile(id)
            val g = gatilho(p)
            val st = lerParaAcionar(t, id, g)
            if (g != null) {
                val pos = posGaren(asBool(st["${g}_fca"]), asBool(st["${g}_fcf"]))
                if (pos != Pos.DESCONHECIDO) ultima = Info(pos)
                discorda(mostrado, pos)?.let { return it }
                val atual = asBool(st[g]) == true
                enviado = true
                t.send(id, g, !atual)
                ultimoComando = System.currentTimeMillis()
                return frase(pos)
            }
            val sensor = st.entries.firstOrNull { (k, v) -> asBool(v) != null && k.lowercase() in SENSORES }
            val aberto = asBool(sensor?.value)
            if (aberto != null) {
                val pos = if (aberto) Pos.ABERTO else Pos.FECHADO
                ultima = Info(pos)
                discorda(mostrado, pos)?.let { return it }
            }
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

        /** A tela e o site acionam o mesmo portão: um de cada vez. */
        private val UM_POR_VEZ = Any()

        /** Quando este app acionou por último (para não apertar duas vezes seguidas e para saber que está andando). */
        @Volatile var ultimoComando = 0L
            private set

        /**
         * v17: um pulso pela rede de casa, para o carro, que já olhou o estado e decidiu (se a ligação daqui não serve, ele vai
         * pela nuvem dele). Pergunta ao módulo antes: [valor] só é um pulso se o botão está no valor contrário. Não vale aqui a
         * espera entre dois comandos da tela da TV: o carro tem a dele, e "pediu de novo" é de propósito. [saiu] = o comando foi.
         */
        internal fun pulsar(d: PortaoDireto?, codigo: String, valor: Boolean, saiu: () -> Unit = {}): PortaoFio.Resposta {
            fun nao(porque: String) = PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, porque)
            if (d == null || !d.vivo) return nao("a TV está sem ligação com o portão")
            if (!d.atualizar(PortaoDoCarro.CONFERE_MS)) return nao("o módulo do portão não respondeu")
            val atual = d.estado()?.get(codigo) as? Boolean ?: return nao("o módulo não diz o valor de $codigo")
            if (atual == valor) return PortaoFio.Resposta(PortaoFio.Houve.MUDOU, "o portão acabou de ser acionado")
            val confirmou = try {
                d.mandar(codigo, valor, 3_000L)
            } catch (e: IOException) {
                return nao(e.message ?: "o comando não saiu")
            }
            saiu()
            return if (confirmou) PortaoFio.Resposta(PortaoFio.Houve.CONFIRMOU)
            else PortaoFio.Resposta(PortaoFio.Houve.SEM_CONFIRMAR, "o módulo não respondeu ao comando")
        }

        /** v14: a última leitura boa, da tela ou do vigia: as duas leem o mesmo portão. */
        @Volatile var ultima: Info? = null
            private set

        /** v14: a tela dizia uma coisa e o portão está do outro jeito: a frase que explica (null = está como a tela dizia). */
        fun discorda(mostrado: Pos?, agora: Pos): String? = when {
            mostrado == Pos.FECHADO && agora == Pos.ABERTO -> "O portão já está aberto. Aperte de novo para fechar."
            mostrado == Pos.ABERTO && agora == Pos.FECHADO -> "O portão já está fechado. Aperte de novo para abrir."
            else -> null
        }

        private val SENSORES = listOf("doorcontact_state", "door_state", "contact_state", "door_contact_state")

        internal fun completo(g: String, st: Map<String, Any?>, sensor: String): Map<String, Any?> =
            if (st["${g}_fcf"] is Boolean || sensor == "normal") st else st + ("${g}_fcf" to false)

        fun motivo(e: Exception): String {
            val m = e.message.orEmpty()
            return when {
                // v14: o plano grátis da Tuya (IoT Core) tem prazo e cota por mês
                m.contains("28841002") || (m.contains("subscription", true) && m.contains("expired", true)) ->
                    "O plano grátis da Tuya venceu. Renove em platform.tuya.com, em Cloud, IoT Core. Até lá, use o controle."
                m.contains("28841004") || m.contains("quota", true) ->
                    "Acabaram as consultas grátis da Tuya deste mês. Até o dia 1º, use o controle do portão."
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
