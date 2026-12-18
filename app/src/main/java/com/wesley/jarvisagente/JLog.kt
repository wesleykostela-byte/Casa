package com.wesley.jarvisagente

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Registro (log) do app num arquivo interno. A chave da API nunca é gravada:
 * qualquer coisa parecida com "sk-ant-..." é trocada por [CHAVE].
 */
object JLog {
    private var file: File? = null
    private val fmt = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale("pt", "BR"))
    private const val MAX_BYTES = 400_000L
    private val keyRegex = "sk-ant-[A-Za-z0-9_\\-]+".toRegex()

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "jarvis-log.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            e("CRASH", "Falha não tratada na thread ${t.name}", e)
            prev?.uncaughtException(t, e)
        }
    }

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
        val f = file ?: return
        try {
            if (f.exists() && f.length() > MAX_BYTES) {
                val keep = f.readText().takeLast((MAX_BYTES / 2).toInt())
                f.writeText("…(log antigo cortado)\n$keep")
            }
            val clean = keyRegex.replace(msg, "[CHAVE]")
            f.appendText("${fmt.format(Date())} $level/$tag: $clean\n")
        } catch (_: Exception) { }
        android.util.Log.println(if (level == "E") android.util.Log.ERROR else android.util.Log.INFO, "Jarvis/$tag", msg.take(3000))
    }

    /** Texto para enviar: cabeçalho do aparelho + o final do log. */
    @Synchronized
    fun export(ctx: Context, maxChars: Int = 60_000): String {
        val prefs = Prefs(ctx)
        val pkg = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "?" }
        val header = buildString {
            append("=== Log Jarvis Agente ===\n")
            append("App: v").append(pkg).append('\n')
            append("Aparelho: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" | Android ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Modelo configurado: ").append(prefs.model).append('\n')
            val k = prefs.apiKey
            append("Chave: ").append(if (k.isBlank()) "NÃO configurada" else
                "configurada (${k.length} caracteres, começa com \"${k.take(7)}\", espaços/quebras: ${k.any { it.isWhitespace() }})").append('\n')
            append("Agente ativo: ").append(AgentService.instance != null).append('\n')
            append("Gerado em: ").append(fmt.format(Date())).append("\n\n")
        }
        val body = try { file?.takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }
        return keyRegex.replace(header + body.takeLast(maxChars).ifEmpty { "(log vazio)" }, "[CHAVE]")
    }

    @Synchronized
    fun clear() { try { file?.writeText("") } catch (_: Exception) { } }
}
