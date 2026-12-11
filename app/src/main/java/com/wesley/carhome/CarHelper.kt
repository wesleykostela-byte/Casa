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
    private val LOGGED = setOf("janelas", "ar", "portamalas", "catalogo")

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

    /** Atende os pedidos, um por conexão, até o servidor ser fechado. (Os testes usam isto direto.) */
    internal fun serve(server: ServerSocket, token: String, version: Long, bus: CarBus, car: Handler, exitOnQuit: Boolean = true) {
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
            try {
                s.soTimeout = 10_000
                val line = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
                val parts = line?.trim()?.split(Regex("\\s+")).orEmpty()
                val out: JSONObject = when {
                    parts.isEmpty() || parts[0] != token -> JSONObject().put("ok", false).put("erro", "senha")
                    parts.getOrNull(1) == "ping" -> JSONObject().put("ok", true).put("uid", android.os.Process.myUid())
                    parts.getOrNull(1) == "sair" -> {
                        quit = true
                        JSONObject().put("ok", true)
                    }
                    else -> onCarThread(car) { bus.handle(parts.drop(1)) }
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
                try { s.close() } catch (e: Throwable) { }
            }
            if (quit) {
                log("saindo a pedido do app")
                if (exitOnQuit) System.exit(0) else return
            }
        }
    }

    /** Roda na linha do carro e espera a resposta (no máximo 25 s). */
    private fun onCarThread(car: Handler, work: () -> JSONObject): JSONObject {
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
            return JSONObject().put("ok", false).put("erro", "demorou")
        }
        return result.get()
    }

    private fun log(msg: String) {
        val time = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
        println("$time $msg")
        System.out.flush()
    }
}
