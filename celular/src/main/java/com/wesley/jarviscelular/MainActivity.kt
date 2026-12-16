package com.wesley.jarviscelular

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.Toast
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O app do celular (v101): mostra o estado do carro que o Jarvis da central manda ao Firebase do Wesley, atualizando a
 * cada 20 segundos com a tela aberta. Na primeira vez pede o endereço do banco, a chave e o login (a senha não fica
 * guardada: só o refresh token). O último estado fica guardado para aparecer na hora, mesmo sem internet.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val http by lazy { OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build() }
    private lateinit var prefs: SharedPreferences
    private lateinit var tela: Tela
    private lateinit var scroll: ScrollView
    private var fb: Firebase? = null
    private var last: EstadoCarro? = null
    private var erro: String? = null
    private var setupStatus: String? = null
    @Volatile private var loading = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, EVERY_MS)
        }
    }

    private inner class Tokens : Firebase.Tokens {
        override var refreshToken: String
            get() = prefs.getString("refresh", "").orEmpty()
            set(v) { prefs.edit().putString("refresh", v).apply() }
        override var uid: String
            get() = prefs.getString("uid", "").orEmpty()
            set(v) { prefs.edit().putString("uid", v).apply() }
    }

    private val url: String get() = prefs.getString("url", "").orEmpty()
    private val key: String get() = prefs.getString("key", "").orEmpty()

    private fun client(): Firebase? {
        if (url.isBlank() || key.isBlank()) return null
        return fb ?: Firebase(http, url, key, Tokens()).also { fb = it }
    }

    private val connected: Boolean get() = client()?.conectado == true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("celular", Context.MODE_PRIVATE)
        tela = Tela(this)
        scroll = ScrollView(this).apply {
            setBackgroundColor(tela.bg)
            isFillViewport = true
        }
        setContentView(scroll)
        last = prefs.getString("ultimo", null)?.let { try { EstadoCarro.fromJson(JSONObject(it)) } catch (e: Exception) { null } }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (connected) {
            main.removeCallbacks(tick)
            main.post(tick)
        }
    }

    override fun onPause() {
        main.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    /** Mostra a tela certa (entrar ou o carro), sem perder a rolagem. */
    private fun render() {
        val y = scroll.scrollY
        scroll.removeAllViews()
        if (!connected) {
            scroll.addView(tela.setup(setupStatus, ::entrar, Triple(url, key, prefs.getString("email", "").orEmpty())))
        } else {
            scroll.addView(tela.carro(last, System.currentTimeMillis(), erro, Tela.Acoes(::refresh, ::verNoMapa, ::irAteOCarro, ::sair)))
            scroll.post { scroll.scrollTo(0, y) }
        }
    }

    /**
     * Entrar. v102: o endereço vale como for colado (até o link do console do Firebase ou só o nome do projeto); depois do
     * login, uma leitura do banco confirma o endereço (se o banco indicar outro, de outra região, fica o novo).
     */
    private fun entrar(u: String, k: String, email: String, senha: String) {
        val url = Firebase.resolveUrl(u)
        if (url == null || k.isBlank() || email.isBlank() || senha.isBlank()) {
            setupStatus = "Falta o endereço do banco, a chave, o e-mail ou a senha."
            render()
            return
        }
        prefs.edit().putString("url", url).putString("key", k.replace(Regex("\\s+"), "")).putString("email", email.trim()).apply()
        fb = null
        setupStatus = "Entrando..."
        render()
        io.execute {
            val r = try {
                val f = client() ?: throw Firebase.Erro("falta o endereço do banco ou a chave")
                f.signIn(email, senha)
                try {
                    f.get(EstadoCarro.PATH)?.let { o ->
                        last = EstadoCarro.fromJson(o)
                        prefs.edit().putString("ultimo", o.toString()).apply()
                    }
                } catch (e: Firebase.Erro) {
                    // o login deu certo, o banco não: sai do login para corrigir o endereço
                    f.signOut()
                    throw e
                }
                if (f.dbUrl != url) prefs.edit().putString("url", f.dbUrl).apply()
                null
            } catch (e: Firebase.Erro) {
                e.motivo
            } catch (e: Exception) {
                "sem internet agora"
            }
            main.post {
                setupStatus = r?.let { "Não entrou: $it." }
                render()
                if (r == null) {
                    main.removeCallbacks(tick)
                    main.post(tick)
                }
            }
        }
    }

    /** Busca o estado do carro no Firebase. */
    private fun refresh() {
        val f = client() ?: return
        if (loading) return
        loading = true
        io.execute {
            var got: EstadoCarro? = null
            var problem: String? = null
            try {
                val o = f.get(EstadoCarro.PATH)
                if (o != null) {
                    got = EstadoCarro.fromJson(o)
                    prefs.edit().putString("ultimo", o.toString()).apply()
                }
            } catch (e: Firebase.Erro) {
                problem = e.motivo
            } catch (e: Exception) {
                problem = "sem internet"
            }
            main.post {
                loading = false
                if (got != null) last = got
                erro = problem
                // o login venceu: volta para a tela de entrar
                if (!f.conectado) setupStatus = problem?.let { "Entre de novo: $it." }
                render()
            }
        }
    }

    private fun verNoMapa() {
        val e = last ?: return
        val lat = e.lat ?: return
        val lon = e.lon ?: return
        val ll = String.format(Locale.US, "%.6f,%.6f", lat, lon)
        open(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$ll?q=$ll(Carro)")))
    }

    /** Leva até o carro: pelo Waze, se tiver; senão, pelo mapa do celular. */
    private fun irAteOCarro() {
        val e = last ?: return
        val lat = e.lat ?: return
        val lon = e.lon ?: return
        val ll = String.format(Locale.US, "%.6f,%.6f", lat, lon)
        val waze = Intent(Intent.ACTION_VIEW, Uri.parse("waze://?ll=$ll&navigate=yes")).setPackage("com.waze")
        if (waze.resolveActivity(packageManager) != null) open(waze)
        else open(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$ll&mode=w")))
    }

    private fun open(i: Intent) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Nenhum app de mapa abriu.", Toast.LENGTH_LONG).show()
        }
    }

    private fun sair() {
        client()?.signOut()
        prefs.edit().remove("ultimo").apply()
        last = null
        erro = null
        setupStatus = null
        main.removeCallbacks(tick)
        render()
    }

    companion object {
        private const val EVERY_MS = 20_000L
    }
}
