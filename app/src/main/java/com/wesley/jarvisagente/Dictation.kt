package com.wesley.jarvisagente

/**
 * Modo ditado (Kotlin puro, testável fora do Android): transforma a fala em texto com pontuação
 * e reconhece os comandos de edição que valem enquanto o ditado está ligado.
 */
object Dictation {

    sealed class Edit {
        object Exit : Edit()                 // "fim do ditado", "para de ditar"
        object Send : Edit()                 // "envia", "manda" (envia e sai)
        object DeleteWord : Edit()           // "apaga a última palavra"
        object DeleteSentence : Edit()       // "apaga a última frase"
        object DeleteAll : Edit()            // "apaga tudo"
        object Undo : Edit()                 // "desfaz"
    }

    private fun n(s: String) = CommandParser.norm(s)

    fun edit(spoken: String): Edit? {
        val t = n(spoken).replace(Regex("""^jarvis\s+|\s+jarvis$"""), "").trim()
        return when {
            Regex("""^(?:fim\s+d[oe]\s+ditado|(?:para|pare|parar|encerra|encerrar|termina|terminar|sai|sair|desliga)\s+(?:de\s+ditar|o\s+ditado|do\s+ditado|ditado|do\s+modo\s+(?:de\s+)?ditado)|terminei(?:\s+de\s+ditar)?|para|pare|chega)$""").matches(t) -> Edit.Exit
            Regex("""^(?:envia|enviar|envie|manda|mandar|mande|pode\s+(?:enviar|mandar))(?:\s+(?:a\s+mensagem|isso|agora|ja))?$""").matches(t) -> Edit.Send
            Regex("""^(?:apaga|apague|apagar|deleta|tira|remove)\s+(?:a\s+)?ultima\s+palavra$""").matches(t) -> Edit.DeleteWord
            Regex("""^(?:apaga|apague|apagar|deleta|tira|remove)\s+(?:a\s+)?ultima\s+(?:frase|linha)$""").matches(t) -> Edit.DeleteSentence
            Regex("""^(?:apaga|apague|apagar|limpa|limpar)\s+(?:tudo|o\s+texto(?:\s+todo)?|todo\s+o\s+texto)$""").matches(t) -> Edit.DeleteAll
            Regex("""^(?:desfaz|desfazer|desfaca)(?:\s+isso)?$""").matches(t) -> Edit.Undo
            else -> null
        }
    }

    /** Palavras de pontuação faladas → símbolos. Mais longas primeiro. */
    private val PUNCT = listOf(
        "ponto de interrogacao" to "?", "ponto de exclamacao" to "!", "ponto e virgula" to ";", "dois pontos" to ":",
        "ponto final" to ".", "nova linha" to "\n", "proxima linha" to "\n", "pula linha" to "\n", "pular linha" to "\n",
        "novo paragrafo" to "\n\n", "paragrafo" to "\n\n", "interrogacao" to "?", "exclamacao" to "!",
        "virgula" to ",", "abre aspas" to "\u201C", "fecha aspas" to "\u201D", "abre parenteses" to "(", "fecha parenteses" to ")",
        "reticencias" to "…", "travessao" to " —"
    )

    /**
     * "oi tudo bem vírgula você vem hoje interrogação" → "oi tudo bem, você vem hoje?"
     * "ponto" sozinho só vira "." no fim da fala ou antes de "nova linha"/"parágrafo" (para não estragar "ponto de ônibus").
     */
    fun transform(spoken: String): String {
        val raw = spoken.trim()
        if (raw.isEmpty()) return ""
        val words = raw.split(Regex("""\s+"""))
        val normW = words.map { n(it) }
        val out = StringBuilder()
        var i = 0
        loop@ while (i < words.size) {
            for ((k, sym) in PUNCT) {
                val kw = k.split(' ')
                if (i + kw.size <= words.size && (0 until kw.size).all { normW[i + it] == kw[it] }) {
                    appendSym(out, sym); i += kw.size; continue@loop
                }
            }
            if (normW[i] == "ponto" && (i == words.size - 1 || normW.getOrNull(i + 1) in setOf("nova", "novo", "paragrafo", "proxima", "pula"))) {
                appendSym(out, "."); i++; continue
            }
            if (out.isNotEmpty() && !out.last().isWhitespace() && out.last() !in "(\u201C") out.append(' ')
            out.append(words[i]); i++
        }
        return out.toString()
    }

    private fun appendSym(out: StringBuilder, sym: String) {
        if (sym.startsWith("\n")) { while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1); out.append(sym); return }
        if (sym == "(" || sym == "\u201C") { if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' '); out.append(sym); return }
        while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
        out.append(sym)
    }

    /**
     * Junta o trecho novo ao texto que já está no campo, na posição do cursor: cuida do espaço e da maiúscula.
     * Devolve (texto novo inteiro, posição do cursor depois do trecho).
     */
    fun insert(current: String, selStart: Int, selEnd: Int, piece: String): Pair<String, Int> {
        // cursor desconhecido (-1): escreve no fim
        val a = if (selStart < 0) current.length else selStart.coerceIn(0, current.length)
        val b = if (selStart < 0 || selEnd < 0) a else selEnd.coerceIn(a, current.length)
        val before = current.substring(0, a)
        val after = current.substring(b)
        var p = piece
        if (p.isEmpty()) return current to a
        val prevChar = before.trimEnd(' ').lastOrNull()
        val sentenceStart = prevChar == null || prevChar in ".!?\n…"
        if (sentenceStart) p = p.replaceFirstChar { it.uppercaseChar() }
        val needSpace = before.isNotEmpty() && !before.last().isWhitespace() && p.first() !in ",.;:!?…)\u201D\n"
        val glued = (if (needSpace) " " else "") + p
        val afterSpace = if (after.isNotEmpty() && !after.first().isWhitespace() && after.first() !in ",.;:!?…)" && !glued.last().isWhitespace()) " " else ""
        val text = before + glued + afterSpace + after
        // maiúscula depois de pontuação dentro do trecho
        val fixed = capitalizeSentences(text, before.length, before.length + glued.length)
        return fixed to (before.length + glued.length)
    }

    private fun capitalizeSentences(text: String, from: Int, to: Int): String {
        val sb = StringBuilder(text)
        var cap = false
        for (k in from until to.coerceAtMost(sb.length)) {
            val ch = sb[k]
            if (ch in ".!?\n") { cap = true; continue }
            if (cap && ch.isLetter()) { sb.setCharAt(k, ch.uppercaseChar()); cap = false } else if (!ch.isWhitespace() && ch != '\u201C' && ch != '(') cap = false
        }
        return sb.toString()
    }

    /** Remove a última palavra (com a pontuação colada). */
    fun deleteLastWord(text: String): String {
        val t = text.trimEnd()
        val i = t.indexOfLast { it.isWhitespace() }
        return if (i < 0) "" else t.substring(0, i + 1).trimEnd() + (if (t.substring(0, i + 1).trimEnd().isEmpty()) "" else " ")
    }

    /** Remove a última frase (até o ponto/linha anterior). */
    fun deleteLastSentence(text: String): String {
        val t = text.trimEnd().trimEnd('.', '!', '?', '…')
        val i = t.indexOfLast { it in ".!?\n…" }
        return if (i < 0) "" else t.substring(0, i + 1) + (if (t[i] == '\n') "" else " ")
    }
}
