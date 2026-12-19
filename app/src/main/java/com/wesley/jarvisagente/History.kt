package com.wesley.jarvisagente

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Histórico dos últimos comandos (fica só no aparelho, arquivo privado do app).
 * Guarda o que foi ouvido, por onde foi resolvido (aparelho, Claude, atalho), o resultado e o tempo.
 * Texto ditado nunca entra aqui.
 */
object History {
    private const val MAX = 50
    private const val FILE = "historico.jsonl"
    private val lock = Any()

    class Entry(val at: Long, val heard: String, val route: String, val result: String, val ms: Long)

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    fun add(ctx: Context, heard: String, route: String, result: String, ms: Long) {
        if (heard.isBlank()) return
        val o = JSONObject().put("t", System.currentTimeMillis()).put("h", heard.take(120))
            .put("r", route).put("x", result.take(120)).put("ms", ms)
        synchronized(lock) {
            try {
                val f = file(ctx)
                val old = if (f.exists()) f.readLines().takeLast(MAX - 1) else emptyList()
                f.writeText((old + o.toString()).joinToString("\n") + "\n")
            } catch (_: Exception) {}
        }
    }

    fun entries(ctx: Context): List<Entry> = synchronized(lock) {
        try {
            val f = file(ctx)
            if (!f.exists()) return emptyList()
            f.readLines().mapNotNull { l ->
                try {
                    val o = JSONObject(l)
                    Entry(o.getLong("t"), o.getString("h"), o.optString("r"), o.optString("x"), o.optLong("ms"))
                } catch (_: Exception) { null }
            }.reversed()
        } catch (_: Exception) { emptyList() }
    }

    private fun routeName(r: String) = when (r) {
        "local" -> "no aparelho"
        "claude" -> "pelo Claude"
        "atalho" -> "por atalho"
        "sequencia" -> "no aparelho, em sequência"
        else -> r
    }

    /** Linhas prontas para mostrar no app (mais recentes primeiro). */
    fun lines(ctx: Context): List<String> {
        val fmt = SimpleDateFormat("dd/MM HH:mm", Locale.forLanguageTag("pt-BR"))
        return entries(ctx).map { e ->
            val res = e.result.ifBlank { "feito" }
            "${fmt.format(Date(e.at))} · “${e.heard}” → $res (${routeName(e.route)}, ${e.ms} ms)"
        }
    }

    /** Resumo curto para falar ("o que você fez?"). */
    fun speakable(ctx: Context, n: Int = 3): String {
        val list = entries(ctx).take(n)
        if (list.isEmpty()) return "Ainda não fiz nada nesta lista."
        return "Os últimos: " + list.mapIndexed { i, e -> "${i + 1}, ${e.heard}" }.joinToString("; ") + "."
    }

    fun clear(ctx: Context) = synchronized(lock) { try { file(ctx).delete() } catch (_: Exception) {}; Unit }
}
