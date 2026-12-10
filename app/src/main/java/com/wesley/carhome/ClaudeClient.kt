package com.wesley.carhome

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Conversa com o Claude pela API da Anthropic (Messages API), com ferramentas
 * (tool use) para o Claude poder abrir o portão e controlar as luzes.
 */
class ClaudeClient(val apiKey: String, val model: String) {

    private val http = OkHttpClient.Builder()
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val history = mutableListOf<JSONObject>()

    private var toolRan = false

    /** Vira true se a API recusar a pesquisa na web (ex.: desativada na conta). */
    @Volatile var webSearchRefused = false
        private set

    fun sameConfig(key: String, m: String) = key == apiKey && m == model

    @Synchronized
    fun reset() = history.clear()

    @Synchronized
    fun chat(
        userText: String,
        tools: JSONArray,
        system: String,
        webSearch: Boolean,
        exec: (String, JSONObject) -> String,
    ): String {
        val snapshot = history.toList()
        try {
            return runTurn(userText, tools, system, webSearch, exec)
        } catch (e: IOException) {
            history.clear()
            // Um 400 com conversa anterior quase sempre é histórico que a API não aceita:
            // recomeça a conversa e tenta este pedido mais uma vez, sozinho.
            // (só se nenhuma ação já tiver sido executada, para nunca acionar o portão duas vezes)
            if (snapshot.isNotEmpty() && !toolRan && e.message.orEmpty().startsWith("API 400")) {
                try {
                    return runTurn(userText, tools, system, webSearch, exec)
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
        system: String,
        webSearch: Boolean,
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
            val resp = try {
                post(requestBody(system, tools, webSearch && !webSearchRefused))
            } catch (e: IOException) {
                // a conta pode estar com a pesquisa na web desativada: tenta de novo sem ela
                val msg = e.message.orEmpty().lowercase()
                if (webSearch && !webSearchRefused && (msg.contains("web search") || msg.contains("web_search"))) {
                    webSearchRefused = true
                    post(requestBody(system, tools, false))
                } else throw e
            }
            val content = resp.getJSONArray("content")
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
                    toolRan = true
                    val out = exec(name, block.optJSONObject("input") ?: JSONObject())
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
        if (spoken.isBlank()) {
            try {
                if (history.last().optString("role") == "assistant") {
                    history.add(
                        JSONObject().put("role", "user")
                            .put("content", "Responda agora, em até três frases curtas, com o que você encontrou ou fez.")
                    )
                }
                val resp = post(requestBody(system, tools, webSearch && !webSearchRefused, noTools = true))
                val content = resp.getJSONArray("content")
                spoken.append(textOf(content))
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

    private fun requestBody(system: String, tools: JSONArray, webSearch: Boolean, noTools: Boolean = false): JSONObject {
        val all = JSONArray()
        for (i in 0 until tools.length()) all.put(tools.get(i))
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
            .put("system", system)
            .put("tools", all)
            .put("messages", JSONArray(history))
        if (noTools) body.put("tool_choice", JSONObject().put("type", "none"))
        return body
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
        const val SEARCH_MARK = "[pesquisa na web feita]"
        const val ACTIONS_MARK = "[ações executadas:"
    }

    private fun post(body: JSONObject): JSONObject {
        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                    .getOrDefault(text.take(200))
                throw IOException("API ${r.code}: $msg")
            }
            return JSONObject(text)
        }
    }
}
