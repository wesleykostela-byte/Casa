package com.wesley.casanatv

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente mínimo da Tuya Cloud (OpenAPI), a mesma lógica do TuyaClient do carro (v85+): assinatura HMAC-SHA256, token
 * guardado, acerto do relógio pela hora da Tuya, e os dois jeitos de falar com o módulo (modo padrão ou por DP, como o
 * módulo da Garen do portão). O registro nunca leva chave, token nem assinatura.
 */
class Tuya(
    private val baseUrl: String,
    private val clientId: String,
    private val secret: String,
    private val keep: Keep? = null,
) {
    interface Keep {
        fun get(key: String): String?
        fun put(key: String, value: String?)
        /** v14: saiu mais um pedido (o plano grátis conta todos, até os que dão erro). */
        fun consulta() {}
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Os comandos não são repetidos pelo cliente HTTP: o mesmo botão abre e fecha o portão. */
    private val httpCommands = http.newBuilder().retryOnConnectionFailure(false).build()

    @Volatile private var clockOffset = 0L
    @Volatile private var token: String? = null
    @Volatile private var tokenExpiresAt = 0L

    fun sameConfig(url: String, id: String, sec: String) = url == baseUrl && id == clientId && sec == secret

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hmacUpper(s: String): String {
        if (secret.isBlank()) throw IOException("O Access Secret da Tuya está vazio.")
        if (clientId.isBlank()) throw IOException("O Access ID da Tuya está vazio.")
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(s.toByteArray()).joinToString("") { "%02X".format(it) }
    }

    private fun signature(method: String, path: String, body: String, accessToken: String, t: String): String =
        hmacUpper(clientId + accessToken + t + "$method\n${sha256Hex(body)}\n\n$path")

    class TuyaException(val code: Int, message: String) : IOException(message)

    private fun request(method: String, path: String, body: String?, useToken: Boolean, retried: Boolean = false): JSONObject {
        val t = (System.currentTimeMillis() + clockOffset).toString()
        val bodyStr = body ?: ""
        val accessToken = if (useToken) token.orEmpty() else ""
        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("client_id", clientId)
            .header("sign", signature(method, path, bodyStr, accessToken, t))
            .header("t", t)
            .header("sign_method", "HMAC-SHA256")
        if (useToken) builder.header("access_token", accessToken)
        builder.method(method, if (method == "GET") null else bodyStr.toRequestBody("application/json".toMediaType()))
        val what = "$method ${path.substringBefore('?')}"
        val client = if (method == "GET") http else httpCommands
        try { keep?.consulta() } catch (e: Exception) { }
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (e: Exception) {
                throw IOException("Resposta inválida da Tuya (HTTP ${resp.code})")
            }
            val offsetChanged = learnClock(json.optLong("t", 0L))
            if (!json.optBoolean("success")) {
                val code = json.optInt("code")
                Log.w(TAG, "$what -> erro $code ${json.optString("msg")}")
                if (code == 1010) dropToken()
                if (!retried && offsetChanged && (code == 1013 || json.optString("msg").contains("time", true))) {
                    return request(method, path, body, useToken, retried = true)
                }
                throw TuyaException(code, "Tuya: ${json.optString("msg")} (código $code)")
            }
            return json
        }
    }

    private fun learnClock(serverT: Long): Boolean {
        if (serverT <= 0L) return false
        val off = serverT - System.currentTimeMillis()
        val next = if (kotlin.math.abs(off) > 60_000L) off else 0L
        val changed = kotlin.math.abs(next - clockOffset) > 30_000L
        if (changed) clockOffset = next
        return changed
    }

    private fun tokenOwner(): String = baseUrl + "|" + clientId + "|" + sha256Hex(secret).take(12)

    @Synchronized
    private fun ensureToken() {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt) return
        if (token == null) restoreToken()?.let { (t, exp) ->
            token = t
            tokenExpiresAt = exp
            return
        }
        val r = request("GET", "/v1.0/token?grant_type=1", null, useToken = false).getJSONObject("result")
        token = r.getString("access_token")
        tokenExpiresAt = System.currentTimeMillis() + (r.optLong("expire_time", 3600) - 60) * 1000
        try {
            keep?.put(KEEP_TOKEN, JSONObject().put("de", tokenOwner()).put("t", token).put("ate", tokenExpiresAt).toString())
        } catch (e: Exception) { }
    }

    private fun restoreToken(): Pair<String, Long>? = try {
        val o = JSONObject(keep?.get(KEEP_TOKEN) ?: "")
        val t = o.optString("t")
        val exp = o.optLong("ate")
        if (o.optString("de") == tokenOwner() && t.isNotBlank() && exp - System.currentTimeMillis() > 2 * 60_000L) t to exp else null
    } catch (e: Exception) {
        null
    }

    private fun dropToken() {
        token = null
        try { keep?.put(KEEP_TOKEN, null) } catch (e: Exception) { }
    }

    private fun call(method: String, path: String, body: String? = null): JSONObject {
        ensureToken()
        return try {
            request(method, path, body, useToken = true)
        } catch (e: TuyaException) {
            if (e.code != 1010) throw e
            ensureToken()
            request(method, path, body, useToken = true)
        }
    }

    private fun get(path: String): JSONObject = call("GET", path)

    /** Só confere se o Access ID e o Secret estão certos (pede um token novo). */
    fun testConnection() {
        dropToken()
        ensureToken()
    }

    // ---------- modo padrão ----------

    data class Function(val code: String, val type: String, val values: String)

    fun functions(deviceId: String): List<Function> {
        val f = get("/v1.0/iot-03/devices/$deviceId/functions").getJSONObject("result").optJSONArray("functions") ?: JSONArray()
        return (0 until f.length()).map { i ->
            val o = f.getJSONObject(i)
            Function(o.optString("code"), o.optString("type"), o.optString("values"))
        }
    }

    fun status(deviceId: String): Map<String, Any?> {
        val arr = get("/v1.0/iot-03/devices/$deviceId/status").getJSONArray("result")
        val out = LinkedHashMap<String, Any?>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out[o.optString("code")] = o.opt("value")
        }
        return out
    }

    fun sendCommand(deviceId: String, code: String, value: Any) {
        val body = JSONObject().put("commands", JSONArray().put(JSONObject().put("code", code).put("value", value))).toString()
        call("POST", "/v1.0/iot-03/devices/$deviceId/commands", body)
    }

    /** Se o aparelho está online (null = não deu para saber). */
    fun online(deviceId: String): Boolean? {
        for (path in listOf("/v2.0/cloud/thing/$deviceId", "/v1.0/devices/$deviceId", "/v1.0/iot-03/devices/$deviceId")) {
            try {
                val d = get(path).getJSONObject("result")
                return if (d.has("is_online")) d.optBoolean("is_online") else d.optBoolean("online")
            } catch (e: Exception) { }
        }
        return null
    }

    private fun category(deviceId: String): String {
        for (path in listOf("/v2.0/cloud/thing/$deviceId", "/v1.0/devices/$deviceId", "/v1.0/iot-03/devices/$deviceId")) {
            try {
                return get(path).getJSONObject("result").optString("category")
            } catch (e: Exception) { }
        }
        throw IOException("sem resposta")
    }

    /** v15: a chave local do aparelho: com ela, a TV fala com ele pela rede de casa. Fica só no Fire Stick. */
    fun chaveLocal(deviceId: String): String {
        var erro: Exception? = null
        for (path in listOf("/v2.0/cloud/thing/$deviceId", "/v1.0/devices/$deviceId", "/v1.0/iot-03/devices/$deviceId")) {
            try {
                val k = get(path).getJSONObject("result").optString("local_key")
                if (k.length == 16) return k
            } catch (e: Exception) {
                erro = erro ?: e
            }
        }
        throw erro ?: IOException("a nuvem não entregou a chave local do módulo")
    }

    // ---------- por DP (API nova) ----------

    data class Prop(val code: String, val dpId: Int, val type: String, val access: String, val values: String)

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

    fun issue(deviceId: String, code: String, value: Any) {
        val props = JSONObject().put(code, value)
        val path = "/v2.0/cloud/thing/$deviceId/shadow/properties/issue"
        try {
            call("POST", path, JSONObject().put("properties", props.toString()).toString())
        } catch (e: TuyaException) {
            if (e.code == 1109 || e.message.orEmpty().contains("param", true)) {
                call("POST", path, JSONObject().put("properties", props).toString())
            } else throw e
        }
    }

    // ---------- escolha automática do jeito de falar com o aparelho ----------

    data class Profile(
        val byDp: Boolean,
        val funcs: List<Function>,
        val props: List<Prop>,
        val category: String,
        val at: Long,
        val durable: Boolean = true,
    ) {
        fun toJson(): String {
            val f = JSONArray()
            for (x in funcs) f.put(JSONObject().put("code", x.code).put("type", x.type).put("values", x.values))
            val p = JSONArray()
            for (x in props) p.put(JSONObject().put("code", x.code).put("dp", x.dpId).put("type", x.type).put("access", x.access).put("values", x.values))
            return JSONObject().put("byDp", byDp).put("category", category).put("at", at).put("funcs", f).put("props", p).toString()
        }

        companion object {
            fun fromJson(text: String): Profile? = try {
                val o = JSONObject(text)
                val f = o.optJSONArray("funcs") ?: JSONArray()
                val p = o.optJSONArray("props") ?: JSONArray()
                Profile(
                    byDp = o.getBoolean("byDp"),
                    funcs = (0 until f.length()).map { i -> f.getJSONObject(i).let { Function(it.optString("code"), it.optString("type"), it.optString("values")) } },
                    props = (0 until p.length()).map { i ->
                        p.getJSONObject(i).let { Prop(it.optString("code"), it.optInt("dp"), it.optString("type"), it.optString("access"), it.optString("values")) }
                    },
                    category = o.optString("category"),
                    at = o.getLong("at"),
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    private val profiles = ConcurrentHashMap<String, Profile>()

    private fun fresh(p: Profile, now: Long): Boolean =
        now - p.at in 0 until (if (p.durable) PROFILE_KEEP_MS else PROFILE_SHORT_MS)

    fun profile(deviceId: String): Profile {
        val now = System.currentTimeMillis()
        profiles[deviceId]?.let { if (fresh(it, now)) return it }
        keep?.get(KEEP_PROFILE + deviceId)?.let(Profile::fromJson)?.let {
            if (fresh(it, now)) {
                profiles[deviceId] = it
                return it
            }
        }
        var failures = 0
        val std = try { functions(deviceId) } catch (e: Exception) { failures++; emptyList() }
        val props = if (std.isEmpty()) (try { model(deviceId) } catch (e: Exception) { failures++; emptyList() }) else emptyList()
        val byDp = std.isEmpty() && props.isNotEmpty()
        val funcs = if (!byDp) std else props.filter { it.access.contains("w") }.map { Function(it.code, it.type, it.values) }
        val cat = try { category(deviceId) } catch (e: Exception) { failures++; "" }
        val p = Profile(byDp, funcs, props, cat, System.currentTimeMillis(), durable = failures == 0)
        if (failures < 2) profiles[deviceId] = p
        if (failures == 0) try { keep?.put(KEEP_PROFILE + deviceId, p.toJson()) } catch (e: Exception) { }
        Log.i(TAG, "aparelho …${deviceId.takeLast(4)}: ${if (byDp) "por DP" else "modo padrão"}, comandos " + funcs.joinToString(" ") { it.code }.take(200))
        return p
    }

    fun forget(deviceId: String) {
        profiles.remove(deviceId)
        try { keep?.put(KEEP_PROFILE + deviceId, null) } catch (e: Exception) { }
    }

    fun readState(deviceId: String): Map<String, Any?> =
        if (profile(deviceId).byDp) shadow(deviceId) else status(deviceId)

    fun send(deviceId: String, code: String, value: Any) {
        val p = profile(deviceId)
        if (p.byDp) {
            issue(deviceId, code, value)
            return
        }
        try {
            sendCommand(deviceId, code, value)
        } catch (e: TuyaException) {
            if (e.code != 2008) throw e
            issue(deviceId, code, value)
            val dp = p.copy(byDp = true)
            profiles[deviceId] = dp
            if (dp.durable) try { keep?.put(KEEP_PROFILE + deviceId, dp.toJson()) } catch (x: Exception) { }
        }
    }

    /** Pulso de ~1 s no relé, como apertar o botão do controle do portão. */
    fun pulse(deviceId: String, code: String) {
        send(deviceId, code, true)
        Thread.sleep(1000)
        send(deviceId, code, false)
    }

    companion object {
        private const val TAG = "tuya"
        private const val KEEP_TOKEN = "token"
        private const val KEEP_PROFILE = "perfil_"
        private const val PROFILE_KEEP_MS = 24 * 60 * 60_000L
        private const val PROFILE_SHORT_MS = 10 * 60_000L

        fun isBool(type: String) = type.equals("Boolean", true) || type.equals("bool", true)
        fun isEnum(type: String) = type.equals("Enum", true)
    }
}
