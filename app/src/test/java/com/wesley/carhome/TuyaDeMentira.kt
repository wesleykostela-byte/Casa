package com.wesley.carhome

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Um módulo de portão de mentira na Tuya (HTTP na própria máquina): cada MUDANÇA do gate1 é um pulso, como no da Garen. */
internal class TuyaDeMentira : java.io.Closeable {
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    val url = "http://127.0.0.1:${server.localPort}"
    @Volatile var gate1 = true
    @Volatile var pulses = 0
    /** Todos os pedidos que chegaram (menos o do token). */
    @Volatile var requests = 0
    /** Quantas leituras do estado ainda vão falhar. */
    @Volatile var failReads = 0
    /** A Tuya recusa tudo (menos o token) com este código e esta mensagem. */
    @Volatile var refuse: Pair<Int, String>? = null
    /** O comando chega ao portão, mas a resposta da Tuya é um erro dela. */
    @Volatile var failAfterIssue = false

    init {
        Thread({
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { break }
                try { s.use { answer(it) } } catch (e: Exception) { }
            }
        }, "tuya-teste").apply { isDaemon = true }.start()
    }

    private fun ok(result: String) = "{\"success\":true,\"t\":${System.currentTimeMillis()},\"result\":$result}"
    private fun no(code: Int, msg: String) = "{\"success\":false,\"code\":$code,\"msg\":\"$msg\"}"

    private fun answer(s: Socket) {
        s.soTimeout = 5_000
        val inp = s.getInputStream()
        fun line(): String {
            val sb = StringBuilder()
            while (true) {
                val c = inp.read()
                if (c < 0 || c == '\n'.code) break
                if (c != '\r'.code) sb.append(c.toChar())
            }
            return sb.toString()
        }
        val path = line().split(' ').getOrElse(1) { "" }.substringBefore('?')
        var size = 0
        while (true) {
            val h = line()
            if (h.isEmpty()) break
            if (h.startsWith("content-length:", ignoreCase = true)) size = h.substringAfter(':').trim().toInt()
        }
        val body = ByteArray(size).also { b -> var n = 0; while (n < size) { val r = inp.read(b, n, size - n); if (r < 0) break; n += r } }
        if (!path.startsWith("/v1.0/token")) requests++
        val no = refuse
        val text = when {
            path.startsWith("/v1.0/token") -> ok("{\"access_token\":\"token-de-mentira\",\"expire_time\":7200}")
            no != null -> no(no.first, no.second)
            path.endsWith("/functions") -> ok("{\"functions\":[]}")
            path.endsWith("/model") -> ok(JSONObject().put("model", MODEL).toString())
            path.endsWith("/shadow/properties") ->
                if (failReads > 0) { failReads--; no(500, "system error") }
                else ok("{\"properties\":[{\"code\":\"gate1\",\"value\":$gate1,\"time\":1},{\"code\":\"gate1_fca\",\"value\":true,\"time\":1},{\"code\":\"gate1_fcf\",\"value\":false,\"time\":1}]}")
            path.endsWith("/issue") -> {
                val v = JSONObject(JSONObject(String(body)).getString("properties")).getBoolean("gate1")
                if (v != gate1) { gate1 = v; pulses++ }
                if (failAfterIssue) no(500, "system error") else ok("{}")
            }
            else -> ok("{\"category\":\"ckmkzq\",\"online\":true,\"name\":\"portao de mentira\"}")
        }.toByteArray()
        s.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${text.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(text)
            flush()
        }
    }

    override fun close() = server.close()

    private companion object {
        val MODEL = JSONObject().put(
            "services",
            JSONArray().put(
                JSONObject().put(
                    "properties",
                    JSONArray().apply {
                        for ((code, access) in listOf("gate1" to "rw", "gate1_fca" to "ro", "gate1_fcf" to "ro")) {
                            put(JSONObject().put("code", code).put("abilityId", 1).put("accessMode", access).put("typeSpec", JSONObject().put("type", "bool")))
                        }
                    },
                ),
            ),
        ).toString()
    }
}
