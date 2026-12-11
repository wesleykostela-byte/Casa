package com.wesley.carhome

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente mínimo da Tuya Cloud (OpenAPI), com a assinatura HMAC-SHA256 exigida.
 * Funciona com dispositivos do Smart Life / Tuya Smart vinculados ao seu projeto
 * na plataforma Tuya (platform.tuya.com).
 */
class TuyaClient(
    private val baseUrl: String,
    private val clientId: String,
    private val secret: String,
) {
    private val http = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private var token: String? = null
    private var tokenExpiresAt = 0L

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun hmacUpper(s: String): String {
        if (secret.isBlank()) throw IOException("O Access Secret da Tuya está vazio em Configurações.")
        if (clientId.isBlank()) throw IOException("O Access ID da Tuya está vazio em Configurações.")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(s.toByteArray()).joinToString("") { "%02X".format(it) }
    }

    private fun request(method: String, path: String, body: String?, useToken: Boolean): JSONObject {
        val t = System.currentTimeMillis().toString()
        val bodyStr = body ?: ""
        val stringToSign = "$method\n${sha256Hex(bodyStr)}\n\n$path"
        val accessToken = if (useToken) token.orEmpty() else ""
        val sign = hmacUpper(clientId + accessToken + t + stringToSign)

        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("client_id", clientId)
            .header("sign", sign)
            .header("t", t)
            .header("sign_method", "HMAC-SHA256")
        if (useToken) builder.header("access_token", accessToken)
        val reqBody = if (method == "GET") null else bodyStr.toRequestBody("application/json".toMediaType())
        builder.method(method, reqBody)

        http.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (e: Exception) {
                throw IOException("Resposta inválida da Tuya (HTTP ${resp.code})")
            }
            if (!json.optBoolean("success")) {
                // token vencido: limpa para pedir outro na próxima chamada
                if (json.optInt("code") == 1010) token = null
                throw IOException("Tuya: ${json.optString("msg")} (código ${json.optInt("code")})")
            }
            return json
        }
    }

    @Synchronized
    private fun ensureToken() {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt) return
        val r = request("GET", "/v1.0/token?grant_type=1", null, useToken = false).getJSONObject("result")
        token = r.getString("access_token")
        tokenExpiresAt = System.currentTimeMillis() + (r.optLong("expire_time", 3600) - 60) * 1000
    }

    /** Só testa se as credenciais estão certas. */
    fun testConnection() {
        token = null
        ensureToken()
    }

    fun sendCommand(deviceId: String, code: String, value: Any) {
        ensureToken()
        val body = JSONObject().put(
            "commands",
            JSONArray().put(JSONObject().put("code", code).put("value", value))
        ).toString()
        request("POST", "/v1.0/iot-03/devices/$deviceId/commands", body, useToken = true)
    }

    /** Lê o estado liga/desliga atual de um dispositivo. */
    fun getSwitch(deviceId: String, code: String): Boolean {
        ensureToken()
        val result = request("GET", "/v1.0/iot-03/devices/$deviceId/status", null, useToken = true)
            .getJSONArray("result")
        for (i in 0 until result.length()) {
            val item = result.getJSONObject(i)
            if (item.optString("code") == code) return item.optBoolean("value")
        }
        throw IOException("O dispositivo não tem o comando '$code'")
    }

    private fun get(path: String): JSONObject {
        ensureToken()
        return request("GET", path, null, useToken = true)
    }

    data class Function(val code: String, val type: String, val values: String)

    /** Comandos que o dispositivo aceita. */
    fun functions(deviceId: String): List<Function> {
        val f = get("/v1.0/iot-03/devices/$deviceId/functions").getJSONObject("result").optJSONArray("functions") ?: JSONArray()
        return (0 until f.length()).map { i ->
            val o = f.getJSONObject(i)
            Function(o.optString("code"), o.optString("type"), o.optString("values"))
        }
    }

    /** Estado atual do dispositivo: código -> valor. */
    fun status(deviceId: String): Map<String, Any?> {
        val arr = get("/v1.0/iot-03/devices/$deviceId/status").getJSONArray("result")
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out[o.optString("code")] = o.opt("value")
        }
        return out
    }

    data class Details(val name: String, val category: String, val product: String, val online: Boolean)

    /** Nome, categoria, produto e se está online. Tenta as várias versões da API (uma pode negar acesso). */
    fun details(deviceId: String): Details {
        var last: Exception? = null
        for (path in listOf("/v2.0/cloud/thing/$deviceId", "/v1.0/devices/$deviceId", "/v1.0/iot-03/devices/$deviceId")) {
            try {
                val d = get(path).getJSONObject("result")
                return Details(
                    d.optString("name"), d.optString("category"), d.optString("product_name"),
                    if (d.has("is_online")) d.optBoolean("is_online") else d.optBoolean("online"),
                )
            } catch (e: Exception) { last = e }
        }
        throw last ?: IOException("sem resposta")
    }

    /** Um DP do módulo (API nova, "por DP"): código, número, tipo, acesso (rw/ro/wr) e valores. */
    data class Prop(val code: String, val dpId: Int, val type: String, val access: String, val values: String)

    /**
     * Modelo do módulo pela API nova. Serve para aparelhos de fabricante (como o módulo da Garen),
     * em que o modo "instrução padrão" da Tuya não lista comando nenhum.
     */
    fun model(deviceId: String): List<Prop> {
        val res = get("/v2.0/cloud/thing/$deviceId/model").getJSONObject("result")
        val model = JSONObject(res.optString("model").ifBlank { "{}" })
        val out = mutableListOf<Prop>()
        val services = model.optJSONArray("services") ?: JSONArray()
        for (i in 0 until services.length()) {
            val props = services.optJSONObject(i)?.optJSONArray("properties") ?: continue
            for (j in 0 until props.length()) {
                val p = props.optJSONObject(j) ?: continue
                val spec = p.optJSONObject("typeSpec") ?: JSONObject()
                val type = spec.optString("type")
                val values = when (type) {
                    "enum" -> spec.optJSONArray("range")?.toString().orEmpty()
                    "value" -> "${spec.opt("min")}..${spec.opt("max")}"
                    else -> ""
                }
                out.add(Prop(p.optString("code"), p.optInt("abilityId"), type, p.optString("accessMode"), values))
            }
        }
        return out
    }

    /** Valores atuais de cada DP (API nova). */
    fun shadow(deviceId: String): Map<String, Any?> {
        val arr = get("/v2.0/cloud/thing/$deviceId/shadow/properties").getJSONObject("result")
            .optJSONArray("properties") ?: JSONArray()
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out[o.optString("code")] = o.opt("value")
        }
        return out
    }

    /** Envia um valor para um DP (API nova). */
    fun issue(deviceId: String, code: String, value: Any) {
        ensureToken()
        val props = JSONObject().put(code, value)
        val path = "/v2.0/cloud/thing/$deviceId/shadow/properties/issue"
        try {
            request("POST", path, JSONObject().put("properties", props.toString()).toString(), useToken = true)
        } catch (e: IOException) {
            // por garantia: se a Tuya recusar o formato em texto, manda como objeto
            val m = e.message.orEmpty()
            if (m.contains("1109") || m.contains("param", true)) {
                request("POST", path, JSONObject().put("properties", props).toString(), useToken = true)
            } else throw e
        }
    }

    /** Texto com o nome, a categoria, os comandos que o dispositivo aceita e o estado atual. */
    fun describe(deviceId: String): String {
        val sb = StringBuilder()
        try {
            val d = details(deviceId)
            sb.append("Nome: ").append(d.name).append('\n')
            sb.append("Produto: ").append(d.product).append('\n')
            sb.append("Categoria: ").append(d.category).append('\n')
            sb.append("Online: ").append(if (d.online) "sim" else "NÃO").append("\n\n")
        } catch (e: Exception) {
            sb.append("Dados do dispositivo: ").append(e.message).append("\n\n")
        }
        try {
            val f = functions(deviceId)
            sb.append("Comandos (modo padrão): ")
            if (f.isEmpty()) sb.append("nenhum\n") else {
                sb.append('\n')
                for (o in f) sb.append("• ").append(o.code).append(" (").append(o.type).append(") ").append(o.values.take(60)).append('\n')
            }
        } catch (e: Exception) {
            sb.append("Comandos (modo padrão): ").append(e.message).append('\n')
        }
        try {
            val st = status(deviceId)
            sb.append("Estado (modo padrão): ")
            if (st.isEmpty()) sb.append("nenhum\n") else {
                sb.append('\n')
                for ((k, v) in st) sb.append("• ").append(k).append(" = ").append(v).append('\n')
            }
        } catch (e: Exception) {
            sb.append("Estado (modo padrão): ").append(e.message).append('\n')
        }
        try {
            val m = model(deviceId)
            sb.append("\nDPs do módulo: ")
            if (m.isEmpty()) sb.append("nenhum\n") else {
                sb.append('\n')
                for (p in m) sb.append("• ").append(p.dpId).append(' ').append(p.code).append(" (").append(p.type)
                    .append(", ").append(p.access).append(") ").append(p.values.take(60)).append('\n')
            }
        } catch (e: Exception) {
            sb.append("\nDPs do módulo: ").append(e.message).append('\n')
        }
        try {
            val sh = shadow(deviceId)
            sb.append("Valores agora: ")
            if (sh.isEmpty()) sb.append("nenhum\n") else {
                sb.append('\n')
                for ((k, v) in sh) sb.append("• ").append(k).append(" = ").append(v).append('\n')
            }
        } catch (e: Exception) {
            sb.append("Valores agora: ").append(e.message).append('\n')
        }
        return sb.toString().trim()
    }

    /** Pulso de ~1 s no relé, como apertar o botão do controle do portão. */
    fun pulse(deviceId: String, code: String) {
        sendCommand(deviceId, code, true)
        Thread.sleep(1000)
        sendCommand(deviceId, code, false)
    }
}
