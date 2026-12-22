package com.wesley.carhome

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Conversa com o Claude pela API da Anthropic (Messages API), com ferramentas
 * (tool use) para o Claude poder abrir o portão e controlar as luzes.
 */
class ClaudeClient(val apiKey: String, val model: String) {

    /**
     * O texto de sistema em duas partes. A fixa vai para o cache da API (v70): as ferramentas e as regras são iguais em
     * todo pedido (uns 6 mil tokens em 11 e 12/12) e, guardadas, a chamada seguinte paga 10% e começa a responder antes.
     * A do momento (hora e lugar) vem depois e não entra no cache.
     */
    class Prompt(val fixed: String, val live: String)

    private val http = Net.client(callTimeoutSeconds = 120, readTimeoutSeconds = 60)

    /** Vira true se a API recusar o cache (aí segue sem ele nesta sessão). */
    @Volatile var cacheRefused = false
        private set

    /** v127: vira true se o modelo configurado não aceitar o esforço (os mais antigos): segue sem ele nesta sessão. */
    @Volatile var effortRefused = false
        private set

    /** Pedido em andamento, para poder cancelar quando o usuário interrompe. */
    @Volatile private var currentCall: okhttp3.Call? = null
    @Volatile private var cancelled = false
    /** v85: quem pediu desistiu? (a janelinha fechou, outra fala começou). Conferido a cada rodada e antes de cada ferramenta. */
    @Volatile private var stopCheck: () -> Boolean = { false }

    /** Cancela a resposta que está chegando (o histórico desta fala é desfeito). */
    fun cancel() {
        cancelled = true
        try { currentCall?.cancel() } catch (e: Exception) { }
    }

    private fun stopped(): Boolean = cancelled || try { stopCheck() } catch (e: Exception) { false }

    private val history = mutableListOf<JSONObject>()

    private var toolRan = false

    /** Vira true se a API recusar a pesquisa na web (ex.: desativada na conta). */
    @Volatile var webSearchRefused = false
        private set

    fun sameConfig(key: String, m: String) = key == apiKey && m == model

    /** v85: apagar a conversa não espera a resposta em andamento (antes a tela travava até ela terminar). */
    @Volatile private var resetPending = false

    fun reset() {
        resetPending = true
        notes.clear()
    }

    /** v127: o que o app resolveu sozinho desde a última conversa, esperando para entrar nela (veja [note]). */
    private val notes = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()

    /**
     * v127: um pedido que o app resolveu sem o Claude ("abre o portão"). Entra na conversa do mesmo jeito que uma ação dele,
     * para o "agora fecha" de depois fazer sentido. Só guarda: quem põe no histórico é o próximo [chat].
     */
    fun note(userText: String, tool: String, result: String) {
        notes.add(userText to "$ACTIONS_MARK $tool: $result] $result")
        while (notes.size > 6) notes.poll()
    }

    @Synchronized
    fun chat(
        userText: String,
        tools: JSONArray,
        system: Prompt,
        webSearch: Boolean,
        onText: ((String) -> Unit)? = null,
        stop: () -> Boolean = { false },
        exec: (String, JSONObject) -> String,
    ): String {
        if (resetPending) {
            resetPending = false
            history.clear()
        }
        while (true) {
            val (said, done) = notes.poll() ?: break
            history.add(JSONObject().put("role", "user").put("content", said))
            history.add(JSONObject().put("role", "assistant").put("content", done))
        }
        cancelled = false
        stopCheck = stop
        if (stopped()) throw IOException("Canceled")
        val snapshot = history.toList()
        try {
            return runTurn(userText, tools, system, webSearch, onText, exec)
        } catch (e: IOException) {
            history.clear()
            // Um 400 com conversa anterior quase sempre é histórico que a API não aceita:
            // recomeça a conversa e tenta este pedido mais uma vez, sozinho.
            // (só se nenhuma ação já tiver sido executada, para nunca acionar o portão duas vezes)
            if (snapshot.isNotEmpty() && !toolRan && e.message.orEmpty().startsWith("API 400")) {
                try {
                    return runTurn(userText, tools, system, webSearch, onText, exec)
                } catch (e2: Exception) {
                    history.clear()
                    throw e2
                }
            }
            history.addAll(snapshot)
            throw e
        } catch (e: Exception) {
            // desfaz esta rodada para o histórico não ficar quebrado
            history.clear()
            history.addAll(snapshot)
            throw e
        }
    }

    /**
     * Uma fala do usuário até a resposta final. No fim, tudo o que aconteceu no meio
     * (chamadas de ferramenta, resultados de pesquisa) é trocado por UMA mensagem de texto,
     * de modo que o histórico seja sempre só "usuário / assistente" e a API nunca o recuse.
     */
    private fun runTurn(
        userText: String,
        tools: JSONArray,
        system: Prompt,
        webSearch: Boolean,
        onText: ((String) -> Unit)?,
        exec: (String, JSONObject) -> String,
    ): String {
        toolRan = false
        history.add(JSONObject().put("role", "user").put("content", userText))
        trim()
        val turnStart = history.size
        var searched = false
        val actions = mutableListOf<String>()
        val spoken = StringBuilder()
        var finished = false

        for (round in 0 until 6) {
            if (stopped()) throw IOException("Canceled")
            val resp = try {
                send(requestBody(system, tools, webSearch && !webSearchRefused), onText)
            } catch (e: IOException) {
                // a conta pode estar com a pesquisa na web desativada: tenta de novo sem ela
                val msg = e.message.orEmpty().lowercase()
                if (webSearch && !webSearchRefused && (msg.contains("web search") || msg.contains("web_search"))) {
                    webSearchRefused = true
                    send(requestBody(system, tools, false), onText)
                } else throw e
            }
            val content = withoutEmptyThinking(resp.getJSONArray("content"))
            history.add(JSONObject().put("role", "assistant").put("content", content))
            if (usedWebSearch(content)) searched = true

            val stop = resp.optString("stop_reason")
            // pesquisa longa: a API pausa e pede para continuar do mesmo ponto
            if (stop == "pause_turn") continue

            if (stop != "tool_use") {
                spoken.append(textOf(content))
                finished = true
                break
            }

            val results = JSONArray()
            for (i in 0 until content.length()) {
                val block = content.getJSONObject(i)
                if (block.optString("type") == "tool_use") {
                    val name = block.getString("name")
                    // v85: cancelado no meio: nenhuma ferramenta (portão, luz, janela) roda depois disso
                    if (stopped()) throw IOException("Canceled")
                    toolRan = true
                    val input = block.optJSONObject("input") ?: JSONObject()
                    // v106 (auditoria): depois de uma pesquisa na internet, o texto das páginas está na conversa e pode trazer
                    // instruções escondidas; aí nada que mexe no mundo (portão, janelas, mensagens) roda sem você pedir de novo
                    val out = if (searched && actsOnWorld(name, input)) {
                        Registro.w("claude", "depois de pesquisar na internet, o modelo pediu $name: não executei")
                        "Não executado: por segurança, depois de uma pesquisa na internet o Jarvis não aciona isso. Diga ao usuário para pedir de novo."
                    } else exec(name, input)
                    actions.add("$name: $out")
                    results.put(
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", block.getString("id"))
                            .put("content", out)
                    )
                }
            }
            history.add(JSONObject().put("role", "user").put("content", results))
        }

        // Resposta veio sem texto (ex.: o modelo pesquisou e parou, ou acabou o limite de rodadas):
        // pede uma última vez, sem ferramentas, o resumo do que encontrou.
        if (spoken.isBlank() && !stopped()) {
            try {
                if (history.last().optString("role") == "assistant") {
                    history.add(
                        JSONObject().put("role", "user")
                            .put("content", "Responda agora, em até três frases curtas, com o que você encontrou ou fez.")
                    )
                }
                val resp = send(requestBody(system, tools, webSearch && !webSearchRefused, noTools = true), null)
                val content = resp.getJSONArray("content")
                val extra = textOf(content)
                spoken.append(extra)
                if (extra.isNotBlank()) onText?.invoke(extra)
                if (spoken.isNotBlank()) finished = true
            } catch (e: Exception) {
                // fica com o que tiver
            }
        }

        // o modelo às vezes imita as marcas internas do histórico: tira antes de falar
        val clean = spoken.toString()
            .replace(SEARCH_MARK, "")
            .replace(Regex("\\[ações executadas:[^\\]]*\\]"), "")
            .trim()
        val text = when {
            clean.isNotBlank() -> clean
            finished -> "Feito."
            else -> "Não consegui concluir o pedido."
        }

        // troca o miolo desta rodada por uma única mensagem de texto
        while (history.size > turnStart) history.removeAt(history.size - 1)
        val stored = StringBuilder()
        if (searched) stored.append(SEARCH_MARK).append(' ')
        if (actions.isNotEmpty()) stored.append(ACTIONS_MARK).append(' ').append(actions.joinToString("; ")).append("] ")
        stored.append(text)
        history.add(JSONObject().put("role", "assistant").put("content", stored.toString()))
        return text
    }

    /** Cidade e estado aproximados do carro, para a pesquisa na internet achar coisas por perto. */
    @Volatile var city: String? = null
    @Volatile var region: String? = null

    internal fun requestBody(system: Prompt, tools: JSONArray, webSearch: Boolean, noTools: Boolean = false): JSONObject {
        val cache = !cacheRefused
        val all = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.get(i)
            // marca do cache na última ferramenta do app: a pesquisa na web vem depois e muda com a cidade
            if (cache && i == tools.length() - 1 && t is JSONObject) all.put(JSONObject(t.toString()).put("cache_control", CACHE))
            else all.put(t)
        }
        if (webSearch) {
            all.put(
                JSONObject()
                    .put("type", "web_search_20250305")
                    .put("name", "web_search")
                    .put("max_uses", 3)
                    .put(
                        "user_location", JSONObject()
                            .put("type", "approximate")
                            .put("country", "BR")
                            .put("timezone", java.util.TimeZone.getDefault().id)
                            .apply {
                                city?.let { put("city", it) }
                                region?.let { put("region", it) }
                            }
                    )
            )
        }
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 2048)
            .put("system", systemBlocks(system, cache))
            .put("tools", all)
            .put("messages", JSONArray(history))
        if (!effortRefused) body.put("output_config", JSONObject().put("effort", EFFORT))
        if (noTools) body.put("tool_choice", JSONObject().put("type", "none"))
        return body
    }

    /** O sistema em blocos: o fixo com a marca do cache, o do momento sem ela. */
    private fun systemBlocks(system: Prompt, cache: Boolean): JSONArray {
        val fixed = JSONObject().put("type", "text").put("text", system.fixed)
        if (cache) fixed.put("cache_control", CACHE)
        val out = JSONArray().put(fixed)
        if (system.live.isNotBlank()) out.put(JSONObject().put("type", "text").put("text", system.live))
        return out
    }

    /** Mantém só as últimas trocas, sempre começando numa fala de texto do usuário. */
    private fun trim() {
        while (history.size > 24) {
            history.removeAt(0)
            while (history.isNotEmpty() && !(history[0].optString("role") == "user" && history[0].opt("content") is String)) history.removeAt(0)
        }
    }

    private fun usedWebSearch(content: JSONArray): Boolean {
        for (i in 0 until content.length()) {
            if (content.getJSONObject(i).optString("type") == "web_search_tool_result") return true
        }
        return false
    }

    private fun textOf(content: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "text") sb.append(b.optString("text"))
        }
        return sb.toString().trim()
    }

    companion object {
        /** v106: as ferramentas que agem no mundo (fora do carro ou na casa). */
        internal fun actsOnWorld(name: String, input: JSONObject): Boolean = when (name) {
            "abrir_portao", "fechar_portao", "janelas_do_carro", "porta_malas", "enviar_ao_jarvis", "controlar_luz", "ar_do_carro" -> true
            "trabalho_e_saida" -> input.optString("acao", "consultar") != "consultar"
            else -> false
        }

        /** Cache de 1 hora: entre um pedido e outro no carro costuma passar mais de 5 minutos. */
        private val CACHE: JSONObject get() = JSONObject().put("type", "ephemeral").put("ttl", "1h")

        /**
         * v127: o esforço do modelo. Sem dizer nada, o Haiku 5.5 trabalha no médio; para respostas em que o tempo conta, a
         * Anthropic indica o baixo (pensa menos antes de falar ou de usar uma ferramenta).
         */
        const val EFFORT = "low"

        /** v127: a API recusou o esforço neste modelo? */
        internal fun refusedEffort(message: String): Boolean =
            message.startsWith("API 400") && (message.contains("effort", ignoreCase = true) || message.contains("output_config", ignoreCase = true))

        /** O mesmo pedido sem as marcas de cache (se a API recusar). */
        internal fun withoutCache(body: JSONObject): JSONObject {
            val b = JSONObject(body.toString())
            for (k in listOf("system", "tools")) {
                val arr = b.optJSONArray(k) ?: continue
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.remove("cache_control")
            }
            return b
        }

        const val SEARCH_MARK = "[pesquisa na web feita]"
        const val ACTIONS_MARK = "[ações executadas:"
    }

    /**
     * Uma chamada à API. Se falhar por um motivo passageiro (internet oscilando, servidor sobrecarregado)
     * antes de qualquer texto ter chegado, tenta de novo até duas vezes. Nunca repete se o usuário
     * interrompeu.
     */
    private fun send(body: JSONObject, onText: ((String) -> Unit)?): JSONObject {
        try {
            return sendOnce(body, onText)
        } catch (e: IOException) {
            val m = e.message.orEmpty()
            // v127: o modelo configurado não tem o esforço: o mesmo pedido, sem ele (e sem ele no resto da sessão)
            if (!effortRefused && !stopped() && refusedEffort(m)) {
                effortRefused = true
                Registro.w("claude", "o modelo $model não aceita o esforço ($m); sigo sem ele")
                return send(JSONObject(body.toString()).apply { remove("output_config") }, onText)
            }
            // a API recusou a marca do cache (ex.: formato mudou): segue sem cache nesta sessão, sem perder o pedido
            if (cacheRefused || stopped() || !m.startsWith("API 400") || !m.contains("cache", ignoreCase = true)) throw e
            cacheRefused = true
            Registro.w("claude", "a API recusou o cache ($m); sigo sem ele")
            return sendOnce(withoutCache(body), onText)
        }
    }

    private fun sendOnce(body: JSONObject, onText: ((String) -> Unit)?): JSONObject {
        var attempt = 0
        while (true) {
            var emitted = false
            try {
                return if (onText == null) post(body)
                else postStream(JSONObject(body.toString())) { t -> emitted = true; onText(t) }
            } catch (e: IOException) {
                if (stopped() || emitted || attempt >= 2 || !transient(e)) throw e
                attempt++
                Registro.w("claude", "falha passageira (${e.javaClass.simpleName}: ${e.message}); tentando de novo ($attempt)")
                Thread.sleep(if (attempt == 1) 1200L else 3000L)
                if (stopped()) throw e
            }
        }
    }

    /**
     * Tira blocos de raciocínio que vieram sem texto (a API recusa devolvê-los assim: "each thinking
     * block must contain thinking"). Os completos, e os "redacted_thinking", ficam como vieram.
     */
    private fun withoutEmptyThinking(content: JSONArray): JSONArray {
        val out = JSONArray()
        var dropped = 0
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "thinking" && b.optString("thinking").isBlank()) { dropped++; continue }
            out.put(b)
        }
        // v85: é o contorno esperado (não um problema): linha normal, não aviso
        if (dropped > 0) Registro.i("claude", "tirei $dropped bloco(s) de raciocínio vazio(s) antes de continuar")
        return out
    }

    private fun transient(e: IOException): Boolean {
        val m = e.message.orEmpty()
        return e is java.net.SocketTimeoutException || e is java.net.UnknownHostException ||
            e is java.net.ConnectException || e is javax.net.ssl.SSLException ||
            m.startsWith("API 429") || m.startsWith("API 500") || m.startsWith("API 502") ||
            m.startsWith("API 503") || m.startsWith("API 504") || m.startsWith("API 529") ||
            m.contains("overloaded", true) || m.contains("unexpected end of stream", true) ||
            m.contains("stream was reset", true)
    }

    /**
     * Mesma chamada, mas a resposta chega aos poucos (streaming): cada pedaço de texto vai para
     * `onText` assim que chega. No fim, monta a resposta completa no mesmo formato de `post`.
     */
    /** Uma linha no registro por chamada: modelo, tamanho da conversa, motivo de parada, tokens e tempo. */
    private fun logCall(body: JSONObject, started: Long, stop: String, usage: JSONObject?, stream: Boolean) {
        val inTok = usage?.optInt("input_tokens") ?: 0
        val outTok = usage?.optInt("output_tokens") ?: 0
        val cacheRead = usage?.optInt("cache_read_input_tokens") ?: 0
        val cacheWrite = usage?.optInt("cache_creation_input_tokens") ?: 0
        val cacheText = when {
            cacheRead > 0 && cacheWrite > 0 -> " (+$cacheRead do cache, $cacheWrite gravados)"
            cacheRead > 0 -> " (+$cacheRead do cache)"
            cacheWrite > 0 -> " (+$cacheWrite gravados no cache)"
            else -> ""
        }
        val searches = usage?.optJSONObject("server_tool_use")?.optInt("web_search_requests") ?: 0
        Registro.i(
            "claude",
            "${body.optString("model")} · ${body.optJSONArray("messages")?.length() ?: 0} mensagens" +
                (if (stream) " · ao vivo" else "") + " -> parou por '$stop' · tokens $inTok entrada$cacheText / $outTok saída" +
                (if (searches > 0) " · $searches pesquisas" else "") + " · ${System.currentTimeMillis() - started} ms",
        )
    }

    private fun postStream(body: JSONObject, onText: (String) -> Unit): JSONObject {
        body.put("stream", true)
        val started = System.currentTimeMillis()
        val usage = JSONObject()
        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val call = http.newCall(req)
        currentCall = call
        // v85: cancelado entre uma chamada e outra: esta nem sai
        if (stopped()) call.cancel()
        call.execute().use { r ->
            if (!r.isSuccessful) {
                val text = r.body?.string().orEmpty()
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                    .getOrDefault(text.take(200))
                Registro.w("claude", "API ${r.code}: $msg (${System.currentTimeMillis() - started} ms)")
                throw IOException("API ${r.code}: $msg")
            }
            val src = r.body?.source() ?: throw IOException("Resposta vazia")
            val blocks = java.util.TreeMap<Int, JSONObject>()
            val partial = HashMap<Int, StringBuilder>()
            var stopReason = ""
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = try { JSONObject(line.substring(5).trim()) } catch (e: Exception) { continue }
                when (data.optString("type")) {
                    "content_block_start" -> {
                        val idx = data.getInt("index")
                        val block = JSONObject(data.getJSONObject("content_block").toString())
                        blocks[idx] = block
                        if (block.optString("type") == "text") {
                            val t = block.optString("text")
                            if (t.isNotEmpty()) onText(t)
                        }
                    }
                    "content_block_delta" -> {
                        val idx = data.getInt("index")
                        val delta = data.getJSONObject("delta")
                        val block = blocks[idx] ?: continue
                        when (delta.optString("type")) {
                            "text_delta" -> {
                                val t = delta.optString("text")
                                block.put("text", block.optString("text") + t)
                                if (t.isNotEmpty()) onText(t)
                            }
                            "input_json_delta" -> partial.getOrPut(idx) { StringBuilder() }.append(delta.optString("partial_json"))
                            // o modelo pode "pensar" antes de usar uma ferramenta: esse bloco tem que voltar
                            // inteiro (texto e assinatura) na próxima chamada, senão a API recusa (erro 400)
                            "thinking_delta" -> block.put("thinking", block.optString("thinking") + delta.optString("thinking"))
                            "signature_delta" -> block.put("signature", block.optString("signature") + delta.optString("signature"))
                            "citations_delta" -> {
                                val arr = block.optJSONArray("citations") ?: JSONArray().also { block.put("citations", it) }
                                delta.optJSONObject("citation")?.let { arr.put(it) }
                            }
                        }
                    }
                    "content_block_stop" -> {
                        val idx = data.getInt("index")
                        val pj = partial.remove(idx)
                        if (pj != null) {
                            blocks[idx]?.put("input", if (pj.isBlank()) JSONObject() else JSONObject(pj.toString()))
                        }
                    }
                    "message_start" -> data.optJSONObject("message")?.optJSONObject("usage")?.let { u ->
                        for (k in u.keys()) usage.put(k, u.get(k))
                    }
                    "message_delta" -> {
                        val d = data.optJSONObject("delta")
                        if (d != null && d.has("stop_reason") && !d.isNull("stop_reason")) stopReason = d.getString("stop_reason")
                        data.optJSONObject("usage")?.let { u -> for (k in u.keys()) usage.put(k, u.get(k)) }
                    }
                    "error" -> {
                        val m = data.optJSONObject("error")?.optString("message") ?: "erro no fluxo"
                        Registro.w("claude", "erro no meio da resposta: $m")
                        throw IOException("API: $m")
                    }
                }
            }
            logCall(body, started, stopReason, usage, stream = true)
            val content = JSONArray()
            for (b in blocks.values) content.put(b)
            return JSONObject().put("content", content).put("stop_reason", stopReason)
        }
    }

    private fun post(body: JSONObject): JSONObject {
        val started = System.currentTimeMillis()
        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val call = http.newCall(req)
        currentCall = call
        if (stopped()) call.cancel()
        call.execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                    .getOrDefault(text.take(200))
                Registro.w("claude", "API ${r.code}: $msg (${System.currentTimeMillis() - started} ms)")
                throw IOException("API ${r.code}: $msg")
            }
            val json = JSONObject(text)
            logCall(body, started, json.optString("stop_reason"), json.optJSONObject("usage"), stream = false)
            return json
        }
    }
}
