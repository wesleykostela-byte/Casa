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
    /** v106 (auditoria CEL-12): a tela está na frente (a atualização de 20 s só roda assim). */
    private var resumed = false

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
        resumed = true
        if (Conta.connected(this)) {
            main.removeCallbacks(tick)
            main.post(tick)
        }
        // os avisos sobre o celular (avisos desligados, bateria restrita) podem ter mudado nas configurações
        render()
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        // v106 (auditoria CEL-12): para a atualização antes de fechar o executor (antes a próxima derrubava o app)
        main.removeCallbacks(tick)
        io.shutdownNow()
        super.onDestroy()
    }

    /**
     * v106 (auditoria CEL-06 e CEL-15): o que impede os avisos de chegar com o app fechado: os avisos desligados neste
     * celular, ou a economia de bateria segurando a olhada de 15 em 15 minutos (a Samsung segura bastante).
     */
    private fun cartoes(): List<Tela.Cartao> {
        val out = ArrayList<Tela.Cartao>()
        val nm = getSystemService(android.app.NotificationManager::class.java)
        if (nm != null && !nm.areNotificationsEnabled()) {
            out += Tela.Cartao("Os avisos do King estão desligados neste celular: janela aberta e pneu baixo não vão aparecer.", "Ligar os avisos") {
                open(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }
        // v106 (auditoria SEG-06): as regras do banco abertas deixam qualquer pessoa ler o carro
        if (Conta.regrasAbertas(this)) {
            out += Tela.Cartao(
                "As regras do banco do Firebase estão abertas: qualquer pessoa com o endereço consegue ler o carro. Copie as regras e cole no Firebase, em Realtime Database > Regras, e publique.",
                "Copiar as regras",
            ) {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Regras do banco", EstadoCarro.REGRAS))
                Toast.makeText(this, "Regras copiadas. Cole no Firebase, em Realtime Database > Regras.", Toast.LENGTH_LONG).show()
            }
        }
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            out += Tela.Cartao(
                "Com a economia de bateria, o celular pode demorar horas para olhar o carro com o app fechado. Libere o Jarvis Celular para os avisos chegarem na hora.",
                "Liberar a bateria",
            ) {
                val ask = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                if (ask.resolveActivity(packageManager) != null) open(ask)
                else open(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        return out
    }

    /** Mostra a tela certa (entrar ou o carro), sem perder a rolagem. */
    /** v117: quando a tela foi montada por último (para refazer as horas relativas uma vez por minuto). */
    private var renderedAt = 0L

    private fun render() {
        renderedAt = System.currentTimeMillis()
        val y = scroll.scrollY
        scroll.removeAllViews()
        if (!Conta.connected(this)) {
            scroll.addView(tela.setup(setupStatus, ::entrar, Triple(Conta.url(this), Conta.key(this), Conta.email(this))))
        } else {
            scroll.addView(tela.carro(last, trips, System.currentTimeMillis(), erro, Tela.Acoes(::refresh, ::verNoMapa, ::irAteOCarro, ::sair), loading, cartoes()))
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
            // v117 (segunda auditoria, CEL2-08): o login deu certo, mas a primeira leitura falhou pela rede: entra mesmo
            // assim, com o aviso na tela do carro, os avisos agendados e a atualização de 20 s (antes ficava sem nada disso)
            var readProblem: String? = null
            val r = try {
                val f = Conta.client(app) ?: throw Firebase.Erro("falta o endereço do banco ou a chave")
                f.signIn(email, senha)
                try {
                    val (e, t) = Conta.fetch(app)
                    last = e
                    trips = t
                    Conta.conferirRegras(app)
                } catch (x: Firebase.Erro) {
                    if (x.motivo.startsWith("sem internet")) {
                        readProblem = x.motivo
                    } else {
                        // o login deu certo, o banco não: sai do login para corrigir o endereço
                        f.signOut()
                        throw x
                    }
                } catch (x: Exception) {
                    readProblem = "sem internet agora"
                }
                null
            } catch (e: Firebase.Erro) {
                e.motivo
            } catch (e: Exception) {
                "sem internet agora"
            }
            main.post {
                setupStatus = r?.let { "Não entrou: $it." }
                if (r == null && readProblem != null) erro = "sem internet"
                render()
                if (r == null) {
                    startExtras()
                    CarroWidget.updateAll(app)
                    main.removeCallbacks(tick)
                    // v106: só com a tela na frente (se você saiu durante o login, começa no onResume)
                    if (resumed) main.post(tick)
                }
            }
        }
    }

    /** Busca o carro no Firebase (estado e viagens), avisa o que for novo e atualiza o widget. */
    private fun refresh() {
        if (!Conta.connected(this) || loading || io.isShutdown) return
        loading = true
        // v106 (auditoria CEL-10): o botão mostra "Atualizando..." enquanto lê; v117 (auditoria CEL2-07): só o botão muda
        if (tela.botaoAtualizar != null) tela.atualizando(true) else render()
        val app = applicationContext
        if (io.isShutdown) return
        io.execute {
            var got: Pair<EstadoCarro?, List<EstadoCarro.Viagem>>? = null
            var problem: String? = null
            try {
                got = Conta.fetch(app)
                got.first?.let { Avisos.notify(app, it) }
                Conta.conferirRegrasDeVezEmQuando(app)
            } catch (e: Firebase.Erro) {
                problem = e.motivo
            } catch (e: Exception) {
                problem = "sem internet"
            }
            main.post {
                loading = false
                val before = Triple(last, trips, erro)
                got?.let { (e, t) ->
                    if (e != null) last = e
                    trips = t
                }
                erro = problem
                // o login venceu: volta para a tela de entrar
                if (!Conta.connected(app)) setupStatus = problem?.let { "Entre de novo: $it." }
                // v117 (auditoria CEL2-07): nada mudou: só o botão volta (a tela não é montada de novo); as horas relativas
                // ("lido há 3 min") são refeitas uma vez por minuto
                val same = before == Triple(last, trips, erro) && System.currentTimeMillis() - renderedAt < 60_000L
                if (Conta.connected(app) && same && tela.botaoAtualizar != null) tela.atualizando(false) else render()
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
