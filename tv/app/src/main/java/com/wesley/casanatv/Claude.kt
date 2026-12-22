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
 * v6: o Claude pela API do Wesley (a chave fica só no Fire Stick, digitada na página de configuração da TV). Olha as fotos
 * de cada movimento, responde as perguntas do site e escreve o resumo do dia. v10: o Haiku ou o Sonnet ([Modelo]), com o
 * pedido montado e lido em [Pedido].
 */
class Claude(private val http: OkHttpClient, private val chave: () -> String) {
    class Erro(val motivo: String, val codigo: Int = 0, val repetir: Boolean = false) : IOException(motivo)

    /** A resposta: o JSON (quando havia formato combinado), o texto e o custo aproximado em dólar. */
    class Resposta(val json: JSONObject?, val texto: String, val custo: Double)

    /** [custou] recebe o gasto também quando a resposta não serve (cortada ou recusada): ela é cobrada do mesmo jeito. */
    fun pedir(
        modelo: Modelo,
        sistema: String,
        conteudo: JSONArray,
        maxTokens: Int,
        esquema: JSONObject? = null,
        pensar: Boolean = true,
        custou: (Double) -> Unit = {},
    ): Resposta {
        val k = chave().trim()
        if (k.isBlank()) throw Erro("falta a chave do Claude")
        val corpo = Pedido.corpo(modelo, sistema, conteudo, maxTokens, esquema, pensar).toString()
        var tentativa = 0
        while (true) {
            try {
                val lida = Pedido.ler(chamar(k, corpo, modelo), esquema != null)
                val custo = modelo.custo(lida.entrada, lida.saida)
                custou(custo)
                Pedido.problema(lida.parou)?.let { throw Erro(it) }
                if (esquema != null && lida.json == null) throw Erro("o Claude não respondeu no formato combinado")
                return Resposta(lida.json, lida.texto, custo)
            } catch (e: Erro) {
                // sobrecarga ou limite por minuto: espera um pouco e tenta mais uma vez
                if (tentativa++ >= 1 || !e.repetir) throw e
                Thread.sleep(4_000)
            }
        }
    }

    private fun chamar(k: String, corpo: String, modelo: Modelo): String {
        val req = Request.Builder().url(URL)
            .header("x-api-key", k)
            .header("anthropic-version", "2023-06-01")
            .post(corpo.toRequestBody(JSON))
            .build()
        try {
            http.newCall(req).execute().use { r ->
                val t = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    val repetir = (r.code == 429 || r.code >= 500) && !Pedido.limiteDeGasto(t)
                    throw Erro(Pedido.motivo(r.code, t, modelo), r.code, repetir)
                }
                return t
            }
        } catch (e: Erro) {
            throw e
        } catch (e: IOException) {
            throw Erro("sem resposta do Claude (${e.javaClass.simpleName})")
        }
    }

    companion object {
        private const val URL = "https://api.anthropic.com/v1/messages"
        private val JSON = "application/json".toMediaType()

        fun imagem(jpeg: ByteArray): JSONObject = JSONObject()
            .put("type", "image")
            .put("source", JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", Base64.getEncoder().encodeToString(jpeg)))

        fun texto(t: String): JSONObject = JSONObject().put("type", "text").put("text", t)

        /** Testa a chave com um pedido mínimo (na página de configuração): basta a API aceitar. */
        fun testar(chave: String) {
            val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
            val corpo = Pedido.corpo(Modelo.HAIKU, "Responda só: ok", JSONArray().put(texto("oi")), 5, pensar = false).toString()
            Claude(http) { chave }.chamar(chave.trim(), corpo, Modelo.HAIKU)
        }
    }
}
