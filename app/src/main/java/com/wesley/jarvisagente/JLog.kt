package com.wesley.jarvisagente

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Registro (log) do app num arquivo interno.
 * [A6b] Nada de segredo é gravado, nem no arquivo nem no logcat: chaves da Anthropic (sk-ant-…), do Google (AIza…, AQ.…),
 * parâmetros ?key=/access_token= de URLs (ex.: o WebSocket do Gemini), cabeçalhos x-api-key/authorization, os valores
 * exatos das chaves salvas (knownSecret) e números de cartão. Texto ditado, nomes de contato e conteúdo da tela
 * entram só como tamanho — isso é feito em quem chama (Guard.logHeard/logCmd/logTool).
 * Log parado há mais de 7 dias é apagado; a cópia usada no "Compartilhar log" é apagada na próxima abertura.
 */
object JLog {
    private var file: File? = null
    private val fmt = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale("pt", "BR"))
    private const val MAX_BYTES = 400_000L
    /** Log parado há mais que isso é apagado ao iniciar (não fica conversa antiga guardada para sempre). */
    private const val MAX_IDLE_MS = 7L * 24 * 3600 * 1000
    private val secrets = CopyOnWriteArraySet<String>()

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.filesDir, "jarvis-log.txt")
        try { if (f.exists() && System.currentTimeMillis() - f.lastModified() > MAX_IDLE_MS) f.writeText("") } catch (_: Exception) { }
        // Cópia usada pelo "Compartilhar log": não deixa sobrando de um envio anterior.
        try { File(ctx.cacheDir, LogProvider.SHARE_FILE).delete() } catch (_: Exception) { }
        file = f
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            e("CRASH", "Falha não tratada na thread ${t.name}", e)
            prev?.uncaughtException(t, e)
        }
    }

    /** O Prefs avisa quais são as chaves salvas, para apagá-las do log mesmo que não tenham o formato esperado. */
    fun knownSecret(value: String) { if (value.length >= 8) secrets.add(value) }

    fun clean(msg: String): String = Guard.redact(msg, secrets)

    @Synchronized
    fun i(tag: String, msg: String) = write("I", tag, msg)

    @Synchronized
    fun e(tag: String, msg: String, err: Throwable? = null) {
        val full = if (err != null) {
            val sw = StringWriter(); err.printStackTrace(PrintWriter(sw))
            msg + "\n" + sw.toString().lines().take(25).joinToString("\n")
        } else msg
        write("E", tag, full)
    }

    private fun write(level: String, tag: String, msg: String) {
        val clean = try { clean(msg) } catch (_: Exception) { "(linha de log descartada)" }
        val f = file
        if (f != null) try {
            if (f.exists() && f.length() > MAX_BYTES) {
                val keep = f.readText().takeLast((MAX_BYTES / 2).toInt())
                f.writeText("…(log antigo cortado)\n$keep")
            }
            f.appendText("${fmt.format(Date())} $level/$tag: $clean\n")
        } catch (_: Exception) { }
        // [A6b] O logcat recebe a MESMA versão limpa (antes ia o texto cru).
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "Jarvis/$tag", clean.take(3000))
    }

    /** Texto para enviar: cabeçalho do aparelho + o final do log. */
    @Synchronized
    fun export(ctx: Context, maxChars: Int = 60_000): String {
        val prefs = Prefs(ctx)
        val pkg = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "?" }
        val apiKey = try { prefs.apiKey } catch (_: Exception) { "" }
        val gemKey = try { prefs.geminiKey } catch (_: Exception) { "" }
        knownSecret(apiKey); knownSecret(gemKey)
        // Só o estado da chave (nunca pedaços dela).
        fun keyInfo(k: String, vararg prefixes: String) = if (k.isBlank()) "NÃO configurada" else
            "configurada (${k.length} caracteres, formato esperado: ${if (prefixes.any(k::startsWith)) "sim" else "NÃO"}, espaços/quebras: ${k.any { it.isWhitespace() }})"
        val header = buildString {
            append("=== Log Jarvis Agente ===\n")
            append("App: v").append(pkg).append('\n')
            append("Aparelho: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Modelo configurado: ").append(prefs.model).append('\n')
            append("Chave Anthropic: ").append(keyInfo(apiKey, "sk-ant-")).append('\n')
            append("Voz: ").append(prefs.voiceMode).append(" | chave Gemini: ").append(keyInfo(gemKey, "AIza", "AQ.")).append('\n')
            append("Agente ativo: ").append(AgentService.instance != null).append('\n')
            append("Gerado em: ").append(fmt.format(Date())).append("\n\n")
        }
        val body = try { file?.takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }
        return clean(header + body.takeLast(maxChars).ifEmpty { "(log vazio)" })
    }

    @Synchronized
    fun clear() { try { file?.writeText("") } catch (_: Exception) { } }
}
