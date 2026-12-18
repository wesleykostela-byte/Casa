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

    /** Para os testes (um servidor falso no lugar do Google): os endereços do login e da renovação. */
    internal var loginBase = "https://identitytoolkit.googleapis.com"
    internal var tokenBase = "https://securetoken.googleapis.com"

    /** Para os testes: o endereço do banco sem passar pela conferência de ser do Firebase. */
    internal fun bancoDeTeste(url: String) {
        dbUrl = url
    }
    @Volatile private var idToken: String? = null
    @Volatile private var expiresAt = 0L

    val conectado: Boolean get() = tokens.refreshToken.isNotBlank() && tokens.uid.isNotBlank()

    /** Entra com o e-mail e a senha. Devolve o usuário (uid). A senha não é guardada. */
    fun signIn(email: String, password: String): String {
        val body = JSONObject().put("email", email.trim()).put("password", password).put("returnSecureToken", true)
        val req = Request.Builder()
            .url("$loginBase/v1/accounts:signInWithPassword?key=" + enc(apiKey))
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
            .url("$tokenBase/v1/token?key=" + enc(apiKey))
            .post(FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh).build())
            .build()
        val o = try {
            call(req)
        } catch (e: Erro) {
            // v106 (auditoria): senha trocada, usuário apagado ou desativado: o refresh token não serve mais. Apaga, para o
            // app voltar à tela de entrar (antes ficava tentando para sempre, e os avisos paravam calados)
            if (e.motivo == LOGIN_VENCEU || e.motivo.startsWith("o usuário está desativado")) tokens.refreshToken = ""
            throw e
        }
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

    /** v117: a internet funciona? (o endereço do login do Google resolve) */
    private fun online(): Boolean = try {
        java.net.InetAddress.getByName("identitytoolkit.googleapis.com")
        true
    } catch (e: Exception) {
        false
    }

    /** Grava [json] em carros/<uid>/<parte> (substitui o que estava). */
    fun put(part: String, json: JSONObject) {
        // v106: print=silent: o banco responde 204 sem devolver o mesmo JSON (metade do tráfego)
        db { Request.Builder().url(url(part) + "&print=silent").put(json.toString().toRequestBody(JSON)).build() }
    }

    /**
     * v117 (segunda auditoria, CEL2-04): grava só os campos de [json] em carros/<uid>/<parte> e mantém os outros (PATCH).
     * O estado curto do desligar vai assim: se a BYD fechar o app antes do completo, a autonomia, a economia e a revisão
     * do último completo continuam no banco.
     */
    fun patch(part: String, json: JSONObject) {
        db { Request.Builder().url(url(part) + "&print=silent").patch(json.toString().toRequestBody(JSON)).build() }
    }

    /**
     * v106 (auditoria SEG-06): as regras do banco estão fechadas? Lê o estado SEM o login: o certo é o banco recusar.
     * true = fechadas; false = ABERTAS (qualquer pessoa com o endereço lê o carro); null = não deu para saber.
     */
    fun regrasFechadas(): Boolean? {
        val uid = tokens.uid.ifBlank { return null }
        if (dbUrl.isBlank()) return null
        return try {
            val req = Request.Builder().url("$dbUrl/carros/${enc(uid)}/estado.json?shallow=true").get().build()
            http.newCall(req).execute().use { r ->
                when (r.code) {
                    401, 403 -> true
                    200 -> false
                    else -> null
                }
            }
        } catch (e: Exception) {
            null
        }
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
        var renewed = false
        for (attempt in 0 until 3) {
            val req = build()
            var retry = false
            try {
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) return text
                    val moved = regionUrl(text)
                    when {
                        // v106 (auditoria): 401 com o token vencido no meio do caminho: renova e tenta de novo uma vez, antes
                        // de culpar as regras do banco
                        resp.code == 401 && !renewed -> {
                            idToken = null
                            expiresAt = 0L
                            renewed = true
                            retry = true
                        }
                        moved != null && moved != dbUrl && attempt < 2 -> {
                            dbUrl = moved
                            retry = true
                        }
                        else -> {
                            if (resp.code == 401) { idToken = null; expiresAt = 0L }
                            throw Erro(motivo(resp.code, text))
                        }
                    }
                }
            } catch (e: java.net.UnknownHostException) {
                // v117 (segunda auditoria, CEL2-05): sem internet, o nome de qualquer endereço falha do mesmo jeito; só culpa o
                // endereço do banco se o do login do Google resolver
                throw Erro(if (online()) "o endereço do banco não existe: confira o endereço" else "sem internet agora")
            }
            if (!retry) break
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
        /** O login não vale mais (o app volta para a tela de entrar). */
        const val LOGIN_VENCEU = "o login venceu: entre de novo"

        /** Renova 5 minutos antes de vencer. */
        private const val SKEW_MS = 5 * 60_000L

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /**
         * v102: o endereço do banco a partir do que a pessoa colar, sem recusar nada que dê para entender:
         * - o próprio endereço, com ou sem https, com barra, caminho, espaços ou letra maiúscula
         *   ("Https://x-default-rtdb.firebaseio.com/ ");
         * - o link do console do Firebase (".../project/<projeto>/database/<banco>/data/~2F");
         * - só o nome do projeto ou do banco ("meu-carro-1a2b3" ou "meu-carro-1a2b3-default-rtdb").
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
            // v106 (auditoria): outro endereço qualquer é recusado. O login (o token) vai no endereço do banco: um erro de
            // digitação que caísse no site de outra pessoa entregaria o token a ela
            return null
        }

        /** O endereço como fica guardado (vazio = nada colado). */
        fun normalizeUrl(raw: String): String = resolveUrl(raw).orEmpty()

        /** Dá para tentar com isto? (v106: só endereços do Firebase, o link do console ou o nome do projeto.) */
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
                msg.contains("TOKEN_EXPIRED") || msg.contains("INVALID_REFRESH_TOKEN") || msg.contains("USER_NOT_FOUND") -> LOGIN_VENCEU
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
