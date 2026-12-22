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
    private val keep: Keep? = null,
) {
    /**
     * Onde guardar o token e o jeito de falar com cada aparelho entre uma abertura e outra do app (a central fecha e
     * reabre o Jarvis várias vezes por dia: em 11 e 12/12 foram 109 pedidos de token e 77 leituras do perfil).
     */
    interface Keep {
        fun get(key: String): String?
        fun put(key: String, value: String?)
    }

    private val http = Net.client(20)
    /**
     * v85: os comandos (POST) não são repetidos pelo cliente HTTP depois de uma falha de conexão: o pedido pode já ter
     * chegado, e o mesmo botão abre e fecha o portão (uma repetição escondida faria o contrário).
     */
    private val httpCommands = http.newBuilder().retryOnConnectionFailure(false).build()

    /**
     * v85: diferença entre o relógio da Tuya e o da central (0 = iguais). A assinatura leva a hora; a central já pulou
     * uma hora (12 e 13/12) e a Tuya recusa pedidos com a hora errada. Vem do campo "t" das respostas.
     */
    @Volatile private var clockOffset = 0L

    /** v85: quando o pedido de token falhou por último (relógio desde que a central ligou; 0 = não falhou). */
    @Volatile private var tokenFailAt = 0L

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiresAt = 0L

    fun sameConfig(url: String, id: String, sec: String) = url == baseUrl && id == clientId && sec == secret

    /** v127: um comando seu tenta de novo na hora, mesmo com o pedido de token tendo falhado há pouco. */
    fun userCommand() { tokenFailAt = 0L }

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

    /**
     * v106 (auditoria COD-03): a assinatura de um pedido à Tuya (HMAC-SHA256 em maiúsculas de client_id + token + hora +
     * "método\nsha256(corpo)\n\ncaminho"), separada para o teste de valor conhecido.
     */
    internal fun signature(method: String, path: String, body: String, accessToken: String, t: String): String =
        hmacUpper(clientId + accessToken + t + "$method\n${sha256Hex(body)}\n\n$path")

    private fun request(method: String, path: String, body: String?, useToken: Boolean, log: Boolean = true, retried: Boolean = false): JSONObject {
        val t = (System.currentTimeMillis() + clockOffset).toString()
        val bodyStr = body ?: ""
        val accessToken = if (useToken) token.orEmpty() else ""
        val sign = signature(method, path, bodyStr, accessToken, t)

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
        val client = if (method == "GET") http else httpCommands
        try {
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val ms = System.currentTimeMillis() - started
                val json = try { JSONObject(text) } catch (e: Exception) {
                    Registro.w("tuya", "$what -> HTTP ${resp.code}, resposta inválida (${ms} ms)")
                    throw IOException("Resposta inválida da Tuya (HTTP ${resp.code})")
                }
                val offsetChanged = learnClock(json.optLong("t", 0L))
                if (!json.optBoolean("success")) {
                    val code = json.optInt("code")
                    Registro.w("tuya", "$what -> ERRO $code ${json.optString("msg")} (${ms} ms)")
                    // token vencido: limpa para pedir outro na próxima chamada
                    if (code == 1010) dropToken()
                    // v85: recusado pela hora (relógio da central errado): tenta uma vez com a hora da Tuya. Recusado = não
                    // executado, então repetir um comando aqui é seguro.
                    if (!retried && offsetChanged && isClockError(code, json.optString("msg"))) {
                        Registro.i("tuya", "o relógio da central está ${clockOffset / 1000} s fora do da Tuya; repito com a hora certa")
                        return request(method, path, body, useToken, log, retried = true)
                    }
                    throw TuyaException(code, "Tuya: ${json.optString("msg")} (código $code)")
                }
                if (path.startsWith("/v1.0/token")) Registro.i("tuya", "$what -> ok, token novo (${ms} ms)")
                else if (log) Registro.i("tuya", "$what -> ok (${ms} ms) " + safeForLog(json.opt("result")?.toString().orEmpty()).take(if (method == "GET") 400 else 700))
                return json
            }
        } catch (e: TuyaException) {
            throw e
        } catch (e: IOException) {
            Registro.w("tuya", "$what -> falha de rede: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    class TuyaException(val code: Int, message: String) : IOException(message) {
        /**
         * v128: recusado antes de chegar ao módulo, com certeza (a assinatura, o token, a hora, a permissão, o plano, o módulo fora
         * do ar, um comando que ele não tem). Um "system error" fica de fora: o comando pode ter ido, e só a resposta ter falhado.
         */
        val refused: Boolean get() = code in REFUSED || code / 10_000 == 2884
    }

    /**
     * v85: guarda a diferença de relógio pela hora da resposta da Tuya ([serverT], em ms). Só conta a partir de 1 minuto
     * (a demora da rede entra na conta). Devolve true se a diferença guardada mudou.
     */
    internal fun learnClock(serverT: Long, localNow: Long = System.currentTimeMillis()): Boolean {
        if (serverT <= 0L) return false
        val off = serverT - localNow
        val next = if (kotlin.math.abs(off) > 60_000L) off else 0L
        val changed = kotlin.math.abs(next - clockOffset) > 30_000L
        if (changed) clockOffset = next
        return changed
    }

    internal fun clockOffsetMs(): Long = clockOffset

    private fun isClockError(code: Int, msg: String): Boolean =
        code == 1013 || (msg.contains("time", ignoreCase = true) && msg.contains("invalid", ignoreCase = true))

    /** Para quem é o token guardado: o mesmo endereço, Access ID e Secret (do Secret, só um resumo). */
    internal fun tokenOwner(): String = baseUrl + "|" + clientId + "|" + sha256Hex(secret).take(12)

    /** O token guardado que ainda serve (para os testes; nunca vai para o registro). */
    internal fun savedToken(): String? = restoreToken()?.first

    @Synchronized
    private fun ensureToken() {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt) return
        if (token == null) restoreToken()?.let { (t, exp) ->
            token = t
            tokenExpiresAt = exp
            return
        }
        // v85: o pedido de token falhou há pouco: quem estava esperando na fila não pede de novo (em 13/12 foram quatro
        // pedidos em meio segundo; em 11/12, rajadas de 11 a 16 a cada 30 s)
        val failed = tokenFailAt
        if (failed != 0L && android.os.SystemClock.elapsedRealtime() - failed in 0 until TOKEN_RETRY_MS) {
            throw IOException("Sem token da Tuya agora (o pedido falhou há poucos segundos)")
        }
        val r = try {
            request("GET", "/v1.0/token?grant_type=1", null, useToken = false).getJSONObject("result")
        } catch (e: Exception) {
            tokenFailAt = android.os.SystemClock.elapsedRealtime()
            throw e
        }
        tokenFailAt = 0L
        token = r.getString("access_token")
        tokenExpiresAt = System.currentTimeMillis() + (r.optLong("expire_time", 3600) - 60) * 1000
        try { keep?.put(KEEP_TOKEN, JSONObject().put("de", tokenOwner()).put("t", token).put("ate", tokenExpiresAt).toString()) } catch (e: Exception) { }
    }

    /** O token guardado, se for desta conta e ainda valer por mais de 2 minutos. Nunca vai para o registro. */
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
        dropToken()
        ensureToken()
    }

    // ---------- modo padrão ----------

    data class Function(val code: String, val type: String, val values: String)

    /** Comandos que o dispositivo aceita (modo padrão). */
    fun functions(deviceId: String, log: Boolean = true): List<Function> {
        val f = get("/v1.0/iot-03/devices/$deviceId/functions", log).getJSONObject("result").optJSONArray("functions") ?: JSONArray()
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
    fun model(deviceId: String, log: Boolean = true): List<Prop> {
        val res = get("/v2.0/cloud/thing/$deviceId/model", log).getJSONObject("result")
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
     * modo padrão vem vazio) e a categoria. Fica guardado 24 horas (também entre uma abertura e outra do app) quando
     * a Tuya respondeu tudo; com alguma falha, só 10 minutos e só na memória.
     */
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
        val old = keep?.get(KEEP_PROFILE + deviceId)?.let(Profile::fromJson) ?: return loadProfile(deviceId)
        if (fresh(old, now)) {
            profiles[deviceId] = old
            return old
        }
        // v127: vencido (24 h), mas o módulo é o mesmo: usa o guardado já e confere em segundo plano (o primeiro comando do dia
        // fazia mais três consultas antes de mexer o portão)
        refreshLater(deviceId)
        return old
    }

    /** v127: quando o perfil vencido de cada aparelho foi conferido por último (relógio desde que a central ligou). */
    private val refreshedAt = HashMap<String, Long>()

    /**
     * v127: confere o perfil em segundo plano, no máximo uma vez a cada 10 minutos por aparelho (cada conferência são três
     * consultas à Tuya) e 5 s depois, para não disputar a internet com o comando que está saindo.
     */
    private fun refreshLater(deviceId: String) {
        val mono = android.os.SystemClock.elapsedRealtime()
        synchronized(refreshedAt) {
            val last = refreshedAt[deviceId]
            if (last != null && mono - last in 0 until PROFILE_SHORT_MS) return
            refreshedAt[deviceId] = mono
        }
        Thread({
            try {
                Thread.sleep(5_000L)
                loadProfile(deviceId, background = true)
            } catch (e: Exception) { }
        }, "tuya-perfil").apply { isDaemon = true }.start()
    }

    /** [background] (v127): só troca o que já se usa se a Tuya respondeu tudo (uma falha não apaga o perfil que funciona). */
    private fun loadProfile(deviceId: String, background: Boolean = false): Profile {
        var failures = 0
        val std = try { functions(deviceId, log = false) } catch (e: Exception) { failures++; emptyList() }
        val props = if (std.isEmpty()) (try { model(deviceId, log = false) } catch (e: Exception) { failures++; emptyList() }) else emptyList()
        val byDp = std.isEmpty() && props.isNotEmpty()
        val funcs = if (!byDp) std
            else props.filter { it.access.contains("w") }.map { Function(it.code, it.type, it.values) }
        val category = try { details(deviceId, log = false).category } catch (e: Exception) { failures++; "" }
        val p = Profile(byDp, funcs, props, category, System.currentTimeMillis(), durable = failures == 0)
        // só guarda se a Tuya respondeu (um erro de rede não pode "decidir" o modo por 10 minutos)
        if (failures == 0 || (failures < 2 && !background)) profiles[deviceId] = p
        if (failures == 0) try { keep?.put(KEEP_PROFILE + deviceId, p.toJson()) } catch (e: Exception) { }
        Registro.i(
            "tuya",
            "aparelho …${deviceId.takeLast(4)}: ${if (byDp) "por DP" else "modo padrão"}, comandos " +
                funcs.joinToString(" ") { it.code }.take(240).ifBlank { "nenhum" } + ", categoria ${category.ifBlank { "?" }}" +
                when {
                    failures == 0 -> " (guardado por 24 h)"
                    background -> " ($failures consultas falharam; sigo com o guardado)"
                    else -> " ($failures consultas falharam; vale só 10 min)"
                },
        )
        return p
    }

    /** Esquece o jeito guardado de falar com o aparelho (ex.: depois de mudar o modo na plataforma da Tuya). */
    fun forget(deviceId: String) {
        profiles.remove(deviceId)
        try { keep?.put(KEEP_PROFILE + deviceId, null) } catch (e: Exception) { }
    }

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
            val dp = p.copy(byDp = true)
            profiles[deviceId] = dp
            if (dp.durable) try { keep?.put(KEEP_PROFILE + deviceId, dp.toJson()) } catch (e: Exception) { }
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
        forget(deviceId)
        return sb.toString().trim()
    }

    companion object {
        /** Os códigos do [TuyaException.refused] (developer.tuya.com, "Error Code"). */
        private val REFUSED = setOf(
            1001, 1002, 1003, 1004, 1005, 1010, 1011, 1012, 1013, 1105, 1106, 1107, 1108, 1114, 1199, 1400,
            2001, 2003, 2008, 2009, 2010, 2047, 40000308, 40000801, 40000901,
        )

        private const val KEEP_TOKEN = "token"
        private const val KEEP_PROFILE = "perfil_"
        private const val PROFILE_KEEP_MS = 24 * 60 * 60_000L
        private const val PROFILE_SHORT_MS = 10 * 60_000L
        /** v85: depois de um pedido de token que falhou, quanto esperar antes de pedir outro. */
        private const val TOKEN_RETRY_MS = 20_000L

        fun isBool(type: String) = type.equals("Boolean", true) || type.equals("bool", true)
        fun isEnum(type: String) = type.equals("Enum", true)

        private val SECRET_FIELDS = Regex("\"(local_key|ip|lat|lon|uuid|owner_id|uid)\"\\s*:\\s*\"[^\"]*\"")

        /** O registro nunca leva a chave local do módulo, o IP de casa, a posição nem os ids da conta. */
        fun safeForLog(text: String): String = SECRET_FIELDS.replace(text) { m -> "\"${m.groupValues[1]}\":\"***\"" }
    }
}
