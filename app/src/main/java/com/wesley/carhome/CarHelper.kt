package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * O ajudante do carro: um processo pequeno que o app abre pelo ADB da própria central, como o
 * usuário "shell" (o mesmo das ferramentas de desenvolvedor). O serviço do carro aceita esse
 * usuário e recusa os apps comuns; por isso janelas, ar e dados do carro passam por aqui.
 *
 * Ele só escuta dentro da central (127.0.0.1), só atende quem manda a senha que o app gerou e só
 * faz o que o app pede ([CarBus.handle]). Termina quando a central desliga, quando o app pede
 * ("sair") ou quando o app abre um novo (atualização). Roda assim ([CarLink.start]):
 *
 *   CLASSPATH=<apk> app_process /system/bin --nice-name=jarvis_carro com.wesley.carhome.CarHelper <porta> <senha> <versão>
 */
object CarHelper {
    private val LOGGED = setOf("janelas", "ar", "portamalas", "catalogo", "acc_catalogo")

    /**
     * v106 (auditoria EST-02): o prazo do app no fim do pedido; vencido, o pedido não é executado.
     * v117 (segunda auditoria, EST2-04): pelo relógio desde que a central ligou ("@prazo_mono=<ms>"), o mesmo no app e no
     * ajudante; era o relógio de parede, que pula nesta central (voltou uma hora em 12/12).
     */
    const val DEADLINE = "@prazo_mono="

    /** O relógio do prazo (desde que a central ligou). */
    fun now(): Long = android.os.SystemClock.elapsedRealtime()

    /** Tira o prazo do pedido; devolve as partes sem ele e o prazo (0 = sem prazo). */
    internal fun splitDeadline(parts: List<String>): Pair<List<String>, Long> {
        val d = parts.lastOrNull()?.takeIf { it.startsWith(DEADLINE) } ?: return parts to 0L
        return parts.dropLast(1) to (d.removePrefix(DEADLINE).toLongOrNull() ?: 0L)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull() ?: CarLink.PORT
        val token = args.getOrNull(1).orEmpty()
        val version = args.getOrNull(2)?.toLongOrNull() ?: 0L
        log("abrindo: porta $port, versão $version, usuário ${android.os.Process.myUid()}")
        if (token.length < 16) {
            log("sem senha: saindo")
            System.exit(2)
        }
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        val sys = try {
            systemContext()
        } catch (e: Throwable) {
            log("sem o contexto do sistema: ${CarBus.describe(e)}")
            System.exit(3)
            return
        }
        // as chamadas ao carro rodam todas numa linha só, com fila própria (algumas classes do carro pedem isso)
        val carThread = HandlerThread("carro").apply { start() }
        val car = Handler(carThread.looper)
        val bus = CarBus(CarContext(sys, "com.android.shell"))
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
            }
        } catch (e: Throwable) {
            log("porta $port ocupada: ${CarBus.describe(e)}")
            System.exit(4)
            return
        }
        Thread({ serve(server, token, version, bus, car) }, "pedidos").apply { isDaemon = true }.start()
        log("pronto")
        Looper.loop()
    }

    /** O contexto do sistema, emprestado para as classes do carro (o ajudante não é um app). */
    private fun systemContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        return try {
            val thread = at.getMethod("systemMain").invoke(null)
            at.getMethod("getSystemContext").invoke(thread) as Context
        } catch (e: Throwable) {
            log("systemMain falhou (${CarBus.describe(e)}); tentando de outro jeito")
            val ctor = at.getDeclaredConstructor().apply { isAccessible = true }
            val thread = ctor.newInstance()
            at.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            at.getDeclaredMethod("getSystemContext").apply { isAccessible = true }.invoke(thread) as Context
        }
    }

    /** Os dois sinais de luz alta (veja [FlashWatch]): lidos aqui, na linha do carro, a cada 120 ms enquanto o app espera. */
    @Volatile private var flashes: FlashDetector? = null

    /**
     * "farol_espera <ms> <visto>": segura a conexão até sair um sinal duplo de luz alta novo (ou o tempo acabar),
     * numa linha própria, para os outros pedidos continuarem sendo atendidos.
     */
    private fun answerFlashWait(s: Socket, parts: List<String>, version: Long, car: Handler, bus: CarBus) {
        val ms = parts.getOrNull(2)?.toLongOrNull()?.coerceIn(1_000L, 30_000L) ?: 25_000L
        val since = parts.getOrNull(3)?.toLongOrNull() ?: -1L
        val det = flashes ?: FlashDetector {
            onCarThread(car) { JSONObject().putOpt("v", bus.highBeamNow()) }.let { if (it.has("v")) it.optInt("v") else null }
        }.also { flashes = it }
        Thread({
            try {
                val (events, readable) = det.await(ms, since)
                val out = if (readable) JSONObject().put("ok", true).put("eventos", events)
                else JSONObject().put("ok", false).put("erro", "sem_farol").put("eventos", events)
                out.put("v", version)
                s.getOutputStream().write((out.toString() + "\n").toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
            } catch (e: Throwable) {
                log("farol_espera: ${CarBus.describe(e)}")
            } finally {
                try { s.close() } catch (e: Throwable) { }
            }
        }, "farol-espera").apply { isDaemon = true }.start()
    }

    /** v109 (auditoria EST-02): os pedidos que mexem no carro; rodam numa linha própria, um de cada vez. */
    private val COMMANDS = setOf("janelas", "ar", "portamalas")

    /** Atende os pedidos, um por conexão, até o servidor ser fechado. (Os testes usam isto direto.) */
    internal fun serve(server: ServerSocket, token: String, version: Long, bus: CarBus, car: Handler, exitOnQuit: Boolean = true) {
        // v109 (auditoria EST-02): cada chamada ao carro de um comando passa pela linha do carro, e o comando em si espera o
        // carro confirmar numa linha própria: as leituras (painel, vigia) seguem durante o comando
        bus.carThread = car
        val commands = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "comandos").apply { isDaemon = true } }
        while (!server.isClosed) {
            val s: Socket = try {
                server.accept()
            } catch (e: Throwable) {
                if (server.isClosed) return
                log("accept: ${CarBus.describe(e)}")
                Thread.sleep(200)
                continue
            }
            var quit = false
            var handedOff = false
            try {
                s.soTimeout = 10_000
                val line = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
                val (parts, deadline) = splitDeadline(line?.trim()?.split(Regex("\\s+")).orEmpty())
                if (parts.getOrNull(0) == token && parts.getOrNull(1) == "farol_espera") {
                    handedOff = true
                    answerFlashWait(s, parts, version, car, bus)
                    continue
                }
                val out: JSONObject = when {
                    parts.isEmpty() || parts[0] != token -> JSONObject().put("ok", false).put("erro", "senha")
                    parts.getOrNull(1) == "ping" -> JSONObject().put("ok", true).put("uid", android.os.Process.myUid())
                    parts.getOrNull(1) == "sair" -> {
                        quit = true
                        JSONObject().put("ok", true)
                    }
                    // o app já desistiu deste pedido (ficou na fila atrás de um comando demorado): não executa
                    deadline > 0L && now() > deadline -> {
                        log("${parts.getOrNull(1)}: o app já tinha desistido; não executei")
                        JSONObject().put("ok", false).put("erro", "vencido")
                    }
                    parts.getOrNull(1) in COMMANDS -> {
                        handedOff = true
                        runCommand(commands, s, parts, deadline, version, bus)
                        continue
                    }
                    else -> onCarThread(car, parts.getOrNull(1).orEmpty()) { bus.handle(parts.drop(1)) }
                }
                out.put("v", version)
                s.getOutputStream().write((out.toString() + "\n").toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                // as leituras de rotina (a cada poucos segundos) não entram no registro, só os comandos
                if (parts.getOrNull(0) == token && parts.getOrNull(1)?.let { it in LOGGED } == true) {
                    log("${parts.drop(1).joinToString(" ").take(60)} -> ok=${out.optBoolean("ok")} ${out.optString("erro")}")
                }
            } catch (e: Throwable) {
                log("pedido: ${CarBus.describe(e)}")
            } finally {
                if (!handedOff) try { s.close() } catch (e: Throwable) { }
            }
            if (quit) {
                log("saindo a pedido do app")
                if (exitOnQuit) System.exit(0) else return
            }
        }
    }

    /**
     * Roda na linha do carro e espera a resposta (no máximo 25 s). O que demorar mais de 2 s vai para o registro do
     * ajudante, com o nome do pedido ([label]): é o sinal de que a central está engasgando.
     */
    /**
     * v109 (auditoria EST-02): roda um comando na linha dos comandos (um de cada vez) e responde de lá. Confere o prazo de
     * novo na hora de começar: um comando que ficou na fila atrás de outro, e que o app já abandonou, não é executado.
     */
    private fun runCommand(
        commands: java.util.concurrent.ExecutorService, s: Socket, parts: List<String>, deadline: Long, version: Long, bus: CarBus,
    ) {
        val label = parts.getOrNull(1).orEmpty()
        try {
            commands.execute {
                try {
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val out = if (deadline > 0L && now() > deadline) {
                        log("$label: o app já tinha desistido; não executei")
                        JSONObject().put("ok", false).put("erro", "vencido")
                    } else {
                        try {
                            // v117 (segunda auditoria, EST2-01): o prazo vale em cada chamada ao carro do comando (antes só
                            // no começo: um comando longo seguia depois de o app desistir)
                            CarBus.commandDeadline.set(deadline)
                            bus.handle(parts.drop(1))
                        } catch (e: Throwable) {
                            JSONObject().put("ok", false).put("erro", "falha").put("problema", CarBus.describe(e))
                        } finally {
                            CarBus.commandDeadline.set(0L)
                        }
                    }
                    val ms = android.os.SystemClock.elapsedRealtime() - t0
                    if (ms > 2_000L) log("$label: o carro levou $ms ms")
                    out.put("v", version)
                    s.getOutputStream().write((out.toString() + "\n").toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                    if (label in LOGGED) log("${parts.drop(1).joinToString(" ").take(60)} -> ok=${out.optBoolean("ok")} ${out.optString("erro")}")
                } catch (e: Throwable) {
                    log("comando: ${CarBus.describe(e)}")
                } finally {
                    try { s.close() } catch (e: Throwable) { }
                }
            }
        } catch (e: Throwable) {
            log("comando não entrou na fila: ${CarBus.describe(e)}")
            try { s.close() } catch (x: Throwable) { }
        }
    }

    private fun onCarThread(car: Handler, label: String = "farol", work: () -> JSONObject): JSONObject {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val result = AtomicReference<JSONObject>()
        val done = CountDownLatch(1)
        car.post {
            try {
                result.set(work())
            } catch (e: Throwable) {
                result.set(JSONObject().put("ok", false).put("erro", "falha").put("problema", CarBus.describe(e)))
            } finally {
                done.countDown()
            }
        }
        if (!done.await(25, TimeUnit.SECONDS)) {
            log("$label: o carro não respondeu em 25 s")
            return JSONObject().put("ok", false).put("erro", "demorou")
        }
        val ms = android.os.SystemClock.elapsedRealtime() - t0
        if (ms > 2_000L) log("$label: o carro levou $ms ms")
        return result.get()
    }

    private fun log(msg: String) {
        val time = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
        println("$time $msg")
        System.out.flush()
    }
}
