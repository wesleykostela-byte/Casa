package com.wesley.nuvem

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/**
 * O acesso ao Firebase do Wesley (v101), igual no carro e no celular, só pela internet comum (REST), sem as bibliotecas
 * do Google: a central da BYD não tem os serviços do Google.
 *
 * - Login com e-mail e senha uma vez só ([signIn]); fica guardado só o "refresh token" ([Tokens]), nunca a senha.
 * - Cada pedido usa um token de 1 hora, renovado sozinho ([token]).
 * - O banco (Realtime Database) guarda tudo em carros/<o usuário>/..., e as regras do banco só deixam esse usuário ler e
 *   escrever ali.
 *
 * Nada disto vai para registro nenhum: a chave, os tokens e o endereço do banco ficam só no aparelho.
 */
class Firebase(
    private val http: OkHttpClient,
    dbUrl: String,
    private val apiKey: String,
    private val tokens: Tokens,
) {
    /** Onde o refresh token e o usuário ficam guardados (as preferências de cada app). */
    interface Tokens {
        var refreshToken: String
        var uid: String
    }

    /** O erro do Firebase em português, para a tela ("senha errada", "chave inválida"...). */
    class Erro(val motivo: String) : IOException(motivo)

    private val base = normalizeUrl(dbUrl)
    @Volatile private var idToken: String? = null
    @Volatile private var expiresAt = 0L

    val conectado: Boolean get() = tokens.refreshToken.isNotBlank() && tokens.uid.isNotBlank()

    /** Entra com o e-mail e a senha. Devolve o usuário (uid). A senha não é guardada. */
    fun signIn(email: String, password: String): String {
        val body = JSONObject().put("email", email.trim()).put("password", password).put("returnSecureToken", true)
        val req = Request.Builder()
            .url("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=" + enc(apiKey))
            .post(body.toString().toRequestBody(JSON))
            .build()
        val o = call(req)
        val uid = o.optString("localId")
        val refresh = o.optString("refreshToken")
        if (uid.isBlank() || refresh.isBlank()) throw Erro("o Firebase não devolveu o login")
        tokens.uid = uid
        tokens.refreshToken = refresh
        idToken = o.optString("idToken").ifBlank { null }
        expiresAt = System.currentTimeMillis() + (o.optString("expiresIn").toLongOrNull() ?: 3600L) * 1000L - SKEW_MS
        return uid
    }

    /** Esquece o login (o botão Sair do celular). */
    fun signOut() {
        tokens.refreshToken = ""
        tokens.uid = ""
        idToken = null
        expiresAt = 0L
    }

    /** Um token válido (renova pelo refresh token quando falta menos de 5 minutos). */
    @Synchronized
    fun token(): String {
        val now = System.currentTimeMillis()
        idToken?.let { if (now < expiresAt) return it }
        val refresh = tokens.refreshToken
        if (refresh.isBlank()) throw Erro("falta entrar com o e-mail e a senha")
        val req = Request.Builder()
            .url("https://securetoken.googleapis.com/v1/token?key=" + enc(apiKey))
            .post(FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh).build())
            .build()
        val o = call(req)
        val token = o.optString("id_token")
        if (token.isBlank()) throw Erro("o Firebase não renovou o login")
        o.optString("refresh_token").takeIf { it.isNotBlank() }?.let { tokens.refreshToken = it }
        idToken = token
        expiresAt = now + (o.optString("expires_in").toLongOrNull() ?: 3600L) * 1000L - SKEW_MS
        return token
    }

    /** O caminho do usuário no banco: carros/<uid>/<parte>. */
    private fun url(part: String): String {
        val uid = tokens.uid.ifBlank { throw Erro("falta entrar com o e-mail e a senha") }
        return "$base/carros/${enc(uid)}/$part.json?auth=" + enc(token())
    }

    /** Grava [json] em carros/<uid>/<parte> (substitui o que estava). */
    fun put(part: String, json: JSONObject) {
        val req = Request.Builder().url(url(part)).put(json.toString().toRequestBody(JSON)).build()
        call(req)
    }

    /** Lê carros/<uid>/<parte>; null = nada gravado ainda. */
    fun get(part: String): JSONObject? {
        val req = Request.Builder().url(url(part)).get().build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw Erro(motivo(resp.code, text))
            if (text.isBlank() || text == "null") return null
            return JSONObject(text)
        }
    }

    private fun call(req: Request): JSONObject {
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                // o token pode ter vencido antes da hora: na próxima vez pede outro
                if (resp.code == 401) { idToken = null; expiresAt = 0L }
                throw Erro(motivo(resp.code, text))
            }
            return try { JSONObject(text) } catch (e: Exception) { JSONObject() }
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        /** Renova 5 minutos antes de vencer. */
        private const val SKEW_MS = 5 * 60_000L

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /** "https://x-default-rtdb.firebaseio.com/" ou sem o https: fica "https://x-default-rtdb.firebaseio.com". */
        fun normalizeUrl(raw: String): String {
            var u = raw.trim().trimEnd('/')
            if (u.isNotEmpty() && !u.startsWith("http")) u = "https://$u"
            return u.replace(Regex("^http://"), "https://")
        }

        /** O endereço parece de um banco do Firebase? */
        fun urlOk(raw: String): Boolean = Regex("^https://[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(firebaseio\\.com|firebasedatabase\\.app)$")
            .matches(normalizeUrl(raw).lowercase())

        /** A resposta de erro do Firebase em português (sem tokens nem endereços). */
        fun motivo(code: Int, body: String): String {
            val msg = try {
                val e = JSONObject(body).opt("error")
                when (e) {
                    is JSONObject -> e.optString("message")
                    is String -> e
                    else -> ""
                }
            } catch (x: Exception) { "" }
            return when {
                msg.contains("INVALID_LOGIN_CREDENTIALS") || msg.contains("INVALID_PASSWORD") || msg.contains("EMAIL_NOT_FOUND") ->
                    "e-mail ou senha errados"
                msg.contains("USER_DISABLED") -> "o usuário está desativado no Firebase"
                msg.contains("OPERATION_NOT_ALLOWED") || msg.contains("PASSWORD_LOGIN_DISABLED") -> "o login com e-mail e senha não está ativado no Firebase (Authentication)"
                msg.contains("API_KEY_INVALID") || msg.contains("API key not valid") -> "a chave de API está errada"
                msg.contains("TOKEN_EXPIRED") || msg.contains("INVALID_REFRESH_TOKEN") || msg.contains("USER_NOT_FOUND") -> "o login venceu: entre de novo"
                msg.contains("TOO_MANY_ATTEMPTS") -> "muitas tentativas: espere um pouco"
                code == 401 || msg.contains("Permission denied", true) -> "o banco recusou: confira as regras do banco"
                code == 404 -> "o endereço do banco está errado"
                code == 423 -> "o banco está desativado no Firebase"
                else -> "erro $code do Firebase" + (if (msg.isNotBlank()) " ($msg)" else "")
            }
        }
    }
}
