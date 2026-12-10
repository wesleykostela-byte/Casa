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
        var searchedThisTurn = false
        try {
            history.add(JSONObject().put("role", "user").put("content", userText))
            trim()
            repeat(6) {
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

                if (usedWebSearch(content)) searchedThisTurn = true
                val stop = resp.optString("stop_reason")
                // pesquisa longa: a API pausa e pede para continuar do mesmo ponto
                if (stop == "pause_turn") return@repeat

                if (stop != "tool_use") {
                    val text = textOf(content).ifBlank { "Feito." }
                    // Guarda só o texto: os resultados de pesquisa são grandes e custariam tokens a cada nova fala.
                    // A marca abaixo fica só no histórico (não é falada) para o modelo saber, nas próximas falas,
                    // que aquela resposta veio de uma pesquisa de verdade.
                    val stored = if (searchedThisTurn || usedWebSearch(content)) "$SEARCH_MARK $text" else text
                    history[history.size - 1] = JSONObject().put("role", "assistant").put("content", stored)
                    return text
                }

                val results = JSONArray()
                for (i in 0 until content.length()) {
                    val block = content.getJSONObject(i)
                    if (block.optString("type") == "tool_use") {
                        val out = exec(block.getString("name"), block.optJSONObject("input") ?: JSONObject())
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
            return "Não consegui concluir o pedido."
        } catch (e: Exception) {
            // desfaz esta rodada para o histórico não ficar quebrado
            history.clear()
            history.addAll(snapshot)
            throw e
        }
    }

    private fun requestBody(system: String, tools: JSONArray, webSearch: Boolean): JSONObject {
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
                    )
            )
        }
        return JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("system", system)
            .put("tools", all)
            .put("messages", JSONArray(history))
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
