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

    fun sameConfig(key: String, m: String) = key == apiKey && m == model

    @Synchronized
    fun reset() = history.clear()

    @Synchronized
    fun chat(
        userText: String,
        tools: JSONArray,
        system: String,
        exec: (String, JSONObject) -> String,
    ): String {
        val snapshot = history.toList()
        try {
            history.add(JSONObject().put("role", "user").put("content", userText))
            trim()
            repeat(6) {
                val body = JSONObject()
                    .put("model", model)
                    .put("max_tokens", 1024)
                    .put("system", system)
                    .put("tools", tools)
                    .put("messages", JSONArray(history))
                val resp = post(body)
                val content = resp.getJSONArray("content")
                history.add(JSONObject().put("role", "assistant").put("content", content))

                if (resp.optString("stop_reason") != "tool_use") {
                    return textOf(content).ifBlank { "Feito." }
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

    /** Mantém só as últimas trocas, sempre começando numa fala de texto do usuário. */
    private fun trim() {
        while (history.size > 24) {
            history.removeAt(0)
            while (history.isNotEmpty() && history[0].opt("content") !is String) history.removeAt(0)
        }
    }

    private fun textOf(content: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            if (b.optString("type") == "text") sb.append(b.optString("text")).append(' ')
        }
        return sb.toString().trim()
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
