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

    /**
     * O endereço do banco em uso (v102: tirado do que foi colado, até do link do console). Se o banco responder que mora
     * em outra região, muda sozinho para o endereço que ele indicar: quem usa esta classe guarda o novo.
     */
    @Volatile var dbUrl: String = resolveUrl(dbUrl).orEmpty()
        private set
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
        if (dbUrl.isBlank()) throw Erro("falta o endereço do banco")
        return "$dbUrl/carros/${enc(uid)}/$part.json?auth=" + enc(token())
    }

    /** Grava [json] em carros/<uid>/<parte> (substitui o que estava). */
    fun put(part: String, json: JSONObject) {
        db { Request.Builder().url(url(part)).put(json.toString().toRequestBody(JSON)).build() }
    }

    /** Lê carros/<uid>/<parte>; null = nada gravado ainda. */
    fun get(part: String): JSONObject? {
        val text = db { Request.Builder().url(url(part)).get().build() }
        if (text.isBlank() || text == "null") return null
        return JSONObject(text)
    }

    /**
     * Um pedido ao banco. v102: se o banco disser que mora em outra região ("change your database URL to https://..."),
     * passa a usar o endereço indicado e tenta de novo uma vez. O nome do servidor que não existe vira "endereço errado".
     */
    private fun db(build: () -> Request): String {
        for (attempt in 0 until 2) {
            val req = build()
            try {
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) return text
                    if (resp.code == 401) { idToken = null; expiresAt = 0L }
                    val moved = regionUrl(text)
                    if (attempt == 0 && moved != null && moved != dbUrl) {
                        dbUrl = moved
                    } else {
                        throw Erro(motivo(resp.code, text))
                    }
                }
            } catch (e: java.net.UnknownHostException) {
                throw Erro("o endereço do banco não existe: confira o endereço")
            }
        }
        throw Erro("o banco não respondeu")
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

        /**
         * v102: o endereço do banco a partir do que a pessoa colar, sem recusar nada que dê para entender:
         * - o próprio endereço, com ou sem https, com barra, caminho, espaços ou letra maiúscula
         *   ("Https://x-default-rtdb.firebaseio.com/ ");
         * - o link do console do Firebase (".../project/<projeto>/database/<banco>/data/~2F");
         * - só o nome do projeto ou do banco ("jarvis-carro-ecd9f" ou "jarvis-carro-ecd9f-default-rtdb").
         * Fica "https://<banco>.firebaseio.com" (ou o firebasedatabase.app colado). Se o banco morar em outra região, ele
         * mesmo indica o endereço certo na primeira resposta ([db]). null = vazio.
         */
        fun resolveUrl(raw: String): String? {
            val s = raw.replace(Regex("\\s+"), "")
            if (s.isEmpty()) return null
            val lower = s.lowercase()
            // o link do console
            Regex("console\\.firebase\\.google\\.com/(?:u/\\d+/)?project/([a-z0-9-]+)(?:/database/([a-z0-9-]+))?").find(lower)?.let { m ->
                val instance = m.groupValues[2].ifBlank { m.groupValues[1] + "-default-rtdb" }
                return "https://$instance.firebaseio.com"
            }
            val host = lower.replace(Regex("^[a-z]+://"), "").substringBefore('/').substringBefore('?').substringBefore('#').trimEnd('.')
            if (host.isEmpty()) return null
            if (host.endsWith(".firebaseio.com") || host.endsWith(".firebasedatabase.app")) return "https://$host"
            // só o nome do projeto ou do banco
            if (Regex("^[a-z0-9-]+$").matches(host)) {
                val instance = if (host.endsWith("-default-rtdb")) host else "$host-default-rtdb"
                return "https://$instance.firebaseio.com"
            }
            // outro endereço qualquer: tenta assim mesmo (a resposta do banco diz se está errado)
            return "https://$host"
        }

        /** O endereço como fica guardado (vazio = nada colado). */
        fun normalizeUrl(raw: String): String = resolveUrl(raw).orEmpty()

        /** Dá para tentar com isto? (v102: qualquer coisa não vazia; quem diz se está errado é o banco.) */
        fun urlOk(raw: String): Boolean = resolveUrl(raw) != null

        /** O endereço que o banco manda usar quando mora em outra região; null = não é esse o erro. */
        fun regionUrl(body: String): String? =
            Regex("https://[a-z0-9.-]+\\.firebasedatabase\\.app", RegexOption.IGNORE_CASE).find(body)?.value?.lowercase()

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
                msg.contains("different region", true) -> "o banco mora em outra região: cole o endereço que aparece no topo da página do banco"
                code == 404 -> "o endereço do banco está errado"
                code == 423 -> "o banco está desativado no Firebase"
                else -> "erro $code do Firebase" + (if (msg.isNotBlank()) " ($msg)" else "")
            }
        }
    }
}
