package com.wesley.casanatv

import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** O carro na TV: o mesmo estado que o Jarvis da central manda ao Firebase e o Jarvis Celular mostra. */
class Carro(private val aj: Ajustes) {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()

    @Volatile private var cliente: Firebase? = null
    @Volatile private var clienteId = ""

    private fun firebase(): Firebase? {
        val u = aj.fbUrl
        val k = aj.fbKey
        if (u.isBlank() || k.isBlank()) return null
        val id = "$u|$k"
        cliente?.takeIf { clienteId == id }?.let { return it }
        return Firebase(http, u, k, aj.tokens).also { cliente = it; clienteId = id }
    }

    /** Entra com o e-mail e a senha (a senha não é guardada). Lança [Firebase.Erro] com o motivo em português. */
    fun entrar(email: String, senha: String) {
        val f = firebase() ?: throw Firebase.Erro("faltam o endereço do banco e a chave de API")
        f.signIn(email, senha)
        aj.fbEmail = email.trim()
    }

    /** Lê o estado do carro (fora da thread da tela). null = nada gravado ainda. */
    fun ler(): EstadoCarro? {
        val f = firebase() ?: return null
        val o = f.get(EstadoCarro.PATH)
        if (f.dbUrl.isNotBlank() && f.dbUrl != aj.fbUrl) aj.fbUrl = f.dbUrl
        if (o != null) aj.p.edit().putString("carro_ultimo", o.toString()).apply()
        return o?.let { EstadoCarro.fromJson(it).corrigido() } ?: ultimo()
    }

    /** O último estado lido (para a tela abrir já com alguma coisa). */
    fun ultimo(): EstadoCarro? =
        aj.p.getString("carro_ultimo", null)?.let { try { EstadoCarro.fromJson(JSONObject(it)).corrigido() } catch (e: Exception) { null } }

    fun sair() {
        firebase()?.signOut()
        aj.p.edit().remove("carro_ultimo").apply()
    }
}
