package com.wesley.jarviscelular

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.Toast
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import java.util.Locale
import java.util.concurrent.Executors

/**
 * O app do celular: mostra o estado do carro que o Jarvis da central manda ao Firebase do Wesley, atualizando a cada
 * 20 segundos com a tela aberta. Na primeira vez pede o endereço do banco, a chave e o login (a senha não fica guardada).
 * v104: as últimas viagens, os avisos (mesmo com o app fechado) e o widget.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var tela: Tela
    private lateinit var scroll: ScrollView
    private var last: EstadoCarro? = null
    private var trips: List<EstadoCarro.Viagem> = emptyList()
    private var erro: String? = null
    private var setupStatus: String? = null
    @Volatile private var loading = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, EVERY_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tela = Tela(this)
        scroll = ScrollView(this).apply {
            setBackgroundColor(tela.bg)
            isFillViewport = true
        }
        setContentView(scroll)
        last = Conta.lastState(this)
        trips = Conta.lastTrips(this)
        render()
        if (Conta.connected(this)) startExtras()
    }

    /** Os avisos e o widget (depois de entrar). */
    private fun startExtras() {
        Avisos.channel(this)
        Avisos.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        if (Conta.connected(this)) {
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
        if (!Conta.connected(this)) {
            scroll.addView(tela.setup(setupStatus, ::entrar, Triple(Conta.url(this), Conta.key(this), Conta.email(this))))
        } else {
            scroll.addView(tela.carro(last, trips, System.currentTimeMillis(), erro, Tela.Acoes(::refresh, ::verNoMapa, ::irAteOCarro, ::sair)))
            scroll.post { scroll.scrollTo(0, y) }
        }
    }

    /** Entrar: o endereço vale como for colado; depois do login, uma leitura do banco confirma o endereço. */
    private fun entrar(u: String, k: String, email: String, senha: String) {
        val url = Firebase.resolveUrl(u)
        if (url == null || k.isBlank() || email.isBlank() || senha.isBlank()) {
            setupStatus = "Falta o endereço do banco, a chave, o e-mail ou a senha."
            render()
            return
        }
        Conta.save(this, url, k.replace(Regex("\\s+"), ""), email.trim())
        setupStatus = "Entrando..."
        render()
        val app = applicationContext
        io.execute {
            val r = try {
                val f = Conta.client(app) ?: throw Firebase.Erro("falta o endereço do banco ou a chave")
                f.signIn(email, senha)
                try {
                    val (e, t) = Conta.fetch(app)
                    last = e
                    trips = t
                } catch (x: Firebase.Erro) {
                    // o login deu certo, o banco não: sai do login para corrigir o endereço
                    f.signOut()
                    throw x
                }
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
                    startExtras()
                    CarroWidget.updateAll(app)
                    main.removeCallbacks(tick)
                    main.post(tick)
                }
            }
        }
    }

    /** Busca o carro no Firebase (estado e viagens), avisa o que for novo e atualiza o widget. */
    private fun refresh() {
        if (!Conta.connected(this) || loading) return
        loading = true
        val app = applicationContext
        io.execute {
            var got: Pair<EstadoCarro?, List<EstadoCarro.Viagem>>? = null
            var problem: String? = null
            try {
                got = Conta.fetch(app)
                got.first?.let { Avisos.notify(app, it) }
            } catch (e: Firebase.Erro) {
                problem = e.motivo
            } catch (e: Exception) {
                problem = "sem internet"
            }
            main.post {
                loading = false
                got?.let { (e, t) ->
                    if (e != null) last = e
                    trips = t
                }
                erro = problem
                // o login venceu: volta para a tela de entrar
                if (!Conta.connected(app)) setupStatus = problem?.let { "Entre de novo: $it." }
                render()
                CarroWidget.updateAll(app)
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

    /** Leva até o carro: pelo Waze, se tiver; senão, pelo mapa do celular (a pé). */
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
        Conta.signOut(this)
        Avisos.cancel(this)
        last = null
        trips = emptyList()
        erro = null
        setupStatus = null
        main.removeCallbacks(tick)
        render()
        CarroWidget.updateAll(applicationContext)
    }

    companion object {
        private const val EVERY_MS = 20_000L
    }
}
