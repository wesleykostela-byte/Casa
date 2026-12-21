package com.wesley.casanatv

import com.wesley.nuvem.Firebase
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * v6: o Firebase das câmeras (carros/<uid>/cameras/...), com o mesmo login do carro e as mesmas regras do banco (só este
 * usuário lê e escreve ali). Pedidos diretos (REST) porque as câmeras precisam de apagar, de listar só as chaves e de
 * ouvir mudanças, coisas que a biblioteca do carro (nuvem/) não faz; ela continua cuidando do login.
 */
class Banco(private val aj: Ajustes, private val http: OkHttpClient) {
    @Volatile private var cliente: Firebase? = null
    @Volatile private var clienteId = ""

    fun firebase(): Firebase {
        val u = aj.fbUrl
        val k = aj.fbKey
        if (u.isBlank() || k.isBlank()) throw Firebase.Erro("falta configurar o Firebase")
        val id = "$u|$k"
        cliente?.takeIf { clienteId == id }?.let { return it }
        return Firebase(http, u, k, aj.tokens).also { cliente = it; clienteId = id }
    }

    /** O endereço de cameras/<caminho> (vazio = cameras), com o login. [extra] = "&shallow=true" etc. */
    fun url(caminho: String, extra: String = ""): String {
        val f = firebase()
        val uid = aj.tokens.uid.ifBlank { throw Firebase.Erro("falta entrar no Firebase") }
        val base = f.dbUrl.ifBlank { throw Firebase.Erro("falta o endereço do banco") }
        val c = if (caminho.isBlank()) "" else "/" + caminho.trim('/')
        return "$base/carros/${enc(uid)}/cameras$c.json?auth=${enc(f.token())}$extra"
    }

    /** O texto JSON de cameras/<caminho>; null = nada gravado. */
    fun get(caminho: String, extra: String = ""): String? {
        val t = pedir(Request.Builder().url(url(caminho, extra)).get().build())
        return if (t.isBlank() || t == "null") null else t
    }

    fun put(caminho: String, json: String) {
        pedir(Request.Builder().url(url(caminho, "&print=silent")).put(json.toRequestBody(JSON)).build())
    }

    /** Grava só os campos de [json] (e caminhos com barra: {"eventos/123": null} apaga). */
    fun patch(caminho: String, json: String) {
        pedir(Request.Builder().url(url(caminho, "&print=silent")).patch(json.toRequestBody(JSON)).build())
    }

    fun apagar(caminho: String) {
        pedir(Request.Builder().url(url(caminho, "&print=silent")).delete().build())
    }

    /** Para ouvir as mudanças (text/event-stream): quem chama lê e fecha. */
    fun ouvir(cliente: OkHttpClient, caminho: String): Call =
        cliente.newCall(Request.Builder().url(url(caminho)).header("Accept", "text/event-stream").get().build())

    private fun pedir(r: Request): String {
        http.newCall(r).execute().use { resp ->
            val texto = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw Firebase.Erro(Firebase.motivo(resp.code, texto))
            return texto
        }
    }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    }
}
