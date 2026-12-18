package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Erro do carro, com a frase pronta para dizer ao usuário. */
class CarException(message: String) : Exception(message)

/**
 * A ligação do app com o carro. Manda os pedidos ao ajudante ([CarHelper]) e, se ele não estiver
 * rodando (a central acabou de ligar, o app foi atualizado), abre o ajudante pelo ADB da central.
 * Se nem assim der, tenta o carro de dentro do próprio app (o carro costuma recusar, mas as leituras
 * que passarem já ajudam). Tudo aqui bloqueia: chame fora da thread da tela.
 */
object CarLink {
    const val PORT = 47647
    const val NAME = "jarvis_carro"
    private const val LOG = "/data/local/tmp/jarvis-carro.log"

    /** A última leitura completa e a última rápida (do vigia). */
    @Volatile var full: CarState? = null
        private set
    @Volatile var quick: CarState? = null
        private set
    /** A última do painel ([CarLive], a cada meio segundo com a tela ou a janelinha aparecendo). */
    @Volatile var live: CarState? = null
        private set

    /** Para os testes: sem leitura nenhuma (como o app recém-aberto). */
    internal fun forgetReadings() {
        full = null
        quick = null
        live = null
    }

    /** Por onde a última resposta veio: "ajudante" ou "app". */
    @Volatile var route: String = ""
        private set
    @Volatile var lastError: String? = null
        private set

    private val startLock = Any()
    @Volatile private var startFails = 0
    @Volatile private var startFailAt = 0L
    @Volatile private var slow = 0
    @Volatile private var lastRestartAt = 0L
    /** Reaberturas seguidas sem nenhuma leitura boa no meio. */
    @Volatile private var restarts = 0

    /** Quando avisar: chamado (fora da tela) a cada leitura nova. */
    @Volatile var listener: ((CarState) -> Unit)? = null

    /**
     * v117 (segunda auditoria, EST2-01): o comando do ar espera o pior caso (ligar o ar e acertar duas zonas, com cada passo
     * confirmado, soma uns 14 s de espera pelo carro, mais a fila): 30 s; o resto, 20 s.
     */
    internal fun defaultTimeout(cmd: String): Int = if (cmd.trimStart().startsWith("ar ")) 30_000 else 20_000

    /**
     * Faz um pedido ao carro ("ler", "resumo", "janelas 0 fechar", "ar temp 22"...; ver [CarBus.handle])
     * e devolve a resposta. Lança [CarException] com a frase do problema.
     */
    fun request(ctx: Context, cmd: String, timeoutMs: Int = defaultTimeout(cmd)): JSONObject {
        val app = ctx.applicationContext
        val token = Config(app).carToken()
        val version = versionCode(app)
        // demorou duas vezes seguidas: em vez de esperar de novo, reabre o ajudante (se já puder; ver restartAllowed)
        // v118 (auditoria EST-02, que ficou pela metade): com um comando em andamento (o ar, as janelas), a demora é dele:
        // reabrir o ajudante no meio cortaria o comando
        val reopen = slow >= 2 && restartAllowed() && !commandRunning()
        if (!reopen) {
            val first = send(token, cmd, timeoutMs)
            noteVersion(first, version)
            if (good(first, version)) return remember(cmd, first!!, "ajudante")
        }
        var old: JSONObject? = null
        synchronized(startLock) {
            // outra linha pode ter acabado de abrir o ajudante
            if (!reopen) {
                val again = send(token, cmd, timeoutMs)
                noteVersion(again, version)
                if (good(again, version)) return remember(cmd, again!!, "ajudante")
                if (again != null && again.optString("erro") != "senha") old = again
            }
            // já reabriu e nenhuma leitura boa veio depois: espera o prazo antes de abrir outro (com a central toda
            // engasgada, abrir ajudante atrás de ajudante só pesaria mais)
            if (restarts > 0 && !restartAllowed()) {
                old?.let { return remember(cmd, it, "ajudante") }
                throw CarException("O carro não está respondendo. Tento de novo daqui a pouco.")
            }
            try {
                if (reopen || restarts > 0) noteRestart(if (reopen) "o carro demorou demais duas vezes seguidas" else "o ajudante não respondeu")
                start(app, token, version)
            } catch (e: Exception) {
                // o ajudante de antes (outra versão do app) ainda responde: melhor que nada
                old?.let { return remember(cmd, it, "ajudante") }
                return local(app, cmd, e)
            }
        }
        val r = send(token, cmd, timeoutMs) ?: throw CarException("O ajudante do carro abriu, mas não respondeu.")
        return remember(cmd, r, "ajudante")
    }

    /**
     * v106 (auditoria EST-02): o ajudante que está aberto é desta versão do app? Só então os pedidos levam o prazo
     * ("@prazo="): o ajudante de uma versão antiga (logo depois de atualizar) leria o prazo como mais uma palavra do
     * pedido (no "ar temp 22", os algarismos dele virariam as zonas do ar).
     */
    @Volatile private var sameVersion = false

    private fun noteVersion(r: JSONObject?, version: Long) {
        if (r != null && r.has("v")) sameVersion = r.optLong("v") == version
    }

    private fun good(r: JSONObject?, version: Long): Boolean =
        r != null && r.optString("erro") != "senha" && r.optLong("v") == version

    private fun remember(cmd: String, r: JSONObject, via: String): JSONObject {
        route = via
        // a espera do sinal de luz responde numa linha própria do ajudante, mesmo com o carro engasgado: não serve
        // para dizer que o carro voltou a responder (antes zerava a conta e o ajudante nunca era reaberto)
        if (!cmd.startsWith("farol_espera")) slow = if (r.optString("erro") == "demorou") slow + 1 else 0
        val word = cmd.substringBefore(' ')
        if (r.optBoolean("ok") && (word == "ler" || word == "resumo" || word == "painel")) {
            val s = CarState(r)
            // o carro voltou a responder: a próxima reabertura, se precisar, pode ser na hora
            if (s.hasData && via == "ajudante") restarts = 0
            // o motor no registro quando muda (modo EV/HEV, gira ou não): para conferir o EV no carro
            if (via == "ajudante") parte("motor no registro") { EngineLog.check(s, cmd == "ler") }
            when (word) {
                "ler" -> full = s
                "resumo" -> quick = s
                else -> live = s
            }
            parte("quem ouve o carro") { listener?.invoke(s) }
        }
        return r
    }

    /**
     * Fecha o ajudante e abre outro: o carro parou de responder (a central engasgou) e um processo novo volta a
     * falar com ele. Devolve se abriu; quando ainda não pode (ver [restartAllowed]), não faz nada.
     */
    fun restart(ctx: Context, why: String): Boolean {
        val app = ctx.applicationContext
        synchronized(startLock) {
            if (!restartAllowed()) return false
            noteRestart(why)
            return try {
                start(app, Config(app).carToken(), versionCode(app))
                true
            } catch (e: Exception) {
                false
            }
        }
    }

    /**
     * Pode reabrir o ajudante agora? A primeira vez, na hora. Se o carro continuar sem responder depois de reabrir,
     * espera 30 s, depois 2 minutos e depois 10 minutos entre uma tentativa e outra; uma leitura boa zera a conta.
     */
    private fun restartAllowed(): Boolean =
        lastRestartAt == 0L || SystemClock.elapsedRealtime() - lastRestartAt >= restartWaitMs(restarts)

    /** Quanto esperar desde a última reabertura, conforme quantas seguidas já foram sem nenhuma leitura boa. */
    internal fun restartWaitMs(restarts: Int): Long = when (restarts) {
        0 -> 0L
        1 -> 30_000L
        2 -> 2 * 60_000L
        else -> 10 * 60_000L
    }

    private fun noteRestart(why: String) {
        lastRestartAt = SystemClock.elapsedRealtime()
        restarts++
        Registro.w("carro", "reabrindo o ajudante do carro: $why")
    }

    /** Fecha o ajudante (ele volta sozinho no próximo pedido). */
    fun stop(ctx: Context) {
        try { send(Config(ctx.applicationContext).carToken(), "sair", 3000) } catch (e: Exception) { }
    }

    /** v106 (auditoria EST-02): os pedidos que mexem no carro (o CarLive não reabre o ajudante no meio deles). */
    private val COMMANDS = setOf("janelas", "ar", "portamalas")
    @Volatile private var commandUntil = 0L

    /** Um comando (ar, janelas, porta-malas) está em andamento agora? */
    fun commandRunning(): Boolean = android.os.SystemClock.elapsedRealtime() < commandUntil

    private fun send(token: String, cmd: String, timeoutMs: Int): JSONObject? {
        val isCommand = cmd.substringBefore(' ') in COMMANDS
        if (isCommand) commandUntil = android.os.SystemClock.elapsedRealtime() + timeoutMs
        try {
            return sendNow(token, cmd, timeoutMs)
        } finally {
            if (isCommand) commandUntil = 0L
        }
    }

    private fun sendNow(token: String, cmd: String, timeoutMs: Int): JSONObject? {
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", PORT), 700)
        } catch (e: Exception) {
            try { s.close() } catch (x: Exception) { }
            return null
        }
        try {
            s.soTimeout = timeoutMs
            // v106 (auditoria EST-02): o prazo vai junto: se o ajudante só chegar ao pedido depois de o app desistir, ele não
            // executa (antes o ar ou a janela mudavam do nada, depois de o Jarvis dizer "o carro demorou demais")
            val ask = if (sameVersion) "$token $cmd ${CarHelper.DEADLINE}${CarHelper.now() + timeoutMs}" else "$token $cmd"
            s.getOutputStream().write("$ask\n".toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
            val line = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine() ?: return null
            return JSONObject(line)
        } catch (e: java.net.SocketTimeoutException) {
            // v85: só um prazo de verdade (vigia, comandos) conta como "o carro demorou"; um prazo curto de propósito (o
            // sinal de luz a cada 150 ms, o painel) não reabre o ajudante no meio da pergunta do portão
            if (countsAsSlow(timeoutMs)) slow++
            throw CarException("O carro demorou demais para responder.")
        } catch (e: Exception) {
            return null
        } finally {
            try { s.close() } catch (x: Exception) { }
        }
    }

    /**
     * Abre o ajudante pelo ADB da central: fecha o que estiver rodando e abre um novo com a senha
     * e a versão deste app. Depois de falhar, espera 1 minuto (10 depois de três falhas) para tentar de novo.
     */
    private fun start(app: Context, token: String, version: Long) {
        if (startFails > 0) {
            val wait = if (startFails >= 3) 10 * 60_000L else 60_000L
            if (SystemClock.elapsedRealtime() - startFailAt < wait) {
                throw CarException(lastError ?: "O ajudante do carro não abriu.")
            }
        }
        try {
            if (!LocalAdb.isOpen()) {
                throw CarException("O ADB da central está desligado (porta 5555); sem ele o Jarvis não fala com o carro.")
            }
            // o de antes pode estar travado e nem responder: o pkill logo abaixo fecha do mesmo jeito
            try { send(token, "sair", 2000) } catch (e: Exception) { }
            val apk = app.applicationInfo.sourceDir
            LocalAdb.run(app, 40) { adb ->
                // o nome do processo é jarvis_carro; se a central não aceitar o nome, acha pela classe
                adb.shell("pkill $NAME; pkill -f 'carhome[.]CarHelper'; echo ok")
                adb.shell(
                    "sleep 1; CLASSPATH=$apk nohup app_process /system/bin --nice-name=$NAME " +
                        "com.wesley.carhome.CarHelper $PORT $token $version </dev/null >$LOG 2>&1 &"
                )
            }
            val until = SystemClock.elapsedRealtime() + 15_000
            while (SystemClock.elapsedRealtime() < until) {
                Thread.sleep(500)
                val p = try { send(token, "ping", 3000) } catch (e: CarException) { null }
                if (p != null && p.optBoolean("ok") && p.optLong("v") == version) {
                    sameVersion = true
                    startFails = 0
                    slow = 0
                    lastError = null
                    Registro.i("carro", "ajudante aberto (usuário ${p.optInt("uid")})")
                    return
                }
            }
            val tail = helperLog(app).lines().filter { it.isNotBlank() }.takeLast(6).joinToString(" | ")
            throw CarException("O ajudante do carro não abriu." + if (tail.isNotBlank()) " Registro dele: $tail" else "")
        } catch (e: Exception) {
            startFails++
            startFailAt = SystemClock.elapsedRealtime()
            lastError = e.message ?: e.toString()
            Registro.w("carro", "ajudante não abriu: $lastError")
            throw if (e is CarException) e else CarException(lastError!!)
        }
    }

    /** As últimas linhas do registro do ajudante (pelo ADB). */
    fun helperLog(ctx: Context): String = try {
        LocalAdb.run(ctx.applicationContext, 20) { it.shell("tail -n 40 $LOG 2>&1").allOutput }
    } catch (e: Throwable) {
        "não consegui ler: ${e.message}"
    }

    // ---------- sem ajudante: de dentro do app ----------

    private var localThread: HandlerThread? = null
    private var localBus: CarBus? = null

    private fun local(app: Context, cmd: String, why: Exception): JSONObject {
        val thread = synchronized(this) {
            localThread ?: HandlerThread("carro-app").also { it.start(); localThread = it }
        }
        val result = AtomicReference<JSONObject>()
        val done = CountDownLatch(1)
        Handler(thread.looper).post {
            try {
                val bus = localBus ?: CarBus(CarContext(app)).also { localBus = it }
                result.set(bus.handle(cmd.trim().split(Regex("\\s+"))))
            } catch (e: Throwable) {
                result.set(JSONObject().put("ok", false).put("erro", "falha").put("problema", CarBus.describe(e)))
            } finally {
                done.countDown()
            }
        }
        if (!done.await(25, TimeUnit.SECONDS)) throw CarException("O carro demorou demais para responder.")
        val r = result.get().put("sem_ajudante", why.message ?: "")
        return remember(cmd, r, "app")
    }

    /** Prazo a partir do qual uma demora conta para reabrir o ajudante (v85). */
    const val SLOW_TIMEOUT_MS = 5_000

    /** Uma resposta que não veio dentro de [timeoutMs] conta como "o carro demorou"? Só com prazos de 5 s ou mais (v85). */
    internal fun countsAsSlow(timeoutMs: Int): Boolean = timeoutMs >= SLOW_TIMEOUT_MS

    /** A versão do app: não muda com o processo aberto (atualizar fecha o app), então é lida uma vez só (v85). */
    @Volatile private var cachedVersion = 0L

    private fun versionCode(ctx: Context): Long {
        cachedVersion.takeIf { it > 0L }?.let { return it }
        return try {
            PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)).also { cachedVersion = it }
        } catch (e: Exception) {
            0L
        }
    }
}
