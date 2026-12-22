package com.wesley.casanatv

import org.json.JSONArray
import org.json.JSONObject

/**
 * v11: os modelos do Claude que o vigia usa, com o preço em dólar por milhão de tokens (tabela da Anthropic de dezembro de
 * 2026; no Haiku, para pedidos de até 100 mil tokens, bem acima dos daqui) e o quanto cada um pensa antes de responder.
 */
enum class Modelo(val id: String, val nome: String, val chave: String, val entrada: Double, val saida: Double, val esforco: String) {
    HAIKU("claude-haiku-5-5", "Haiku 5.5", "haiku", 0.10, 0.50, "medium"),
    SONNET("claude-sonnet-5-6", "Sonnet 5.6", "sonnet", 2.0, 10.0, "low");

    fun custo(tokensEntrada: Int, tokensSaida: Int): Double = tokensEntrada * entrada / 1e6 + tokensSaida * saida / 1e6
}

/**
 * v11: monta o pedido e lê a resposta da API do Claude (sem Android nem internet: os testes rodam no computador).
 *
 * A resposta vem num JSON com o formato combinado ("structured outputs"), em vez da ferramenta obrigatória de antes: com
 * ela o Haiku respondia sem pensar, e o Sonnet 5.6 nem aceita. Agora os dois podem pensar antes de responder.
 */
object Pedido {
    class Lida(val json: JSONObject?, val texto: String, val entrada: Int, val saida: Int, val parou: String)

    fun corpo(
        modelo: Modelo,
        sistema: String,
        conteudo: JSONArray,
        maxTokens: Int,
        esquema: JSONObject? = null,
        /** false = responde direto (só o Haiku deixa desligar; o Sonnet 5.6 sempre pensa). */
        pensar: Boolean = true,
    ): JSONObject {
        val saida = JSONObject().put("effort", modelo.esforco)
        if (esquema != null) saida.put("format", JSONObject().put("type", "json_schema").put("schema", esquema))
        val o = JSONObject()
            .put("model", modelo.id)
            .put("max_tokens", maxTokens)
            .put("system", sistema)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", conteudo)))
            .put("output_config", saida)
        if (!pensar && modelo == Modelo.HAIKU) o.put("thinking", JSONObject().put("type", "disabled"))
        return o
    }

    /** O texto, o JSON (quando havia formato e a resposta terminou bem), os tokens e por que parou. */
    fun ler(resposta: String, comEsquema: Boolean): Lida {
        val o = JSONObject(resposta)
        val uso = o.optJSONObject("usage")
        // o que vai ou volta do cache também é entrada (aqui não se usa cache; a conta fica certa se um dia usar)
        val entrada = (uso?.optInt("input_tokens") ?: 0) + (uso?.optInt("cache_creation_input_tokens") ?: 0) + (uso?.optInt("cache_read_input_tokens") ?: 0)
        val saida = uso?.optInt("output_tokens") ?: 0
        val sb = StringBuilder()
        val c = o.optJSONArray("content") ?: JSONArray()
        for (i in 0 until c.length()) {
            // a resposta pode começar com blocos de "thinking": só o texto interessa
            val b = c.optJSONObject(i) ?: continue
            if (b.optString("type") == "text") sb.append(b.optString("text"))
        }
        val texto = sb.toString().trim()
        val parou = o.optString("stop_reason")
        val json = if (comEsquema && parou == "end_turn") {
            try {
                JSONObject(texto)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        return Lida(json, texto, entrada, saida, parou)
    }

    /** Por que a resposta não serve, em português; null = terminou bem. */
    fun problema(parou: String): String? = when (parou) {
        "end_turn", "stop_sequence" -> null
        "max_tokens" -> "a resposta do Claude veio cortada"
        "refusal" -> "o Claude preferiu não responder sobre estas fotos"
        "schema_enforcement_failed" -> "o Claude não respondeu no formato combinado"
        else -> "o Claude parou no meio ($parou)"
    }

    /** O erro da API em português (sem a chave). */
    fun motivo(codigo: Int, corpo: String, modelo: Modelo): String {
        val msg = try {
            JSONObject(corpo).optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) {
            ""
        }
        return when {
            codigo == 401 -> "a chave do Claude está errada"
            codigo == 403 -> "a chave do Claude não tem permissão"
            msg.contains("credit balance", true) -> "a conta da API do Claude está sem crédito"
            limiteDeGasto(corpo) -> "a API do Claude chegou no limite de gasto do mês"
            codigo == 429 -> "o Claude pediu para esperar (limite de uso)"
            codigo == 529 || codigo >= 500 -> "o Claude está sobrecarregado agora"
            codigo == 404 -> "o ${modelo.nome} não está disponível nesta chave"
            else -> "erro $codigo do Claude" + (if (msg.isNotBlank()) " (${msg.take(100)})" else "")
        }
    }

    /** Acabou o gasto do mês (o teto da conta ou o que o Wesley definiu no Console): não adianta tentar de novo. */
    fun limiteDeGasto(corpo: String): Boolean =
        corpo.contains("usage limits", true) || corpo.contains("enforced_spend_limit_reached", true)

    /** Um objeto do formato: todos os campos obrigatórios e nada além deles (regras da API). */
    fun objeto(vararg campos: Pair<String, JSONObject>): JSONObject {
        val p = JSONObject()
        val r = JSONArray()
        for ((k, v) in campos) {
            p.put(k, v)
            r.put(k)
        }
        return JSONObject().put("type", "object").put("properties", p).put("required", r).put("additionalProperties", false)
    }

    fun texto(descricao: String): JSONObject = JSONObject().put("type", "string").put("description", descricao)

    fun simNao(descricao: String): JSONObject = JSONObject().put("type", "boolean").put("description", descricao)

    fun opcoes(descricao: String, vararg valores: String): JSONObject =
        JSONObject().put("type", "string").put("enum", JSONArray(valores.toList())).put("description", descricao)

    fun lista(descricao: String, item: JSONObject): JSONObject =
        JSONObject().put("type", "array").put("items", item).put("description", descricao)
}

/**
 * v11: o que o Wesley marcou no site como "não é útil": um exemplo (o título e a descrição do evento) e, se ele quis, o
 * porquê nas palavras dele. Entra no pedido, para movimentos parecidos não serem guardados.
 */
object Ignorar {
    const val MAXIMO = 15

    /** Os mais novos, uma linha para cada, do JSON de ajustes/ignorar ({"<id>": {titulo, descricao, motivo}}). */
    fun ler(json: String?): List<String> {
        val o = try {
            JSONObject(json ?: return emptyList())
        } catch (e: Exception) {
            return emptyList()
        }
        return o.keys().asSequence().toList().sortedDescending().take(MAXIMO).mapNotNull { k ->
            val i = o.optJSONObject(k) ?: return@mapNotNull null
            val titulo = limpo(i.optString("titulo"), 60)
            val motivo = limpo(i.optString("motivo"), 160)
            val descricao = limpo(i.optString("descricao"), 160)
            when {
                titulo.isBlank() && motivo.isBlank() -> null
                motivo.isNotBlank() -> "- $titulo ($descricao) Porque: $motivo"
                else -> "- $titulo ($descricao)"
            }
        }
    }

    private fun limpo(s: String, max: Int) = s.replace(Regex("\\s+"), " ").trim().take(max)

    /** O trecho do pedido; vazio = nada marcado ainda. */
    fun texto(exemplos: List<String>): String =
        if (exemplos.isEmpty()) "" else "\nO dono da casa marcou estes movimentos como sem utilidade:\n" + exemplos.joinToString("\n") +
            "\nPara movimentos do mesmo tipo, use relevante=false. Mesmo assim, nunca descarte gente de madrugada (das 22h às 6h), " +
            "alguém forçando ou pulando o portão, nem desconhecido mexendo nos veículos."
}

/** v11: o que o Claude viu num movimento. */
class Analise(
    val titulo: String,
    val descricao: String,
    val etiquetas: List<String>,
    /** garagem, portao ou rua: quem só passa na rua não interessa. */
    val onde: String,
    /** Vale a pena guardar. */
    val relevante: Boolean,
    /** alta, media ou baixa: o quanto as fotos mostram com clareza o que aconteceu. */
    val certeza: String,
    val modelo: Modelo,
    val custo: Double,
    /** v15: os veículos da casa que foram embora neste movimento ("byd", "moto_casa"). */
    val saiu: List<String> = emptyList(),
) {
    companion object {
        val ETIQUETAS = listOf("pessoa", "entrega", "byd", "moto_casa", "carro", "moto", "bicicleta", "animal", "nada")

        private val VEICULOS = setOf("byd", "moto_casa", "carro", "moto", "bicicleta")
        private val DA_CASA = listOf("byd", "moto_casa")

        /** O formato da resposta. "mudou" vem primeiro: comparar as fotos antes de decidir evita "moto parada na garagem". */
        fun esquema(): JSONObject = Pedido.objeto(
            "mudou" to Pedido.texto("O que mudou de uma foto para a outra, em poucas palavras; \"nada\" se só a lente girou ou a luz mudou."),
            "titulo" to Pedido.texto("No máximo 5 palavras."),
            "descricao" to Pedido.texto("1 ou 2 frases curtas sobre o que aconteceu."),
            "etiquetas" to Pedido.lista(
                "Quem ou o que se mexeu.",
                JSONObject().put("type", "string").put("enum", JSONArray(ETIQUETAS)),
            ),
            "onde" to Pedido.opcoes(
                "garagem = dentro da casa; portao = no portão, parado em frente, entrando ou saindo; rua = só passando na rua ou na calçada.",
                "garagem", "portao", "rua",
            ),
            "saiu" to Pedido.lista(
                "Os veículos da casa que foram embora: estavam na garagem no começo e saíram para a rua. Vazio quando nenhum saiu, ou quando só chegou, manobrou ou ficou parado.",
                JSONObject().put("type", "string").put("enum", JSONArray(DA_CASA)),
            ),
            "relevante" to Pedido.simNao("false quando não há pessoa, animal nem veículo se mexendo, ou quando não vale a pena guardar."),
            "certeza" to Pedido.opcoes("O quanto as fotos deixam claro o que aconteceu.", "alta", "media", "baixa"),
        )

        private fun palavras(a: JSONArray?, aceitas: List<String>): List<String> =
            if (a == null) emptyList() else (0 until a.length()).map { a.optString(it).trim().lowercase() }.filter { it in aceitas }.distinct()

        fun ler(o: JSONObject, modelo: Modelo, custo: Double): Analise {
            val foi = palavras(o.optJSONArray("saiu"), DA_CASA)
            val uteis = (palavras(o.optJSONArray("etiquetas"), ETIQUETAS).filter { it != "nada" } + foi).distinct()
            val onde = o.optString("onde").trim().lowercase().takeIf { it in listOf("garagem", "portao", "rua") } ?: "garagem"
            // nada mudou de uma foto para a outra e só se veem veículos: estavam parados
            val parados = o.optString("mudou").trim().trimEnd('.').equals("nada", true) && uteis.all { it in VEICULOS }
            val saiu = if (parados) emptyList() else foi
            return Analise(
                o.optString("titulo").trim().take(60).ifBlank { "Movimento na garagem" },
                o.optString("descricao").trim().take(400),
                uteis,
                onde,
                // um veículo da casa indo embora sempre interessa, mesmo com a cena já na rua
                saiu.isNotEmpty() || (o.optBoolean("relevante", true) && uteis.isNotEmpty() && onde != "rua" && !parados),
                o.optString("certeza").trim().lowercase().takeIf { it in listOf("alta", "media", "baixa") } ?: "media",
                modelo,
                custo,
                saiu,
            )
        }
    }
}
