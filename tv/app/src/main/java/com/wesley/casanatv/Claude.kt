package com.wesley.casanatv

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * v6: o Claude pela API do Wesley (a chave fica só no Fire Stick, digitada na página de configuração da TV). O Haiku olha
 * as fotos de cada movimento, responde as perguntas do site e escreve o resumo do dia.
 */
class Claude(private val http: OkHttpClient, private val chave: () -> String) {
    class Erro(val motivo: String, val codigo: Int = 0) : IOException(motivo)

    /** A resposta: o que a ferramenta recebeu (quando pedida), o texto e o custo aproximado em dólar. */
    class Resposta(val ferramenta: JSONObject?, val texto: String, val custo: Double)

    fun pedir(sistema: String, conteudo: JSONArray, maxTokens: Int, ferramenta: JSONObject? = null): Resposta {
        val k = chave().trim()
        if (k.isBlank()) throw Erro("falta a chave do Claude")
        val corpo = JSONObject()
            .put("model", MODELO)
            .put("max_tokens", maxTokens)
            .put("system", sistema)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", conteudo)))
        if (ferramenta != null) {
            corpo.put("tools", JSONArray().put(ferramenta))
            corpo.put("tool_choice", JSONObject().put("type", "tool").put("name", ferramenta.getString("name")))
        }
        var tentativa = 0
        while (true) {
            try {
                return chamar(k, corpo.toString())
            } catch (e: Erro) {
                // sobrecarga ou limite: espera um pouco e tenta mais uma vez
                if (tentativa++ >= 1 || (e.codigo != 429 && e.codigo < 500)) throw e
                Thread.sleep(4_000)
            }
        }
    }

    private fun chamar(k: String, corpo: String): Resposta {
        val req = Request.Builder().url(URL)
            .header("x-api-key", k)
            .header("anthropic-version", "2023-06-01")
            .post(corpo.toRequestBody(JSON))
            .build()
        val texto = try {
            http.newCall(req).execute().use { r ->
                val t = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw Erro(motivo(r.code, t), r.code)
                t
            }
        } catch (e: Erro) {
            throw e
        } catch (e: IOException) {
            throw Erro("sem resposta do Claude (${e.javaClass.simpleName})")
        }
        val o = JSONObject(texto)
        val uso = o.optJSONObject("usage")
        val entrada = uso?.optInt("input_tokens") ?: 0
        val saida = uso?.optInt("output_tokens") ?: 0
        var f: JSONObject? = null
        val sb = StringBuilder()
        val c = o.optJSONArray("content") ?: JSONArray()
        for (i in 0 until c.length()) {
            val b = c.optJSONObject(i) ?: continue
            when (b.optString("type")) {
                "tool_use" -> f = b.optJSONObject("input")
                "text" -> sb.append(b.optString("text"))
            }
        }
        return Resposta(f, sb.toString().trim(), custo(entrada, saida))
    }

    companion object {
        const val MODELO = "claude-haiku-5-5"
        private const val URL = "https://api.anthropic.com/v1/messages"
        private val JSON = "application/json".toMediaType()

        /** Dólares por milhão de tokens do Haiku 5.5 (entrada e saída): o custo mostrado é uma estimativa. */
        private const val PRECO_ENTRADA = 0.10
        private const val PRECO_SAIDA = 0.50

        fun custo(entrada: Int, saida: Int): Double = entrada * PRECO_ENTRADA / 1e6 + saida * PRECO_SAIDA / 1e6

        fun imagem(jpeg: ByteArray): JSONObject = JSONObject()
            .put("type", "image")
            .put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", Base64.getEncoder().encodeToString(jpeg)))

        fun texto(t: String): JSONObject = JSONObject().put("type", "text").put("text", t)

        /** O erro da API em português (sem a chave). */
        fun motivo(codigo: Int, corpo: String): String {
            val msg = try {
                JSONObject(corpo).optJSONObject("error")?.optString("message").orEmpty()
            } catch (e: Exception) {
                ""
            }
            return when {
                codigo == 401 -> "a chave do Claude está errada"
                codigo == 403 -> "a chave do Claude não tem permissão"
                msg.contains("credit balance", true) -> "a conta da API do Claude está sem crédito"
                codigo == 429 -> "o Claude pediu para esperar (limite de uso)"
                codigo == 529 || codigo >= 500 -> "o Claude está sobrecarregado agora"
                codigo == 404 && msg.contains("model", true) -> "o modelo $MODELO não está disponível nesta chave"
                else -> "erro $codigo do Claude" + (if (msg.isNotBlank()) " (${msg.take(100)})" else "")
            }
        }

        /** Testa a chave com um pedido mínimo (na página de configuração). */
        fun testar(chave: String) {
            val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
            Claude(http) { chave }.pedir("Responda só: ok", JSONArray().put(texto("oi")), 5)
        }
    }
}
