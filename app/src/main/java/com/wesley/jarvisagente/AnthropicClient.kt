package com.wesley.jarvisagente

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cliente mínimo da Messages API (sem bibliotecas), separado do agente para poder ser testado fora do Android
 * (só usa java.net + org.json):
 *  - conexão reaproveitada: lê a resposta até o fim e fecha o fluxo SEM disconnect() (no Android o HttpURLConnection
 *    é o OkHttp embutido, HTTP/1.1, que devolve o socket ao pool); disconnect() só em erro ou cancelamento;
 *  - pré-aquecimento (prewarm): GET /v1/models?limit=1 (não gasta tokens) abre o TLS enquanto o usuário fala;
 *  - leitor SSE completo (event:/data: em várias linhas, comentários, CRLF, ping, tipos novos ignorados);
 *  - erros classificados: Transient (pode repetir), Rejected (400 por recurso não aceito), ApiError (definitivo),
 *    Broken (fluxo caiu depois do HTTP 200), Cancelled.
 * Docs: https://platform.claude.com/docs/en/build-with-claude/streaming e https://platform.claude.com/docs/en/api/errors
 */
class AnthropicClient(private val apiKey: () -> String) {

    /** Erro definitivo, com texto pronto para o usuário. */
    class ApiError(msg: String) : Exception(msg)

    /**
     * Falha passageira (429 com retry-after curto, 5xx, 529, rede antes da resposta): pode repetir a MESMA chamada.
     * net = nem chegou a falar com a API (sem rede, servidor mudo): insistir muito só deixa o usuário esperando.
     */
    class Transient(msg: String, val waitMs: Long, val net: Boolean = false) : Exception(msg)

    /** HTTP 400 que cita um recurso que o modelo não aceita ("thinking", "ttl"): repetir sem ele. */
    class Rejected(val feature: String, msg: String) : Exception(msg)

    /** O fluxo SSE caiu depois do HTTP 200 (rede, fim sem message_stop). */
    class Broken(msg: String) : Exception(msg)

    class Cancelled : Exception("cancelado")

    /** Cancelamento de UMA execução: um cancel() antigo não afeta a próxima, e a próxima não "descancela" a antiga. */
    class Token {
        private val flag = AtomicBoolean(false)
        @Volatile var conn: HttpURLConnection? = null
        val cancelled: Boolean get() = flag.get()
        fun cancel() {
            flag.set(true)
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** Tempos de uma chamada, para o log (é o que dá para medir no aparelho). */
    class Timing {
        var connectMs = -1L
        var headersMs = -1L
        var firstEventMs = -1L
        var http = 0
        var requestId: String? = null
    }

    @Volatile private var lastNetAt = 0L
    private val warming = AtomicBoolean(false)
    private val warmExec = Executors.newCachedThreadPool { r -> Thread(r, "jarvis-aquece").apply { isDaemon = true } }

    private fun open(path: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("x-api-key", apiKey())
            setRequestProperty("anthropic-version", VERSION)
        }

    // ---------------------------------------------------------------- pré-aquecimento

    /**
     * Abre 1 ou 2 conexões TLS com a API em segundo plano (o HttpURLConnection do Android é HTTP/1.1: a triagem em paralelo
     * precisa de um segundo socket). Não faz nada se houve tráfego há menos de [FRESH_MS] (o socket ainda deve estar no pool).
     * Não bloqueia; pode ser chamado a cada frase parcial.
     */
    fun prewarm(connections: Int) {
        val key = apiKey()
        if (key.isBlank()) return
        if (System.currentTimeMillis() - lastNetAt < FRESH_MS) return
        if (!warming.compareAndSet(false, true)) return
        val n = connections.coerceIn(1, 2)
        val left = AtomicInteger(n)
        repeat(n) {
            warmExec.execute {
                try { warmOne() } finally { if (left.decrementAndGet() == 0) warming.set(false) }
            }
        }
    }

    private fun warmOne() {
        val t0 = System.currentTimeMillis()
        var c: HttpURLConnection? = null
        try {
            c = open("/v1/models?limit=1", 8000)
            c.requestMethod = "GET"
            val code = c.responseCode
            // Ler até o fim e fechar devolve o socket ao pool (sem disconnect).
            (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() }
            lastNetAt = System.currentTimeMillis()
            JLog.i("API", "conexão pré-aquecida: HTTP $code em ${System.currentTimeMillis() - t0}ms")
        } catch (e: Exception) {
            try { c?.disconnect() } catch (_: Exception) {}
            JLog.i("API", "pré-aquecimento falhou: ${e.javaClass.simpleName}")
        }
    }

    // ---------------------------------------------------------------- chamadas

    /**
     * POST /v1/messages com "stream": true. Entrega os dados de cada evento SSE a [onEvent] (que devolve false para parar).
     * Lança Transient, Rejected, ApiError, Broken ou Cancelled; exceções lançadas por [onEvent] passam adiante.
     */
    fun stream(body: String, token: Token, readTimeoutMs: Int, timing: Timing, onEvent: (String) -> Boolean) {
        if (token.cancelled) throw Cancelled()
        val t0 = System.currentTimeMillis()
        val conn = try { open("/v1/messages", readTimeoutMs) } catch (e: IOException) {
            throw Transient("sem conexão (${e.javaClass.simpleName})", 0, net = true)
        }
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("content-type", "application/json")
        conn.setRequestProperty("accept", "text/event-stream")
        // Sem gzip na resposta: cada evento SSE sai do decodificador assim que chega (o fluxo é pequeno).
        conn.setRequestProperty("accept-encoding", "identity")
        token.conn = conn
        if (token.cancelled) { try { conn.disconnect() } catch (_: Exception) {}; throw Cancelled() }
        var clean = false
        try {
            try {
                conn.connect()
                timing.connectMs = System.currentTimeMillis() - t0
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                timing.http = conn.responseCode
            } catch (e: IOException) {
                if (token.cancelled) throw Cancelled()
                throw Transient("falha de rede antes da resposta (${e.javaClass.simpleName})", 0, net = true)
            }
            timing.headersMs = System.currentTimeMillis() - t0
            timing.requestId = conn.getHeaderField("request-id")
            lastNetAt = System.currentTimeMillis()
            if (timing.http !in 200..299) {
                val text = try { conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText).orEmpty() } catch (_: IOException) { "" }
                clean = true
                throw classify(timing.http, text, conn.getHeaderField("x-should-retry"), conn.getHeaderField("retry-after"), timing.requestId)
            }
            val end = try {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { rd ->
                    SseReader(rd).read({ token.cancelled }) { _, data ->
                        if (timing.firstEventMs < 0) timing.firstEventMs = System.currentTimeMillis() - t0
                        onEvent(data)
                    }
                }
            } catch (e: IOException) {
                if (token.cancelled) throw Cancelled()
                throw Broken("o fluxo caiu (${e.javaClass.simpleName})")
            }
            lastNetAt = System.currentTimeMillis()
            if (end == SseReader.End.CANCELLED || token.cancelled) throw Cancelled()
            // EOF ou parada pedida: o close() do use{} já descartou o resto (OkHttp: até 100 ms) e liberou o socket.
            clean = true
        } finally {
            if (token.conn === conn) token.conn = null
            if (!clean) try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /** POST /v1/messages sem streaming (triagem). */
    fun post(body: String, readTimeoutMs: Int): JSONObject {
        val conn = try { open("/v1/messages", readTimeoutMs) } catch (e: IOException) {
            throw Transient("sem conexão (${e.javaClass.simpleName})", 0)
        }
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("content-type", "application/json")
        var clean = false
        try {
            val code = try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (e: IOException) { throw Transient("falha de rede (${e.javaClass.simpleName})", 0) }
            lastNetAt = System.currentTimeMillis()
            val text = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText).orEmpty()
            } catch (e: IOException) { throw Transient("falha de rede (${e.javaClass.simpleName})", 0) }
            clean = true
            if (code !in 200..299) throw classify(code, text, conn.getHeaderField("x-should-retry"), conn.getHeaderField("retry-after"), conn.getHeaderField("request-id"))
            return JSONObject(text)
        } finally {
            if (!clean) try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    companion object {
        /** Endereço da API. Só a versão de teste (debug, no emulador) troca, para falar com o Claude de mentira. */
        @Volatile internal var base = "https://api.anthropic.com"

        const val VERSION = "2023-06-01"
        /** Tráfego mais recente que isso: o socket deve estar no pool; não pré-aquece de novo. */
        const val FRESH_MS = 20_000L

        /**
         * Classifica uma resposta de erro HTTP (https://platform.claude.com/docs/en/api/errors): segue x-should-retry e
         * retry-after; 429 sem retry-after (teto de gasto) não é repetido.
         */
        fun classify(code: Int, text: String, shouldRetry: String?, retryAfter: String?, requestId: String?): Exception {
            val err = try { JSONObject(text).optJSONObject("error") } catch (_: Exception) { null }
            val type = err?.optString("type").orEmpty()
            val msg = err?.optString("message").orEmpty().ifBlank { text.take(200) }
            JLog.e("API", "HTTP $code ($type) request-id=$requestId: ${msg.take(300)}")
            val low = msg.lowercase()
            val after = retryAfter?.trim()?.toDoubleOrNull()
            if (shouldRetry == "false") return ApiError(friendly(code, low, msg))
            return when {
                code == 400 && "thinking" in low -> Rejected("thinking", msg)
                code == 400 && "ttl" in low -> Rejected("ttl", msg)
                code == 429 -> if (after != null && after <= 8.0) Transient("limite da API (429)", (after * 1000).toLong().coerceAtLeast(300))
                               else ApiError(friendly(code, low, msg))
                code == 408 || code == 409 || code >= 500 || shouldRetry == "true" -> Transient("API indisponível ($code $type)", 0)
                else -> ApiError(friendly(code, low, msg))
            }
        }

        fun friendly(code: Int, low: String, msg: String): String = when {
            code == 401 -> "Chave da API inválida. Confira no app Jarvis Agente."
            code == 403 -> "A chave da API não tem permissão para isso. Confira no console da Anthropic."
            code == 404 -> "Modelo não encontrado. Ajuste o nome do modelo no app."
            "credit" in low || "spend" in low || "billing" in low -> "Os créditos ou o limite de gasto da API acabaram. Confira no console da Anthropic."
            code == 413 -> "O pedido ficou grande demais para a API."
            code == 429 -> "Limite da API atingido. Tente de novo em instantes."
            code == 529 || code >= 500 -> "A API está sobrecarregada agora. Tente de novo."
            else -> "Erro da API ($code): ${msg.take(120)}"
        }
    }
}

/**
 * Leitor de Server-Sent Events: junta as linhas "data:" até a linha em branco (ou até um novo "event:"), ignora
 * comentários (":") e campos desconhecidos. BufferedReader.readLine já aceita \n, \r\n e linhas que chegam em pedaços.
 */
class SseReader(private val rd: BufferedReader) {
    enum class End { EOF, STOPPED, CANCELLED }

    fun read(cancelled: () -> Boolean, onEvent: (String?, String) -> Boolean): End {
        var name: String? = null
        val data = StringBuilder()
        var has = false
        while (true) {
            if (cancelled()) return End.CANCELLED
            val line = rd.readLine() ?: break
            if (line.isEmpty()) {
                if (has && !onEvent(name, data.toString())) return End.STOPPED
                name = null; data.setLength(0); has = false
                continue
            }
            if (line[0] == ':') continue
            val i = line.indexOf(':')
            val field = if (i < 0) line else line.substring(0, i)
            var v = if (i < 0) "" else line.substring(i + 1)
            if (v.startsWith(" ")) v = v.substring(1)
            when (field) {
                "event" -> {
                    // Servidor que não mandou a linha em branco: entrega o evento anterior antes de começar outro.
                    if (has) {
                        if (!onEvent(name, data.toString())) return End.STOPPED
                        data.setLength(0); has = false
                    }
                    name = v
                }
                "data" -> { if (has) data.append('\n'); data.append(v); has = true }
            }
        }
        if (has && !cancelled() && !onEvent(name, data.toString())) return End.STOPPED
        return if (cancelled()) End.CANCELLED else End.EOF
    }
}

/**
 * Monta a resposta a partir dos eventos da Messages API. Chama [onBlock] quando cada bloco fecha (content_block_stop),
 * com complete=false para tool_use cujo JSON não fecha (resposta cortada por max_tokens) e para thinking sem assinatura.
 * Puro (só org.json).
 */
class StreamAssembler(private val onBlock: (index: Int, block: JSONObject, complete: Boolean) -> Unit) {
    private val blocks = TreeMap<Int, JSONObject>()
    private val json = HashMap<Int, StringBuilder>()
    private val text = HashMap<Int, StringBuilder>()
    private val think = HashMap<Int, StringBuilder>()
    private val closed = HashSet<Int>()
    private val incomplete = HashSet<Int>()

    var started = false; private set
    var finished = false; private set
    var stopReason: String? = null; private set
    var stopDetails: JSONObject? = null; private set
    var errorType: String? = null; private set
    var errorMessage: String? = null; private set
    var inputTokens = 0; private set
    var outputTokens = 0; private set
    var cacheRead = 0; private set
    var cacheWrite = 0; private set
    var thinkingBlocks = 0; private set
    var badEvents = 0; private set

    /** @return false = parar de ler (fim da mensagem ou erro). */
    fun onEvent(data: String): Boolean {
        val ev = try { JSONObject(data) } catch (_: Exception) { badEvents++; return true }
        when (ev.optString("type")) {
            "message_start" -> {
                started = true
                ev.optJSONObject("message")?.optJSONObject("usage")?.let { usage(it) }
            }
            "content_block_start" -> {
                val idx = ev.optInt("index", -1)
                val cb = ev.optJSONObject("content_block")
                if (idx < 0 || cb == null) { badEvents++; return true }
                val b = JSONObject(cb.toString())
                blocks[idx] = b
                when (b.optString("type")) {
                    "tool_use", "server_tool_use" -> json[idx] = StringBuilder()
                    "text" -> text[idx] = StringBuilder(b.optString("text"))
                    "thinking" -> think[idx] = StringBuilder(b.optString("thinking"))
                }
            }
            "content_block_delta" -> {
                val idx = ev.optInt("index", -1)
                val d = ev.optJSONObject("delta") ?: return true
                val b = blocks[idx] ?: run { badEvents++; return true }
                when (d.optString("type")) {
                    "text_delta" -> text.getOrPut(idx) { StringBuilder() }.append(d.optString("text"))
                    "input_json_delta" -> json.getOrPut(idx) { StringBuilder() }.append(d.optString("partial_json"))
                    "thinking_delta" -> think.getOrPut(idx) { StringBuilder() }.append(d.optString("thinking"))
                    "signature_delta" -> b.put("signature", d.optString("signature"))
                }
            }
            "content_block_stop" -> {
                val idx = ev.optInt("index", -1)
                val b = blocks[idx] ?: return true
                if (!closed.add(idx)) return true
                val ok = close(idx, b)
                if (!ok) incomplete.add(idx)
                onBlock(idx, b, ok)
            }
            "message_delta" -> {
                ev.optJSONObject("delta")?.let { d ->
                    (d.opt("stop_reason") as? String)?.let { stopReason = it }
                    d.optJSONObject("stop_details")?.let { stopDetails = it }
                }
                ev.optJSONObject("usage")?.let { usage(it) }
            }
            "message_stop" -> { finished = true; return false }
            "error" -> {
                val e = ev.optJSONObject("error")
                errorType = e?.optString("type")?.ifBlank { null } ?: "error"
                errorMessage = e?.optString("message")?.ifBlank { null } ?: "erro no streaming"
                return false
            }
            // "ping" e tipos novos: ignorados (a doc pede tolerância a eventos desconhecidos).
        }
        return true
    }

    private fun usage(u: JSONObject) {
        // message_delta traz contagens CUMULATIVAS: fica com o maior valor visto.
        inputTokens = maxOf(inputTokens, u.optInt("input_tokens", 0))
        outputTokens = maxOf(outputTokens, u.optInt("output_tokens", 0))
        cacheRead = maxOf(cacheRead, u.optInt("cache_read_input_tokens", 0))
        cacheWrite = maxOf(cacheWrite, u.optInt("cache_creation_input_tokens", 0))
    }

    private fun close(idx: Int, b: JSONObject): Boolean = when (b.optString("type")) {
        "text" -> { b.put("text", text[idx]?.toString().orEmpty()); true }
        "thinking" -> {
            thinkingBlocks++
            b.put("thinking", think[idx]?.toString().orEmpty())
            b.optString("signature").isNotEmpty()
        }
        "redacted_thinking" -> { thinkingBlocks++; true }
        "tool_use", "server_tool_use" -> {
            val raw = json[idx]?.toString().orEmpty().trim()
            val input = if (raw.isEmpty()) JSONObject() else try { JSONObject(raw) } catch (_: Exception) { null }
            b.put("input", input ?: JSONObject())
            input != null
        }
        else -> true
    }

    /**
     * Conteúdo da resposta para o histórico: só blocos completos (texto parcial é aproveitado; texto vazio sai porque a API
     * recusa; thinking sem assinatura e tool_use que não fechou saem). Os tool_use incompletos que FECHARAM ficam (com
     * entrada {}) para receberem um tool_result de erro — o modelo entende que a chamada foi cortada.
     */
    fun content(): JSONArray {
        val arr = JSONArray()
        for ((idx, b) in blocks) {
            val isClosed = idx in closed
            when (b.optString("type")) {
                "text" -> {
                    val s = if (isClosed) b.optString("text") else text[idx]?.toString().orEmpty()
                    if (s.isNotBlank()) arr.put(b.put("text", s))
                }
                "thinking" -> if (isClosed && idx !in incomplete) arr.put(b)
                else -> if (isClosed) arr.put(b)
            }
        }
        return arr
    }

    fun toolUses(): List<JSONObject> {
        val c = content()
        return (0 until c.length()).map { c.getJSONObject(it) }.filter { it.optString("type") == "tool_use" }
    }
}
