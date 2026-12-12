package com.wesley.carhome

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente mínimo da Tuya Cloud (OpenAPI), com a assinatura HMAC-SHA256 exigida.
 * Funciona com dispositivos do Smart Life / Tuya Smart vinculados ao seu projeto
 * na plataforma Tuya (platform.tuya.com).
 *
 * Fala com o aparelho de dois jeitos e escolhe sozinho:
 *  - "modo padrão" (instruções padrão da Tuya: /v1.0/iot-03/...);
 *  - "por DP" (API nova, /v2.0/cloud/thing/...), para aparelhos de fabricante, como o módulo
 *    da Garen, em que o modo padrão não lista comando nenhum.
 */
class TuyaClient(
    private val baseUrl: String,
    private val clientId: String,
    private val secret: String,
) {
    private val http = Net.client(20)

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiresAt = 0L

    fun sameConfig(url: String, id: String, sec: String) = url == baseUrl && id == clientId && sec == secret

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

    private fun request(method: String, path: String, body: String?, useToken: Boolean, log: Boolean = true): JSONObject {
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

        // o registro mostra o caminho e o corpo do comando, nunca cabeçalhos (chave, token, assinatura)
        val what = "$method ${path.substringBefore('?')}" + (if (body.isNullOrBlank()) "" else " $body")
        val started = System.currentTimeMillis()
        try {
            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - started
                val json = try { JSONObject(text) } catch (e: Exception) {
                    Registro.w("tuya", "$what -> HTTP ${resp.code}, resposta inválida (${ms} ms)")
                    throw IOException("Resposta inválida da Tuya (HTTP ${resp.code})")
                }
                if (!json.optBoolean("success")) {
                    val code = json.optInt("code")
                    Registro.w("tuya", "$what -> ERRO $code ${json.optString("msg")} (${ms} ms)")
                    // token vencido: limpa para pedir outro na próxima chamada
                    if (code == 1010) token = null
                    throw TuyaException(code, "Tuya: ${json.optString("msg")} (código $code)")
                }
                if (path.startsWith("/v1.0/token")) Registro.i("tuya", "$what -> ok, token novo (${ms} ms)")
                else if (log) Registro.i("tuya", "$what -> ok (${ms} ms) " + safeForLog(json.opt("result")?.toString().orEmpty()).take(700))
                return json
            }
        } catch (e: TuyaException) {
            throw e
        } catch (e: IOException) {
            Registro.w("tuya", "$what -> falha de rede: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    class TuyaException(val code: Int, message: String) : IOException(message)

    @Synchronized
    private fun ensureToken() {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt) return
        val r = request("GET", "/v1.0/token?grant_type=1", null, useToken = false).getJSONObject("result")
        token = r.getString("access_token")
        tokenExpiresAt = System.currentTimeMillis() + (r.optLong("expire_time", 3600) - 60) * 1000
    }

    /** Chamada autenticada; se o token tiver vencido no meio do caminho, pega outro e tenta uma vez mais. */
    private fun call(method: String, path: String, body: String? = null, log: Boolean = true): JSONObject {
        ensureToken()
        return try {
            request(method, path, body, useToken = true, log = log)
        } catch (e: TuyaException) {
            if (e.code != 1010) throw e
            ensureToken()
            request(method, path, body, useToken = true, log = log)
        }
    }

    private fun get(path: String, log: Boolean = true): JSONObject = call("GET", path, log = log)

    /** Só testa se as credenciais estão certas. */
    fun testConnection() {
        token = null
        ensureToken()
    }

    // ---------- modo padrão ----------

    data class Function(val code: String, val type: String, val values: String)

    /** Comandos que o dispositivo aceita (modo padrão). */
    fun functions(deviceId: String): List<Function> {
        val f = get("/v1.0/iot-03/devices/$deviceId/functions").getJSONObject("result").optJSONArray("functions") ?: JSONArray()
        return (0 until f.length()).map { i ->
            val o = f.getJSONObject(i)
            Function(o.optString("code"), o.optString("type"), o.optString("values"))
        }
    }

    /** Estado atual do dispositivo (modo padrão): código -> valor. */
    fun status(deviceId: String, log: Boolean = true): Map<String, Any?> {
        val arr = get("/v1.0/iot-03/devices/$deviceId/status", log).getJSONArray("result")
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out[o.optString("code")] = o.opt("value")
        }
        return out
    }

    fun sendCommand(deviceId: String, code: String, value: Any) {
        val body = JSONObject().put(
            "commands",
            JSONArray().put(JSONObject().put("code", code).put("value", value))
        ).toString()
        call("POST", "/v1.0/iot-03/devices/$deviceId/commands", body)
    }

    // ---------- dados do aparelho ----------

    data class Details(val name: String, val category: String, val product: String, val online: Boolean)

    /** Nome, categoria, produto e se está online. Tenta as várias versões da API (uma pode negar acesso). */
    fun details(deviceId: String, log: Boolean = true): Details {
        var last: Exception? = null
        for (path in listOf("/v2.0/cloud/thing/$deviceId", "/v1.0/devices/$deviceId", "/v1.0/iot-03/devices/$deviceId")) {
            try {
                val d = get(path, log).getJSONObject("result")
                return Details(
                    d.optString("name"), d.optString("category"), d.optString("product_name"),
                    if (d.has("is_online")) d.optBoolean("is_online") else d.optBoolean("online"),
                )
            } catch (e: Exception) { last = e }
        }
        throw last ?: IOException("sem resposta")
    }

    // ---------- por DP (API nova) ----------

    /** Um DP do módulo: código, número, tipo, acesso (rw/ro/wr) e valores. */
    data class Prop(val code: String, val dpId: Int, val type: String, val access: String, val values: String)

    /** Modelo do módulo pela API nova (lista de DPs). */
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
    fun shadow(deviceId: String, log: Boolean = true): Map<String, Any?> =
        shadowTimed(deviceId, log).mapValues { it.value.value }

    /** Valor de um DP e quando o módulo o informou pela última vez (ms; 0 = sem hora). */
    data class Reading(val value: Any?, val time: Long)

    /** Igual a [shadow], com a hora em que cada DP foi informado pelo módulo. */
    fun shadowTimed(deviceId: String, log: Boolean = true): Map<String, Reading> {
        val arr = get("/v2.0/cloud/thing/$deviceId/shadow/properties", log).getJSONObject("result")
            .optJSONArray("properties") ?: JSONArray()
        val out = LinkedHashMap<String, Reading>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            var t = o.optLong("time", 0L)
            if (t in 1 until 100_000_000_000L) t *= 1000   // veio em segundos
            out[o.optString("code")] = Reading(o.opt("value"), t)
        }
        return out
    }

    /** Estado com hora, pelo jeito certo para este aparelho (no modo padrão não há hora: 0). */
    fun readStateTimed(deviceId: String, log: Boolean = true): Map<String, Reading> =
        if (profile(deviceId).byDp) shadowTimed(deviceId, log)
        else status(deviceId, log).mapValues { Reading(it.value, 0L) }

    /** Envia um valor para um DP (API nova). */
    fun issue(deviceId: String, code: String, value: Any) {
        val props = JSONObject().put(code, value)
        val path = "/v2.0/cloud/thing/$deviceId/shadow/properties/issue"
        try {
            call("POST", path, JSONObject().put("properties", props.toString()).toString())
        } catch (e: TuyaException) {
            // por garantia: se a Tuya recusar o formato em texto, manda como objeto
            if (e.code == 1109 || e.message.orEmpty().contains("param", true)) {
                call("POST", path, JSONObject().put("properties", props).toString())
            } else throw e
        }
    }

    // ---------- escolha automática do jeito de falar com o aparelho ----------

    /**
     * Como falar com este aparelho: a lista de comandos (do modo padrão, ou os DPs graváveis quando o
     * modo padrão vem vazio) e a categoria. Fica guardado 10 minutos para o portão responder rápido.
     */
    data class Profile(
        val byDp: Boolean,
        val funcs: List<Function>,
        val props: List<Prop>,
        val category: String,
        val at: Long,
    )

    private val profiles = ConcurrentHashMap<String, Profile>()

    fun profile(deviceId: String): Profile {
        profiles[deviceId]?.let { if (System.currentTimeMillis() - it.at < 10 * 60_000L) return it }
        var failures = 0
        val std = try { functions(deviceId) } catch (e: Exception) { failures++; emptyList() }
        val props = if (std.isEmpty()) (try { model(deviceId) } catch (e: Exception) { failures++; emptyList() }) else emptyList()
        val byDp = std.isEmpty() && props.isNotEmpty()
        val funcs = if (!byDp) std
            else props.filter { it.access.contains("w") }.map { Function(it.code, it.type, it.values) }
        val category = try { details(deviceId).category } catch (e: Exception) { "" }
        val p = Profile(byDp, funcs, props, category, System.currentTimeMillis())
        // só guarda se a Tuya respondeu (um erro de rede não pode "decidir" o modo por 10 minutos)
        if (failures < 2) profiles[deviceId] = p
        return p
    }

    /** Esquece o jeito guardado de falar com o aparelho (ex.: depois de mudar o modo na plataforma da Tuya). */
    fun forget(deviceId: String) { profiles.remove(deviceId) }

    /** Estado atual pelo jeito certo para este aparelho. */
    fun readState(deviceId: String): Map<String, Any?> =
        if (profile(deviceId).byDp) shadow(deviceId) else status(deviceId)

    /** Manda um valor pelo jeito certo para este aparelho (se o modo padrão recusar, tenta por DP). */
    fun send(deviceId: String, code: String, value: Any) {
        val p = profile(deviceId)
        if (p.byDp) { issue(deviceId, code, value); return }
        try {
            sendCommand(deviceId, code, value)
        } catch (e: TuyaException) {
            // 2008 = "comando ou valor não suportado" no modo padrão
            if (e.code != 2008) throw e
            issue(deviceId, code, value)
            profiles[deviceId] = p.copy(byDp = true)
        }
    }

    /** Pulso de ~1 s no relé, como apertar o botão do controle do portão. */
    fun pulse(deviceId: String, code: String) {
        send(deviceId, code, true)
        Thread.sleep(1000)
        send(deviceId, code, false)
    }

    /** Código do liga/desliga de uma lâmpada ou tomada: o configurado, se existir; senão o mais provável. */
    fun switchCode(deviceId: String, preferred: String): String {
        val bools = profile(deviceId).funcs.filter { isBool(it.type) }.map { it.code }
        if (bools.isEmpty() || preferred in bools) return preferred
        for (c in listOf("switch_led", "switch_1", "led_switch", "switch")) if (c in bools) return c
        return bools.firstOrNull { it.startsWith("switch") } ?: bools.first()
    }

    fun setSwitch(deviceId: String, preferred: String, on: Boolean) = send(deviceId, switchCode(deviceId, preferred), on)

    /** Lê o estado liga/desliga atual de um dispositivo. */
    fun getSwitch(deviceId: String, preferred: String): Boolean {
        val code = switchCode(deviceId, preferred)
        val v = readState(deviceId)[code] ?: throw IOException("O dispositivo não informou o estado de '$code'")
        return v == true || v.toString().equals("true", ignoreCase = true)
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
        profiles.remove(deviceId)
        return sb.toString().trim()
    }

    companion object {
        fun isBool(type: String) = type.equals("Boolean", true) || type.equals("bool", true)
        fun isEnum(type: String) = type.equals("Enum", true)

        private val SECRET_FIELDS = Regex("\"(local_key|ip|lat|lon|uuid|owner_id|uid)\"\\s*:\\s*\"[^\"]*\"")

        /** O registro nunca leva a chave local do módulo, o IP de casa, a posição nem os ids da conta. */
        fun safeForLog(text: String): String = SECRET_FIELDS.replace(text) { m -> "\"${m.groupValues[1]}\":\"***\"" }
    }
}
