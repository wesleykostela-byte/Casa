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

    /** Pulso de ~1 s no relé, como apertar o botão do controle do portão. */
    fun pulse(deviceId: String, code: String) {
        sendCommand(deviceId, code, true)
        Thread.sleep(1000)
        sendCommand(deviceId, code, false)
    }
}
