package com.wesley.jarviscelular

import android.content.Context
import android.content.SharedPreferences
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * A conta do Firebase no celular (v104: separada da tela, porque os avisos e o widget também leem o carro): o endereço,
 * a chave, o login (só o refresh token) e o último estado e as últimas viagens guardados.
 */
object Conta {
    fun prefs(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences("celular", Context.MODE_PRIVATE)

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    }

    private class Tokens(private val p: SharedPreferences) : Firebase.Tokens {
        override var refreshToken: String
            get() = p.getString("refresh", "").orEmpty()
            set(v) { p.edit().putString("refresh", v).apply() }
        override var uid: String
            get() = p.getString("uid", "").orEmpty()
            set(v) { p.edit().putString("uid", v).apply() }
    }

    @Volatile private var cached: Firebase? = null
    @Volatile private var cachedId = ""

    fun url(ctx: Context): String = prefs(ctx).getString("url", "").orEmpty()
    fun key(ctx: Context): String = prefs(ctx).getString("key", "").orEmpty()
    fun email(ctx: Context): String = prefs(ctx).getString("email", "").orEmpty()
    /** v104: a chave do TomTom que o carro passou (o mapa de satélite); vazio = mapa comum. Nunca aparece na tela. */
    fun tomtom(ctx: Context): String = prefs(ctx).getString("tomtom", "").orEmpty()

    /** O acesso ao Firebase; null = ainda sem o endereço ou a chave. */
    fun client(ctx: Context): Firebase? {
        val u = url(ctx)
        val k = key(ctx)
        if (u.isBlank() || k.isBlank()) return null
        val id = "$u|$k"
        cached?.takeIf { cachedId == id }?.let { return it }
        return Firebase(http, u, k, Tokens(prefs(ctx))).also { cached = it; cachedId = id }
    }

    fun connected(ctx: Context): Boolean = client(ctx)?.conectado == true

    /** Guarda o endereço, a chave e o e-mail (antes de entrar). */
    fun save(ctx: Context, url: String, key: String, email: String) {
        prefs(ctx).edit().putString("url", url).putString("key", key).putString("email", email).apply()
        cached = null
    }

    fun lastState(ctx: Context): EstadoCarro? =
        prefs(ctx).getString("ultimo", null)?.let { try { EstadoCarro.fromJson(JSONObject(it)) } catch (e: Exception) { null } }

    /** v105: quando o celular leu o carro pela última vez (0 = nunca). */
    fun conferido(ctx: Context): Long = prefs(ctx).getLong("conferido", 0L)

    fun lastTrips(ctx: Context): List<EstadoCarro.Viagem> =
        prefs(ctx).getString("viagens", null)?.let { try { EstadoCarro.Viagem.listFrom(JSONObject(it)) } catch (e: Exception) { null } }.orEmpty()

    /**
     * Lê o carro no Firebase e guarda (estado e viagens). Devolve o estado novo (null = nada gravado ainda).
     * Lança [Firebase.Erro] ou erro de rede. Fora da thread da tela.
     */
    fun fetch(ctx: Context): Pair<EstadoCarro?, List<EstadoCarro.Viagem>> {
        val f = client(ctx) ?: throw Firebase.Erro("falta entrar")
        val o = f.get(EstadoCarro.PATH)
        val t = try { f.get(EstadoCarro.Viagem.PATH) } catch (e: Exception) { null }
        val c = try { f.get(EstadoCarro.CONFIG_PATH) } catch (e: Exception) { null }
        val p = prefs(ctx).edit()
        c?.optString("tomtom")?.takeIf { it.isNotBlank() }?.let { p.putString("tomtom", it) }
        if (o != null) p.putString("ultimo", o.toString())
        if (t != null) p.putString("viagens", t.toString())
        if (f.dbUrl != url(ctx)) p.putString("url", f.dbUrl)
        p.putLong("conferido", System.currentTimeMillis())
        p.apply()
        return (o?.let { EstadoCarro.fromJson(it) } ?: lastState(ctx)) to (t?.let { EstadoCarro.Viagem.listFrom(it) } ?: lastTrips(ctx))
    }

    fun signOut(ctx: Context) {
        client(ctx)?.signOut()
        prefs(ctx).edit().remove("ultimo").remove("viagens").remove("avisados").remove("tomtom").remove("conferido").apply()
    }
}
