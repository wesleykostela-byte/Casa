package com.wesley.jarvisagente

import java.text.Normalizer
import java.util.Locale

/**
 * Comandos que o aparelho resolve sozinho (sem chamar modelo, em milissegundos).
 * Este arquivo é Kotlin puro (sem Android) para poder ser testado fora do aparelho.
 */
sealed class Cmd {
    data class Global(val action: String) : Cmd()          // back, home, recents, notifications, close_shade, quick_settings, lock, screenshot, split, power, prev_app, close_all
    data class Scroll(val dir: String, val toEnd: Boolean = false) : Cmd()
    data class ScrollTo(val target: String, val up: Boolean) : Cmd()
    data class Next(val forward: Boolean, val kind: String) : Cmd()   // kind: auto | photo | track | video
    data class Media(val action: String) : Cmd()           // play_pause, play, pause, next, previous
    data class Volume(val mode: String, val value: Int = -1) : Cmd()  // up, down, set, max, min, mute, unmute
    data class Ringer(val mode: String) : Cmd()            // silent, vibrate, normal
    data class Brightness(val mode: String, val value: Int = -1) : Cmd() // up, down, set, max, min, auto
    data class Rotation(val on: Boolean) : Cmd()
    data class Torch(val on: Boolean) : Cmd()
    data class Toggle(val what: String, val on: Boolean) : Cmd()  // wifi, bluetooth, nfc, airplane, location, data, saver, dnd, dark
    data class Info(val kind: String) : Cmd()              // time, date, battery, storage, network, android, app
    data class Calc(val expr: String, val value: Double) : Cmd()
    data class Alarm(val hour: Int, val minute: Int, val label: String?) : Cmd()
    data class Timer(val seconds: Int, val label: String) : Cmd()
    object ShowAlarms : Cmd()
    data class OpenApp(val name: String) : Cmd()
    data class OpenUrl(val url: String) : Cmd()
    data class Navigate(val dest: String) : Cmd()
    data class MapSearch(val q: String) : Cmd()
    data class WebSearch(val q: String, val engine: String) : Cmd()   // google, youtube, spotify, smart
    data class Settings(val key: String) : Cmd()
    data class Tap(val target: String, val long: Boolean = false) : Cmd()
    data class Highlight(val target: String) : Cmd()
    data class Type(val text: String, val submit: Boolean, val append: Boolean) : Cmd()
    data class Field(val action: String) : Cmd()           // paste, select_all, clear, enter, send
    data class Call(val who: String) : Cmd()
    data class Message(val who: String, val text: String) : Cmd()
    data class Phone(val action: String) : Cmd()           // answer, end
    data class Camera(val selfie: Boolean, val shoot: Boolean) : Cmd()
    data class Zoom(val zoomIn: Boolean) : Cmd()
    object Again : Cmd()
    // --- v1.0.12 ---
    /** Rótulos numerados sobre os itens tocáveis ("numbers"), grade numerada ("grid") ou esconder ("hide"). */
    data class Marks(val mode: String) : Cmd()
    /** Um número falado: escolhe o item/quadro com esse rótulo. explicit = disse "número 7"/"item 7". */
    data class Number(val n: Int, val explicit: Boolean, val long: Boolean = false) : Cmd()
    /** Atalhos do usuário: "quando eu disser X, faz Y" / "esquece o atalho X" / "quais são meus atalhos". */
    data class MacroSet(val trigger: String, val body: String) : Cmd()
    data class MacroDel(val trigger: String) : Cmd()
    object MacroList : Cmd()
    /** Repete um comando simples n vezes ("volta duas vezes", "desce desce desce"). */
    data class Repeat(val cmd: Cmd, val times: Int) : Cmd()
    /** "mais", "mais um pouco", "continua": repete a última rolagem/ajuste; "continua" sem contexto = play. */
    data class More(val word: String) : Cmd()
    object Undo : Cmd()
    object Help : Cmd()
    object History : Cmd()
    data class Dictation(val on: Boolean) : Cmd()
    /** Apelidos: "salva o apelido esposa para o contato Maria Souza". kind: contato | app | "" */
    data class AliasSet(val nick: String, val target: String, val kind: String) : Cmd()
    data class AliasDel(val nick: String) : Cmd()
}

object CommandParser {

    // ---------------- normalização ----------------

    /** Minúsculas, sem acentos, pontuação vira espaço. Cada caractere vira UM caractere (mesmo tamanho do original). */
    fun soft(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            val lc = c.lowercaseChar()
            val base = if (lc.code < 128) lc
            else Normalizer.normalize(lc.toString(), Normalizer.Form.NFD).firstOrNull() ?: lc
            sb.append(if (base.isLetterOrDigit() || base == '%') base else ' ')
        }
        return sb.toString()
    }

    /** Normalização compacta (espaços únicos). */
    fun norm(s: String): String = soft(s).replace(Regex("""\s+"""), " ").trim()

    private val LEAD1 = setOf("jarvis", "ei", "oi", "ok", "ola", "entao", "agora", "ai", "bom", "beleza", "e", "hey", "alo", "pode", "voce", "consegue")
    private val LEAD2 = setOf("por favor", "fala jarvis", "ok jarvis", "ei jarvis", "da pra", "tem como", "sera que")
    private val ME_NEXT = setOf("mostra", "mostre", "mostrar", "diz", "diga", "fala", "fale", "abre", "abra", "passa", "coloca", "bota", "poe", "da")
    private val TRAIL1 = setOf("jarvis", "ai", "agora", "rapidinho", "ja", "la", "aqui", "ali", "porfavor")
    private val TRAIL2 = setOf("por favor", "pra mim", "para mim", "pra gente", "para gente", "ai agora", "agora ai", "por gentileza")
    private val POLITE_TAIL = Regex("""(?:\s+jarvis)+\s*$""", RegexOption.IGNORE_CASE)

    /** Trecho útil da frase (sem "jarvis", "por favor", "aí"...), em texto original e em texto normalizado, com os mesmos índices. */
    private class Core(val raw: String, val s: String, val start: Int, val full: String)

    private fun core(input: String): Core? {
        val r = input.trim().trimEnd('.', '!', '?', ',', ';', ':').trim()
        if (r.isEmpty()) return null
        val s = soft(r)
        val toks = Regex("""\S+""").findAll(s).map { it.range }.toList()
        if (toks.isEmpty()) return null
        fun w(k: Int) = s.substring(toks[k].first, toks[k].last + 1)
        var i = 0
        var j = toks.size - 1
        while (i <= j) {
            if (w(i) in LEAD1) { i++; continue }
            if (i + 1 <= j && (w(i) + " " + w(i + 1)) in LEAD2) { i += 2; continue }
            if (i + 1 <= j && w(i) == "me" && w(i + 1) in ME_NEXT) { i++; continue }
            break
        }
        while (j >= i) {
            if (w(j) in TRAIL1) { j--; continue }
            if (j - 1 >= i && (w(j - 1) + " " + w(j)) in TRAIL2) { j -= 2; continue }
            break
        }
        if (i > j) return null
        val a = toks[i].first
        val b = toks[j].last + 1
        return Core(r.substring(a, b), s.substring(a, b), a, r)
    }

    /** Resultado de um casamento: pega os grupos no texto ORIGINAL (com acentos e maiúsculas). */
    private class M(val c: Core, val m: MatchResult) {
        fun g(i: Int): String {
            val gr = m.groups[i] ?: return ""
            return c.raw.substring(gr.range.first, gr.range.last + 1).trim()
        }
        fun s(i: Int): String = m.groups[i]?.value?.trim() ?: ""
        fun has(i: Int): Boolean = m.groups[i] != null && m.groups[i]!!.value.isNotBlank()
        /** Grupo estendido até o fim da frase original (não corta "agora", "aí" de textos a digitar). */
        fun gTail(i: Int): String {
            val gr = m.groups[i] ?: return ""
            val from = c.start + gr.range.first
            return c.full.substring(from).replace(POLITE_TAIL, "").trim().trim('"', '“', '”', '\'')
        }
    }

    private const val F = """(?:\s+(?:ai|la|aqui|ali|pra mim|para mim|agora|por favor|rapidinho|ja|pra gente|para gente|entao))*"""
    private const val ART = """(?:\s+(?:o|a|os|as|um|uma))?"""

    // ---------------- respostas sim/não (para confirmações pendentes) ----------------

    private val YES = Regex("""^(?:sim|pode|claro|confirmo|confirma|confirmado|isso|ok|okay|beleza|blz|manda|envia|positivo|correto|exato|bora|yes|faz|faca|liga|com certeza)(?:\s+(?:sim|pode|por favor|jarvis|ai|agora|mandar|manda|enviar|envia|ligar|liga|fazer|faz|isso|mesmo|claro|ir|vai|certeza|ja|confirmo|ok|pode))*$""")
    private val NO = Regex("""^(?:nao|cancela|cancelar|deixa|esquece|negativo|nem|para|pare)(?:\s+\S+){0,4}$""")

    /** true = sim, false = não, null = outra coisa. */
    fun answer(input: String): Boolean? {
        val s = norm(input)
        if (s.isEmpty()) return null
        if (YES.matches(s)) return true
        if (NO.matches(s)) return false
        return null
    }

    // ---------------- números ----------------

    private val NUMW = mapOf(
        "zero" to 0, "um" to 1, "uma" to 1, "dois" to 2, "duas" to 2, "tres" to 3, "quatro" to 4, "cinco" to 5, "seis" to 6,
        "sete" to 7, "oito" to 8, "nove" to 9, "dez" to 10, "onze" to 11, "doze" to 12, "treze" to 13, "quatorze" to 14,
        "catorze" to 14, "quinze" to 15, "dezesseis" to 16, "dezasseis" to 16, "dezessete" to 17, "dezoito" to 18,
        "dezenove" to 19, "vinte" to 20, "trinta" to 30, "quarenta" to 40, "cinquenta" to 50, "sessenta" to 60,
        "setenta" to 70, "oitenta" to 80, "noventa" to 90, "cem" to 100, "cento" to 100, "duzentos" to 200,
        "duzentas" to 200, "trezentos" to 300, "trezentas" to 300, "quatrocentos" to 400, "quinhentos" to 500,
        "seiscentos" to 600, "setecentos" to 700, "oitocentos" to 800, "novecentos" to 900
    )

    private fun isNumWord(t: String) = t in NUMW || t == "mil" || t == "milhao" || t == "milhoes"
    fun isNumberWord(t: String) = t.isNotEmpty() && (t.all(Char::isDigit) || isNumWord(t) || t == "e")

    /** "vinte e cinco" → 25, "1 mil" → 1000, "45" → 45. */
    fun wordsToNumber(tokens: List<String>): Double? {
        if (tokens.isEmpty()) return null
        if (tokens.size == 1) tokens[0].replace(',', '.').toDoubleOrNull()?.let { return it }
        var total = 0.0
        var cur = 0.0
        var any = false
        for ((k, t) in tokens.withIndex()) {
            if (t == "e" && k > 0 && k < tokens.size - 1) continue
            val d = t.replace(',', '.').toDoubleOrNull()
            when {
                d != null -> { cur += d; any = true }
                t == "mil" -> { total += (if (cur == 0.0) 1.0 else cur) * 1000; cur = 0.0; any = true }
                t == "milhao" || t == "milhoes" -> { total += (if (cur == 0.0) 1.0 else cur) * 1_000_000; cur = 0.0; any = true }
                NUMW.containsKey(t) -> { cur += NUMW[t]!!; any = true }
                else -> return null
            }
        }
        return if (any) total + cur else null
    }

    fun parseNumber(text: String): Int? {
        val toks = norm(text).split(' ').filter { it.isNotBlank() && it != "%" && it != "por" && it != "cento" }
        return wordsToNumber(toks)?.toInt()
    }

    // ---------------- horário e duração ----------------

    /** "7", "7 30", "7h30", "sete e meia", "meio dia", "10 da noite" → (h, m) */
    fun parseTime(textSoft: String): Pair<Int, Int>? {
        var t = " " + textSoft.replace(Regex("""(\d)h(\d)"""), "$1 $2").replace(Regex("""(\d)h\b"""), "$1") + " "
        t = t.replace(" horas ", " ").replace(" hora ", " ").replace(" hs ", " ").replace(" min ", " ").replace(" minutos ", " ")
        var period = ""
        for (p in listOf("da manha", "da tarde", "da noite", "da madrugada")) if (t.contains(" $p ")) { period = p; t = t.replace(" $p ", " ") }
        t = t.trim().replace(Regex("""\s+"""), " ")
        if (t == "meio dia" || t == "meiodia") return 12 to 0
        if (t == "meia noite") return 0 to 0
        var h: Int
        var m = 0
        val parts = t.split(" e ", limit = 2)
        val hourTokens = parts[0].split(' ').filter { it.isNotBlank() }
        if (hourTokens.size == 2 && hourTokens.all { it.all(Char::isDigit) }) {
            h = hourTokens[0].toInt(); m = hourTokens[1].toInt()
        } else {
            h = wordsToNumber(hourTokens)?.toInt() ?: return null
        }
        if (parts.size == 2) {
            val mt = parts[1].trim()
            m = when (mt) {
                "meia" -> 30
                "quinze" -> 15
                else -> wordsToNumber(mt.split(' ').filter { it.isNotBlank() })?.toInt() ?: return null
            }
        }
        if ((period == "da tarde" || period == "da noite") && h < 12) h += 12
        else if (period == "da noite" && h == 12) h = 0
        else if (period == "da madrugada" && h == 12) h = 0
        if (h !in 0..23 || m !in 0..59) return null
        return h to m
    }

    /** "5 minutos", "um minuto e meio", "meia hora", "1 hora e 20 minutos", "30 segundos" → segundos */
    fun parseDuration(textSoft: String): Int? {
        var t = " " + textSoft.replace(Regex("""(\d)(h|min|s)\b"""), "$1 $2").replace(Regex("""\s+"""), " ").trim() + " "
        t = t.replace(" meia hora ", " 30 minutos ").replace(" uma hora e meia ", " 90 minutos ")
        var total = 0
        var any = false
        val re = Regex("""((?:\d+|[a-z]+)(?:\s+e\s+(?:\d+|[a-z]+))*)\s+(segundos?|seg|minutos?|min|horas?|h)(\s+e\s+meio|\s+e\s+meia)?""")
        val matches = re.findAll(t).toList()
        if (matches.isEmpty()) return null
        // tudo que não for casado tem de ser "e" ou vazio
        val leftover = re.replace(t, " ").replace(Regex("""\b(e|de|por|durante)\b"""), " ").trim()
        if (leftover.isNotEmpty()) return null
        for (mm in matches) {
            val n = wordsToNumber(mm.groupValues[1].split(' ').filter { it.isNotBlank() }) ?: return null
            val unit = mm.groupValues[2]
            val mult = when { unit.startsWith("seg") -> 1; unit.startsWith("min") -> 60; else -> 3600 }
            total += (n * mult).toInt()
            if (mm.groupValues[3].isNotBlank()) total += mult / 2
            any = true
        }
        return if (any && total > 0) total else null
    }

    // ---------------- calculadora ----------------

    private fun calcNorm(raw: String): String {
        var s = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "")
        s = s.replace("×", " * ").replace("÷", " / ")
        repeat(3) { s = s.replace(Regex("""(\d)\.(\d{3})(?!\d)"""), "$1$2") }
        s = s.replace(Regex("""(\d),(\d)"""), "$1.$2")
        s = s.replace("%", " % ").replace("+", " + ").replace("*", " * ").replace("/", " / ").replace("^", " ^ ")
            .replace("(", " ( ").replace(")", " ) ")
        s = s.replace(Regex("""(?<=\d)\s*-\s*(?=\d)"""), " - ")
        s = s.replace(Regex("""(?<=\d)\s*x\s*(?=\d)"""), " * ")
        s = s.replace(Regex("""[^a-z0-9.%+\-*/^() ]"""), " ")
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    private class CalcP(val t: List<String>) {
        var i = 0
        fun peek(k: Int = 0) = t.getOrNull(i + k)
        fun eat(vararg w: String): Boolean {
            for ((k, x) in w.withIndex()) if (peek(k) != x) return false
            i += w.size; return true
        }
        var ops = 0

        fun expr(): Double? {
            var v = term() ?: return null
            while (true) {
                val plus = eat("+") || eat("mais")
                val minus = !plus && (eat("-") || eat("menos"))
                if (!plus && !minus) break
                ops++
                val save = i
                val r = term() ?: return null
                // "200 mais 10%" → 220
                val pct = pctOnly
                pctOnly = false
                v = if (pct) (if (plus) v * (1 + r / 100) else v * (1 - r / 100)) else if (plus) v + r else v - r
                if (i == save) return null
            }
            return v
        }

        var pctOnly = false

        fun term(): Double? {
            var v = factor() ?: return null
            while (true) {
                val mul = eat("*") || eat("vezes") || eat("x") || eat("multiplicado", "por") || eat("multiplicado")
                val div = !mul && (eat("/") || eat("dividido", "por") || eat("divide", "por") || eat("dividido"))
                if (!mul && !div) break
                ops++
                val r = factor() ?: return null
                if (div && r == 0.0) return Double.NaN
                v = if (mul) v * r else v / r
            }
            return v
        }

        fun factor(): Double? {
            val b = unary() ?: return null
            if (eat("^") || eat("elevado", "a") || eat("elevado", "ao") || eat("elevado", "na") || eat("elevado")) {
                ops++
                val e = factor() ?: return null
                return Math.pow(b, e)
            }
            return b
        }

        fun unary(): Double? {
            if (eat("-") || eat("menos")) return unary()?.let { -it }
            if (eat("raiz", "quadrada", "de") || eat("raiz", "de") || eat("raiz", "quadrada")) { ops++; return unary()?.let { Math.sqrt(it) } }
            if (eat("o", "dobro", "de") || eat("dobro", "de")) { ops++; return unary()?.let { it * 2 } }
            if (eat("o", "triplo", "de") || eat("triplo", "de")) { ops++; return unary()?.let { it * 3 } }
            if (eat("a", "metade", "de") || eat("metade", "de")) { ops++; return unary()?.let { it / 2 } }
            if (eat("(")) { val v = expr() ?: return null; if (!eat(")")) return null; return v }
            val n = number() ?: return null
            if (eat("%") || eat("por", "cento")) {
                ops++
                if (eat("de") || eat("do") || eat("da") || eat("sobre")) {
                    val base = unary() ?: return null
                    return n / 100 * base
                }
                pctOnly = true
                return n
            }
            return n
        }

        fun number(): Double? {
            val start = i
            val toks = ArrayList<String>()
            while (true) {
                val p = peek() ?: break
                if (p.toDoubleOrNull() != null || isNumWordStatic(p) || (p == "e" && toks.isNotEmpty() && peek(1)?.let { isNumWordStatic(it) && it.toDoubleOrNull() == null } == true && toks.last().toDoubleOrNull() == null)) {
                    toks.add(p); i++
                    if (p.toDoubleOrNull() != null) break
                } else break
            }
            val v = wordsToNumber(toks)
            if (v == null) i = start
            return v
        }
    }

    private fun isNumWordStatic(t: String) = isNumWord(t)

    fun calc(raw: String): Cmd.Calc? {
        var s = calcNorm(raw)
        s = s.replace(Regex("""^(?:jarvis\s+)?(?:quanto\s+(?:que\s+)?(?:e|da|fica|faz)|qual\s+(?:e\s+)?o\s+resultado\s+de|qual\s+e|calcula|calcule|calcular|faz\s+a\s+conta(?:\s+de)?|faca\s+a\s+conta(?:\s+de)?|conta)\s+"""), "")
        s = s.trim()
        if (s.isEmpty()) return null
        val p = CalcP(s.split(' '))
        val v = p.expr() ?: return null
        if (p.i != p.t.size || p.ops == 0 || v.isNaN() || v.isInfinite()) return null
        return Cmd.Calc(s, v)
    }

    fun formatNumber(v: Double): String {
        val r = Math.round(v * 10000.0) / 10000.0
        val df = java.text.DecimalFormat("#,##0.####", java.text.DecimalFormatSymbols(Locale("pt", "BR")))
        return df.format(r)
    }

    // ---------------- alvo de toque (busca na árvore da tela) ----------------

    private val TARGET_PREFIX = Regex("""^(?:(?:o|a|os|as|um|uma|no|na|em|sobre|ali|aqui)\s+)*(?:(?:botao|botaozinho|opcao|item|link|icone|aba|menu|campo|palavra|texto|escrito|onde\s+esta\s+escrito|onde\s+diz)\s+(?:de\s+|do\s+|da\s+)?)?""")

    private val GENERIC = Regex("""^(?:(?:a|o)\s+)?(?:conversa|chat|grupo|contato|anuncio|produto|video|foto|imagem|musica|playlist|album|pasta|arquivo|perfil|pagina|post|publicacao|noticia|email|mensagem|guia)\s+(?:do|da|de|dos|das|com\s+o|com\s+a|com)\s+""")

    /** "o botão Enviar" → "enviar" (normalizado). */
    fun cleanTarget(target: String): String {
        var t = norm(target)
        t = t.replace(TARGET_PREFIX, "").trim()
        t = t.replace(Regex("""\s+(?:ai|ali|aqui|la|agora|na tela|da tela|em cima|embaixo|pra mim|para mim)$"""), "").trim()
        val g = t.replace(GENERIC, "").trim()
        return if (g.length >= 2) g else t
    }

    /** Pontuação 0..100 de quanto um rótulo da tela combina com o alvo falado. */
    fun matchScore(targetNorm: String, labelRaw: String): Int {
        val label = norm(labelRaw)
        val t = targetNorm
        if (t.isEmpty() || label.isEmpty()) return 0
        if (label == t) return 100
        val lt = label.split(' ')
        val tt = t.split(' ')
        if (t.length >= 3 && (label.startsWith("$t ") || label.endsWith(" $t"))) return 88
        if (t.length >= 3 && (" $label ").contains(" $t ")) return 78
        if (label.length >= 4 && (" $t ").contains(" $label ") && label.length * 2 >= t.length) return 65
        val inter = tt.count { it.length >= 3 && it in lt }
        val big = tt.count { it.length >= 3 }
        if (big > 0 && inter == big && lt.size <= big + 4) return 60
        if (big >= 2 && inter * 10 >= big * 7) return 50
        return 0
    }

    private val ORDINAL = Regex("""^(?:o\s+|a\s+)?(?:primeir|segund|terceir|quart|quint|sext|ultim|penultim)""")
    private val COMPOUND = Regex("""\s+e\s+depois\b|\s+(?:e\s+)?em\s+seguida\b|\s+e\s+(?:abre|abra|abrir|clica|clique|toca|toque|mostra|manda|envia|pesquisa|digita|escreve|volta|fecha|copia|cola|compartilha|me\s|apaga|salva|liga|desliga|procura|seleciona|coloca|adiciona|remove|tira|faz|faca|ve|veja|le|leia)\b""")

    // ---------------- interpretação ----------------

    private val SETTINGS_KEYS = listOf(
        "wifi" to """wi\s*fi|wireless|internet sem fio|rede wi\s*fi""",
        "bluetooth" to """bluetooth|blutu|bluetoot""",
        "nfc" to """nfc|pagamento por aproximacao""",
        "display" to """tela|display|brilho|tempo limite(?: da tela)?|modo escuro|tema escuro""",
        "sound" to """som|sons|volume|toque|toques|vibracao""",
        "battery" to """bateria|economia de energia|economia de bateria""",
        "location" to """localizacao|gps""",
        "data" to """dados moveis|rede movel|redes moveis|chip""",
        "accessibility" to """acessibilidade""",
        "apps" to """aplicativos|apps""",
        "date" to """data e hora|hora|data""",
        "language" to """idioma|idiomas|teclado""",
        "dnd" to """nao perturbe""",
        "notifications" to """notificacoes""",
        "storage" to """armazenamento|memoria""",
        "security" to """seguranca|biometria|digital|senha"""
    )

    private val TOGGLE_KEYS = listOf(
        "wifi" to """wi\s*fi|wireless|internet sem fio""",
        "bluetooth" to """bluetooth|blutu""",
        "nfc" to """nfc""",
        "airplane" to """modo aviao|modo de aviao|modo aviao do celular|aviao""",
        "location" to """localizacao|gps""",
        "data" to """dados moveis|dados|internet movel|4g|5g""",
        "saver" to """economia de energia|economia de bateria|modo economia|economizador de bateria""",
        "dnd" to """nao perturbe|modo nao perturbe""",
        "dark" to """modo escuro|tema escuro|modo noturno"""
    )

    private fun keyOf(list: List<Pair<String, String>>, what: String): String? =
        list.firstOrNull { (_, re) -> Regex("""^(?:$re)$""").matches(what) }?.first

    /** Regex compiladas uma vez só (o parse roda a cada frase). */
    private val RX = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    fun parse(input: String): Cmd? {
        val c = core(input) ?: return null
        val s = c.s
        fun m(p: String): M? = RX.getOrPut(p) { Regex(p) }.matchEntire(s)?.let { M(c, it) }
        val words = norm(c.raw).split(' ').size

        // ---- repetir ----
        m("""(?:faz|faca|fazer)?\s*(?:de novo|denovo|novamente|outra vez|mais uma vez)(?:\s+(?:isso|o ultimo comando))?|repete|repita|repetir(?:\s+(?:isso|o ultimo comando|o comando))?|again""")?.let { return Cmd.Again }

        // ---- atalhos do usuário (v1.0.12) ----
        macro(c)?.let { return it }
        alias(c)?.let { return it }

        // ---- controle: desfazer, ajuda, histórico, ditado, repetição, "mais" (v1.0.12) ----
        m("""(?:desfaz|desfazer|desfaca|desfaça)(?:\s+(?:isso|o\s+ultimo(?:\s+comando)?|a\s+ultima(?:\s+acao)?|o\s+que\s+(?:voce|vc)\s+fez))?|nao\s+era\s+isso|volta\s+o\s+que\s+(?:voce|vc)\s+fez""")?.let { return Cmd.Undo }
        m("""ajuda|socorro\s+jarvis|comandos|(?:o\s+)?que\s+(?:eu\s+)?posso\s+(?:falar|dizer|pedir)|(?:o\s+)?que\s+(?:voce|vc)\s+(?:sabe|consegue)\s+fazer|quais\s+(?:sao\s+)?(?:os\s+)?(?:seus\s+)?comandos|(?:mostra|lista|me\s+mostra)\s+(?:os\s+|a\s+lista\s+de\s+)?comandos""")?.let { return Cmd.Help }
        m("""(?:mostra\s+o\s+)?historico(?:\s+de\s+comandos)?|(?:o\s+)?que\s+(?:voce|vc)\s+(?:fez|acabou\s+de\s+fazer)|(?:quais\s+foram\s+)?(?:os\s+)?ultimos\s+comandos""")?.let { return Cmd.History }
        m("""(?:(?:entra|entrar|liga|ligar|ativa|ativar|abre|abrir)\s+(?:o\s+)?)?modo\s+(?:de\s+)?ditado|(?:comeca|comecar|inicia|iniciar|liga|ativa)\s+(?:a\s+ditar|o\s+ditado|ditado)|vou\s+ditar|(?:quero\s+)?ditar\s+(?:um\s+texto|uma\s+mensagem)""")?.let { return Cmd.Dictation(true) }
        m("""fim\s+d[oe]\s+ditado|(?:para|pare|parar|encerra|encerrar|termina|terminar|sai|sair|desliga|desligar)\s+(?:de\s+ditar|o\s+ditado|do\s+ditado|do\s+modo\s+(?:de\s+)?ditado|o\s+modo\s+(?:de\s+)?ditado|ditado)|terminei\s+de\s+ditar""")?.let { return Cmd.Dictation(false) }
        repeatCmd(s)?.let { return it }
        m("""(?:so\s+)?mais(?:\s+(?:um\s+)?(?:pouco|pouquinho|pouco\s+mais))?(?:\s+ainda)?|continua(?:r)?(?:\s+(?:rolando|descendo|subindo))?|mais\s+um\s+pouquinho""")?.let { return Cmd.More(if (s.startsWith("continua")) "continua" else "mais") }
        m("""(?:mais\s+quadrados|grade\s+mais\s+fina|quadrados\s+menores|mais\s+fina)""")?.let { return Cmd.Marks("finer") }
        m("""(?:menos\s+quadrados|grade\s+mais\s+grossa|quadrados\s+maiores)""")?.let { return Cmd.Marks("coarser") }

        // ---- números e grade na tela (v1.0.12) ----
        m("""(?:(?:mostra|mostre|mostrar|exibe|exibir|coloca|colocar|liga|ligar|ativa|ativar|bota|poe)\s+)?(?:os\s+)?(?:numeros|rotulos|numeracao)(?:\s+(?:na\s+tela|da\s+tela|dos\s+botoes|dos\s+itens))?|(?:numera|numerar|enumera|enumerar)(?:\s+(?:a\s+tela|os\s+botoes|os\s+itens|tudo))?""")?.let { return Cmd.Marks("numbers") }
        m("""(?:(?:mostra|mostre|mostrar|exibe|exibir|coloca|colocar|liga|ligar|ativa|ativar|bota|poe)\s+)?(?:a\s+)?(?:grade|grelha|quadriculado|malha)(?:\s+(?:na\s+tela|da\s+tela|de\s+numeros))?""")?.let { return Cmd.Marks("grid") }
        m("""(?:esconde|esconder|esconda|tira|tirar|tire|remove|remover|some\s+com|sumir\s+com|fecha|fechar|desliga|desligar|oculta|ocultar|limpa|limpar)\s+(?:os\s+|a\s+)?(?:numeros|rotulos|numeracao|grade|grelha|quadriculado|malha)|sem\s+numeros|sem\s+grade""")?.let { return Cmd.Marks("hide") }
        bareNumber(s)?.let { return it }

        // ---- calculadora (antes de tudo que tem número) ----
        if (Regex("""^(?:quanto|qual|calcula|calcule|calcular|faz a conta|faca a conta|conta|raiz|o dobro|o triplo|a metade|\d)""").containsMatchIn(s) || isNumWord(s.substringBefore(' '))) {
            calc(c.raw)?.let { return it }
        }

        // ---- sistema ----
        m("""(?:volta|voltar|vai|va|troca|trocar|muda|mudar|alterna|alternar)(?:\s+(?:para|pra|pro|pro))?(?:\s+(?:o|a))?\s+(?:app|aplicativo)\s+anterior|(?:app|aplicativo)\s+anterior|(?:troca|trocar|alterna|alternar)\s+(?:de\s+)?(?:app|aplicativo|janela)|(?:o\s+)?ultimo\s+(?:app|aplicativo)""")?.let { return Cmd.Global("prev_app") }
        m("""(?:fecha|fechar|feche|limpa|limpar|limpe|encerra|encerrar|mata|matar)\s+(?:todos\s+)?(?:os\s+)?(?:apps|aplicativos|programas)(?:\s+(?:abertos|recentes|em segundo plano))?|fecha tudo|fechar tudo|limpa tudo da memoria""")?.let { return Cmd.Global("close_all") }
        m("""(?:volta|voltar|vai|va|ir)?(?:\s+(?:para|pra|pro))?(?:\s+(?:a|o))?\s*(?:tela inicial|tela principal|inicio|home|area de trabalho)|(?:sai|sair|saia)\s+(?:do|desse|deste)\s+(?:app|aplicativo)|(?:fecha|fechar|feche|minimiza|minimizar)\s+(?:o|esse|este)\s+(?:app|aplicativo)|minimiza|minimizar""")?.let { return Cmd.Global("home") }
        m("""(?:mostra|mostre|abre|abra|ver|abrir)?\s*(?:os\s+)?(?:apps|aplicativos)?\s*recentes|multitarefa|(?:mostra|abre)\s+(?:os\s+)?(?:apps|aplicativos)\s+abertos""")?.let { return Cmd.Global("recents") }
        m("""(?:fecha|fechar|feche|sobe|subir|recolhe|recolher|esconde|esconder)(?:\s+(?:a|as|o))?\s+(?:barra(?:\s+de\s+notificac(?:ao|oes))?|notificacoes|painel|cortina)""")?.let { return Cmd.Global("close_shade") }
        m("""(?:mostra|mostre|abre|abra|ver|abrir)?\s*(?:as\s+)?notificacoes|(?:abre|abra|mostra|mostre)\s+o\s+(?:painel|centro)\s+de\s+notificac(?:ao|oes)|(?:abaixa|abaixe|baixa|puxa|puxe|desce|descer|abre|abra)(?:\s+(?:a|as))?\s+(?:barra|cortina|notificacoes)(?:\s+(?:de|das)\s+notificac(?:ao|oes))?(?:\s+.*)?""")?.let { return Cmd.Global("notifications") }
        m("""(?:mostra|mostre|abre|abra)?\s*(?:o\s+)?(?:painel|configuracoes|ajustes)\s+rapid[oa]s?|(?:abre|abra)\s+o\s+painel\s+de\s+controle""")?.let { return Cmd.Global("quick_settings") }
        m("""(?:bloqueia|bloquear|bloqueie|trava|travar|trave|apaga|apagar|desliga|desligar)\s+(?:a\s+)?tela""")?.let { return Cmd.Global("lock") }
        m("""(?:tira|tirar|tire|faz|faca|bate|bater)\s+(?:um\s+|uma\s+|o\s+|a\s+)?(?:print|printscreen|captura(?:\s+de\s+tela)?|screenshot)|print(?:\s+da\s+tela)?|printa(?:\s+a\s+tela)?""")?.let { return Cmd.Global("screenshot") }
        m("""(?:abre\s+(?:em\s+)?|ativa\s+(?:a\s+)?|modo\s+)?tela\s+dividida|divide\s+a\s+tela|dividir\s+a\s+tela""")?.let { return Cmd.Global("split") }
        m("""(?:abre\s+o\s+|mostra\s+o\s+)?menu\s+de\s+(?:desligar|energia|reiniciar)""")?.let { return Cmd.Global("power") }

        // ---- ligações (antes de "liga ...") ----
        m("""(?:atende|atender|atenda)(?:\s+(?:a|o))?(?:\s+(?:ligacao|chamada|telefone|celular))?""")?.let { return Cmd.Phone("answer") }
        m("""(?:desliga|desligar|encerra|encerrar|recusa|recusar|rejeita|rejeitar|termina|terminar)\s+(?:a\s+)?(?:ligacao|chamada)""")?.let { return Cmd.Phone("end") }

        // ---- lanterna ----
        m("""(?:liga|ligar|acende|acender|acenda|ligue|ativa|ative)$F(?:\s+(?:a|o))?\s+lanterna|lanterna(?:\s+ligada)?""")?.let { return Cmd.Torch(true) }
        m("""(?:desliga|desligar|apaga|apagar|apague|desligue|desativa|desative)$F(?:\s+(?:a|o))?\s+lanterna""")?.let { return Cmd.Torch(false) }

        // ---- mídia ----
        m("""(?:(?:toca|tocar|toque|coloca|colocar|bota|ir|vai|va)\s+(?:para\s+|pra\s+|pro\s+)?(?:a\s+|o\s+)?)?(?:proxima|proximo|pula|pular|pule|avanca|avancar|passa|passar)(?:\s+(?:a|essa|esta))?\s+(?:musica|faixa|cancao)""")?.let { return Cmd.Media("next") }
        m("""(?:musica|faixa)\s+anterior|(?:volta|voltar|volte)(?:\s+(?:a|pra|para a))?\s+(?:musica|faixa)(?:\s+anterior)?""")?.let { return Cmd.Media("previous") }
        m("""(?:pausa|pausar|pause|para|parar|pare)\s+(?:a\s+|o\s+)?(?:musica|video|som|audio|reproducao|podcast)|pausa|pausar|pause""")?.let { return Cmd.Media("pause") }
        m("""(?:continua|continuar|continue)\s+(?:a\s+|o\s+)?(?:musica|video|audio|som|podcast|tocando)|(?:retoma|retomar|despausa|despausar|play|da\s+play|dar\s+play|solta)(?:\s+(?:a|o))?(?:\s+(?:musica|video|audio|som|podcast))?|(?:toca|tocar|toque)(?:\s+(?:a|uma))?\s+musica""")?.let { return Cmd.Media("play") }

        // ---- próxima / anterior (fotos, vídeos) ----
        m("""(?:passa|passar|passe)\s+(?:a|as|o|os)?\s*(?:foto|fotos|imagem|imagens|slide|slides)(?:\s+.*)?""")?.let { return Cmd.Next(true, "photo") }
        m("""(?:(?:ir|vai|va|passa|passar|pula|pular|mostra|mostrar|abre|abrir)\s+(?:para\s+|pra\s+|pro\s+)?(?:a\s+|o\s+)?)?(?:proxima|proximo|seguinte|avanca|avancar|pula|pular)(?:\s+(foto|imagem|slide|pagina|item|video|story|stories|reels|reel|short|shorts))?""")?.let { mm ->
            val k = mm.s(1)
            return Cmd.Next(true, when (k) { "" -> "auto"; "video", "story", "stories", "reels", "reel", "short", "shorts" -> "video"; else -> "photo" })
        }
        m("""(?:foto|imagem|slide|pagina|item|video)\s+anterior|(?:volta|voltar|volte)\s+(?:a|o|uma)?\s*(foto|imagem|slide|video)(?:\s+anterior)?|anterior""")?.let { mm ->
            return Cmd.Next(false, if (mm.s(1) == "video") "video" else "photo")
        }

        // ---- volume ----
        m("""(?:(?:coloca|coloque|poe|bota|deixa|ajusta|muda|define|aumenta|diminui|abaixa|sobe|colocar|deixar|ajustar|mudar|definir|aumentar|diminuir|abaixar|subir|configura|configurar)(?:\s+(?:o|a))?\s+)?(?:volume|som)(?:\s+(?:no|em|pra|para|pro|ao|a))?\s+(maximo|max|minimo|zero|[a-z0-9 ]+?)(?:\s*(?:%|por cento))?""")?.let { mm ->
            when (val v = mm.s(1)) {
                "maximo", "max" -> return Cmd.Volume("max")
                "minimo", "zero" -> return Cmd.Volume("min")
                else -> parseNumber(v)?.takeIf { it in 0..100 }?.let { return Cmd.Volume("set", it) }
            }
        }
        m("""(?:aumenta|aumentar|aumente|sobe|subir|suba|mais)(?:\s+(?:mais|um\s+pouco))*(?:\s+(?:o|a))?\s+(?:volume|som)|mais\s+alto|(?:o\s+)?volume\s+mais\s+alto""")?.let { return Cmd.Volume("up") }
        m("""(?:diminui|diminuir|diminua|abaixa|abaixar|abaixe|baixa|baixar|reduz|reduzir|reduza|menos)(?:\s+(?:mais|um\s+pouco))*(?:\s+(?:o|a))?\s+(?:volume|som)|mais\s+baixo|(?:o\s+)?volume\s+mais\s+baixo""")?.let { return Cmd.Volume("down") }
        m("""(?:muta|mutar|mute|silencia|silenciar|silencie)(?:\s+(?:o|a))?(?:\s+(?:som|volume|video|musica|midia))?|(?:tira|tirar|desliga|desligar|corta|cortar)\s+o\s+(?:som|audio)|sem\s+som|mudo""")?.let { return Cmd.Volume("mute") }
        m("""(?:desmuta|desmutar|tira\s+(?:do|o)\s+mudo|volta\s+o\s+som|liga\s+o\s+som|ativa\s+o\s+som|religa\s+o\s+som)""")?.let { return Cmd.Volume("unmute") }

        // ---- voltar (depois de "volta a música", "volta o app anterior") ----
        m("""(?:volta|voltar|volte|retorna|retornar|retorne|bota|vota)(?:\s+(?:mais|uma|um|pra|para|a|o|tras|atras|tela|pagina|anterior|vez|de|novo))*""")?.let { return Cmd.Global("back") }

        // ---- rolagem ----
        m("""(?:rola|rolar|role|vai|va|ir|desce|descer|desca|leva|joga)(?:\s+(?:ate|pro|pra|para|ao|a|o))*\s+(?:final|fim|fundo)(?:\s+(?:da|de)\s+(?:pagina|tela|lista|conversa|chat|site))?""")?.let { return Cmd.Scroll("down", toEnd = true) }
        m("""(?:rola|rolar|role|vai|va|ir|sobe|subir|suba|leva|volta)(?:\s+(?:ate|pro|pra|para|ao|a|o))*\s+(?:topo|comeco)(?:\s+(?:da|de)\s+(?:pagina|tela|lista|conversa|chat|site))?|(?:rola|sobe|volta|vai)(?:\s+(?:ate|pro|pra|para|ao|a|o))*\s+inicio\s+da\s+(?:pagina|lista|conversa)""")?.let { return Cmd.Scroll("up", toEnd = true) }
        m("""(rola|rolar|role|desce|descer|desca|sobe|subir|suba|vai|va)(?:\s+(?:a\s+tela|a\s+pagina|a\s+lista))?\s+ate\s+(?:achar|encontrar|aparecer|ver)?\s*(?:o|a|os|as)?\s*(.+)""")?.let { mm ->
            val t = mm.g(2)
            if (t.isNotBlank() && !Regex("""^(?:o\s+|a\s+)?(?:final|fim|fundo|topo|comeco|inicio)\b""").containsMatchIn(norm(t)))
                return Cmd.ScrollTo(t, up = mm.s(1).startsWith("sob") || mm.s(1).startsWith("sub"))
        }
        scrollDir(s)?.let { return Cmd.Scroll(it) }

        // ---- modo de toque ----
        m("""(?:(?:coloca|coloque|poe|bota|deixa|ativa|ative|liga|muda)(?:\s+(?:o\s+)?(?:celular|telefone|tablet))?(?:\s+(?:no|em|o|pra|para))?\s+)?(?:modo\s+(?:silencioso|silencio)|silencioso)|(?:coloca|coloque|poe|bota|deixa|ativa|ative|liga|muda)(?:\s+(?:o\s+)?(?:celular|telefone|tablet))?(?:\s+(?:no|em|o|pra|para))?\s+silencio""")?.let { return Cmd.Ringer("silent") }
        m("""(?:(?:coloca|coloque|poe|bota|deixa|ativa|ative|liga|muda)(?:\s+(?:o\s+)?(?:celular|telefone|tablet))?(?:\s+(?:no|em|o|pra|para))?\s+)?(?:modo\s+)?(?:vibrar|vibracao|vibratorio|vibra|so\s+vibrar)""")?.let { return Cmd.Ringer("vibrate") }
        m("""(?:(?:coloca|coloque|poe|bota|deixa|volta)(?:\s+(?:o\s+)?(?:celular|telefone|tablet))?(?:\s+(?:no|em|o|pra|para))?\s+)?modo\s+(?:normal|com\s+som|toque)|(?:tira|tirar|desativa|sai|sair)\s+(?:do|o)\s+(?:modo\s+)?(?:silencioso|silencio|vibrar|vibracao)""")?.let { return Cmd.Ringer("normal") }

        // ---- brilho ----
        m("""(?:(?:coloca|coloque|poe|bota|deixa|ajusta|muda|define|aumenta|diminui|abaixa|sobe|colocar|deixar|ajustar|mudar|definir|aumentar|diminuir|abaixar|subir|configura|configurar)(?:\s+(?:o|a))?\s+)?brilho(?:\s+(?:da\s+tela))?(?:\s+(?:no|em|pra|para|pro|ao|a))?\s+(maximo|max|minimo|[a-z0-9 ]+?)(?:\s*(?:%|por cento))?""")?.let { mm ->
            when (val v = mm.s(1)) {
                "maximo", "max" -> return Cmd.Brightness("max")
                "minimo" -> return Cmd.Brightness("min")
                "automatico" -> return Cmd.Brightness("auto")
                else -> parseNumber(v)?.takeIf { it in 0..100 }?.let { return Cmd.Brightness("set", it) }
            }
        }
        m("""(?:aumenta|aumentar|aumente|sobe|subir|mais)(?:\s+(?:mais|um\s+pouco))*(?:\s+o)?\s+brilho(?:\s+da\s+tela)?|tela\s+mais\s+clara""")?.let { return Cmd.Brightness("up") }
        m("""(?:diminui|diminuir|diminua|abaixa|abaixar|baixa|reduz|reduzir|menos)(?:\s+(?:mais|um\s+pouco))*(?:\s+o)?\s+brilho(?:\s+da\s+tela)?|tela\s+mais\s+escura""")?.let { return Cmd.Brightness("down") }
        m("""(?:ativa|liga|coloca|poe)?\s*(?:o\s+)?brilho\s+automatico""")?.let { return Cmd.Brightness("auto") }

        // ---- rotação ----
        m("""(?:ativa|ativar|ative|liga|ligar|ligue|habilita)(?:\s+a)?\s+(?:rotacao|giro)(?:\s+automatica)?(?:\s+da\s+tela)?|gira\s+a\s+tela|girar\s+a\s+tela|rotacao\s+automatica""")?.let { return Cmd.Rotation(true) }
        m("""(?:desativa|desativar|desative|desliga|desligar|trava|travar|bloqueia|bloquear)(?:\s+a)?\s+(?:rotacao|giro)(?:\s+automatica)?(?:\s+da\s+tela)?|nao\s+gira\s+a\s+tela""")?.let { return Cmd.Rotation(false) }

        // ---- liga/desliga Wi-Fi, Bluetooth, etc. ----
        m("""(liga|ligar|ligue|ativa|ativar|ative|habilita|habilitar|acende|desliga|desligar|desligue|desativa|desativar|desative|desabilita|desabilitar|tira|apaga)$F(?:\s+(?:o|a))?\s+(.+?)""")?.let { mm ->
            val on = mm.s(1).let { it.startsWith("lig") || it.startsWith("ativ") || it.startsWith("habil") || it == "acende" }
            keyOf(TOGGLE_KEYS, mm.s(2))?.let { return Cmd.Toggle(it, on) }
        }

        // ---- informações ----
        m("""qual\s+(?:e\s+)?a\s+hora(?:\s+(?:atual|agora|certa))?|(?:me\s+)?(?:diga|informe|informa)\s+(?:a|as)\s+horas?(?:\s+(?:atual|agora|certa))?|(?:que|qual|quais)\s+(?:horas?|hora)(?:\s+(?:sao|e|que\s+e))?(?:\s+agora)?|(?:me\s+)?(?:diz|fala|da|mostra)\s+(?:a|as)\s+horas?|horas|que\s+horas\s+sao""")?.let { return Cmd.Info("time") }
        m("""(?:que|qual)\s+(?:dia|data)\s+(?:e|eh|e\s+hoje|de\s+hoje|que\s+e\s+hoje)(?:\s+hoje)?|(?:qual|que)\s+(?:e\s+)?a\s+data(?:\s+de\s+hoje)?|hoje\s+e\s+que\s+dia|dia\s+de\s+hoje|que\s+dia\s+e\s+hoje""")?.let { return Cmd.Info("date") }
        if (words <= 9 && Regex("""\bbateria\b""").containsMatchIn(s) && Regex("""^(?:quanto|qual|como|nivel|porcentagem|status|tem|ta|esta|minha|a)\b""").containsMatchIn(s) && !s.contains("economia")) return Cmd.Info("battery")
        if (words <= 10 && Regex("""\b(?:espaco|armazenamento|memoria)\b""").containsMatchIn(s) && Regex("""^(?:quanto|qual|tem|ainda)\b""").containsMatchIn(s)) return Cmd.Info("storage")
        m("""(?:estou|to|tou|ta|esta|estamos|o\s+celular\s+esta|o\s+tablet\s+esta)\s+(?:conectado|ligado|com|no|na)\s*(?:a|na|no)?\s*(?:wi\s*fi|internet|rede|dados\s+moveis|4g|5g)?|(?:qual|que)\s+(?:internet|rede|conexao)\s+(?:estou|to|esta|eu\s+estou)?\s*(?:usando|conectado)?|tem\s+internet""")?.let { return Cmd.Info("network") }
        m("""(?:que|qual)\s+(?:e\s+)?(?:a\s+)?versao\s+do\s+android(?:\s+(?:e\s+(?:esta|essa|essa\s+aqui)|desse\s+(?:celular|tablet|aparelho)))?|qual\s+(?:o\s+)?android\s+(?:desse|deste)\s+(?:celular|tablet|aparelho)""")?.let { return Cmd.Info("android") }
        m("""(?:que|qual)\s+(?:app|aplicativo)\s+(?:e\s+esse|e\s+este|esta\s+aberto|ta\s+aberto|e\s+essa\s+tela|eu\s+estou|to)(?:\s+.*)?""")?.let { return Cmd.Info("app") }

        // ---- alarmes / timer / lembretes ----
        m("""(?:mostra|mostre|abre|abra|ver|lista)\s+(?:os\s+)?(?:meus\s+)?alarmes""")?.let { return Cmd.ShowAlarms }
        lembrete(c)?.let { return it }
        m("""(?:(?:coloca|coloque|cria|crie|poe|bota|define|programa|liga|marca|marque|faz|faca|colocar|criar|definir|programar|ligar|marcar|fazer|configura|configurar|ajusta|ajustar)\s+)?(?:o\s+|um\s+)?(?:alarme|despertador)(?:\s+(?:para|pra|pro))?(?:\s+(?:amanha|hoje))?(?:\s+(?:as|a|ao))?\s+(.+)|(?:me\s+)?(?:acorda|acorde)(?:\s*me)?(?:\s+(?:amanha|hoje))?(?:\s+(?:as|a|ao))?\s+(.+)""")?.let { mm ->
            val ts = if (mm.has(1)) mm.s(1) else mm.s(2)
            parseTime(ts)?.let { (h, mi) -> return Cmd.Alarm(h, mi, null) }
        }
        m("""(?:(?:coloca|coloque|cria|crie|poe|bota|liga|inicia|inicie|marca|marque|programa|faz|faca|colocar|criar|ligar|iniciar|marcar|programar|fazer|define|definir|configura|configurar|comeca|comecar)\s+)?(?:o\s+|um\s+)?(?:timer|temporizador|cronometro|contagem\s+regressiva)(?:\s+(?:de|para|pra|por|com))?\s+(.+)|(?:me\s+)?(?:avisa|avise|chama|lembra)(?:\s*me)?\s+(?:daqui\s+a|daqui|em)\s+(.+)""")?.let { mm ->
            val ts = if (mm.has(1)) mm.s(1) else mm.s(2)
            parseDuration(ts)?.let { return Cmd.Timer(it, "Jarvis") }
        }

        // ---- câmera ----
        m("""(?:tira|tirar|tire|bate|bater|faz|faca)\s+(?:uma\s+)?(foto|selfie)(?:\s+(?:minha|frontal))?""")?.let { mm -> return Cmd.Camera(selfie = mm.s(1) == "selfie", shoot = true) }
        m("""(?:abre|abra|abrir|liga)\s+(?:a\s+)?camera(\s+(?:frontal|de\s+selfie|da\s+frente))?""")?.let { mm -> return Cmd.Camera(selfie = mm.has(1), shoot = false) }

        // ---- zoom ----
        m("""(?:da|dar|faz|faca|aumenta|aumentar|mais)\s+(?:um\s+|o\s+)?zoom|zoom\s+in|amplia|ampliar|aproxima|aproximar""")?.let { return Cmd.Zoom(true) }
        m("""(?:diminui|diminuir|tira|tirar|menos|reduz|reduzir)\s+(?:o\s+)?zoom|zoom\s+out|afasta|afastar""")?.let { return Cmd.Zoom(false) }

        // ---- navegação e buscas específicas ----
        m("""(?:me\s+leve|me\s+leva|leve\s+me|leva\s+eu|navegar|navega|navegue|rota|traca(?:r)?(?:\s+a)?\s+rota|como\s+chego|como\s+chegar|vamos)\s+(?:ate|para|pra|pro|ao|a|no|na)\s+(.+?)(?:\s+(?:pelo|no|usando\s+o)\s+(?:google\s+)?maps)?""")?.let { mm ->
            val d = mm.g(1); if (d.length >= 2 && !COMPOUND.containsMatchIn(" " + mm.s(1))) return Cmd.Navigate(d)
        }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|mostra|mostre|acha|ache)$F\s+(?:no|pelo|em)\s+(?:google\s+)?(?:maps|mapa)\s+(.+)|(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|acha|ache)$F\s+(.+?)\s+(?:no|pelo)\s+(?:google\s+)?(?:maps|mapa)""")?.let { mm ->
            return Cmd.MapSearch(if (mm.has(1)) mm.g(1) else mm.g(2))
        }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|toca|toque|tocar|coloca|coloque|bota|poe|abre)$F\s+(.+?)\s+no\s+youtube|(?:pesquisa|pesquise|procura|busca|busque)$F\s+no\s+youtube\s+(.+)""")?.let { mm ->
            return Cmd.WebSearch(if (mm.has(1)) mm.g(1) else mm.g(2), "youtube")
        }
        m("""(?:toca|toque|tocar|coloca|coloque|bota|poe|pesquisa|pesquise|procura|busca)$F\s+(.+?)\s+no\s+spotify""")?.let { mm -> return Cmd.WebSearch(mm.g(1), "spotify") }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar)$F\s+no\s+google\s+(?:por\s+|sobre\s+)?(.+)|(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar)$F\s+(?:por\s+|sobre\s+)?(.+?)\s+no\s+google""")?.let { mm ->
            return Cmd.WebSearch(if (mm.has(1)) mm.g(1) else mm.g(2), "google")
        }

        // ---- configurações ----
        m("""(?:abre|abra|abrir|vai|va|ir|entra|entre|entrar|mostra)(?:\s+(?:em|na|nas|no|para|pra))?(?:\s+(?:as|a|o))?\s+(?:configuracao|configuracoes|ajuste|ajustes|config)(?:\s+(?:de|do|da|dos|das))?\s+(.+)""")?.let { mm ->
            keyOf(SETTINGS_KEYS, mm.s(1))?.let { return Cmd.Settings(it) }
        }

        // ---- mensagens e ligações para contatos ----
        m("""(?:manda|mande|mandar|envia|envie|enviar|escreve|escreva)(?:\s+(?:uma|um))?\s+(?:mensagem|msg|zap|whats|whatsapp|recado|texto)(?:\s+(?:no|pelo)\s+(?:whatsapp|zap|whats))?\s+(?:para|pra|pro|ao|a)\s+(.+?)\s+(?:dizendo|falando|escrito|perguntando|com\s+o\s+texto|que)\s+(.+)|(?:manda|mande|mandar|envia|envie|enviar)(?:\s+(?:no|pelo)\s+(?:whatsapp|zap|whats))?\s+(?:para|pra|pro|ao)\s+(.+?)\s+(?:dizendo|falando|escrito|perguntando|que)\s+(.+)""")?.let { mm ->
            return if (mm.has(1)) Cmd.Message(mm.g(1), mm.gTail(2)) else Cmd.Message(mm.g(3), mm.gTail(4))
        }
        m("""(?:liga|ligue|ligar|telefona|telefone|telefonar|chama|faz\s+uma\s+ligacao|faca\s+uma\s+ligacao)\s+(?:para|pra|pro|ao)\s+(.+)""")?.let { mm ->
            val who = mm.g(1)
            if (!Regex("""\b(?:whatsapp|zap|video)\b""").containsMatchIn(norm(who)) && who.split(' ').size <= 5) return Cmd.Call(who)
        }

        // ---- campos de texto ----
        m("""(?:cola|colar|cole)(?:\s+(?:o|a))?(?:\s+(?:texto|link|log|isso|aqui|ai|o\s+que\s+copiei|o\s+que\s+eu\s+copiei))*""")?.let { return Cmd.Field("paste") }
        m("""(?:seleciona|selecionar|selecione)\s+(?:todo\s+o\s+texto|tudo)""")?.let { return Cmd.Field("select_all") }
        m("""(?:apaga|apagar|apague|limpa|limpar|limpe)\s+(?:o\s+)?(?:texto|campo|que\s+(?:eu\s+)?escrevi|o\s+que\s+(?:eu\s+)?escrevi|o\s+que\s+(?:eu\s+)?digitei|a\s+busca|a\s+pesquisa)""")?.let { return Cmd.Field("clear") }
        m("""(?:aperta|aperte|da|dar|tecla)\s+(?:o\s+)?enter|enter""")?.let { return Cmd.Field("enter") }
        m("""(?:envia|enviar|envie|manda|mandar|mande)(?:\s+(?:a|o))?(?:\s+(?:mensagem|isso|texto|ai|agora|ja|logo))*|pode\s+(?:enviar|mandar)""")?.let { return Cmd.Field("send") }
        m("""(?:digita|digite|digitar|escreve|escreva|escrever|preenche|preencha|insere|insira)$F\s*:?\s+(.+?)(?:\s+e\s+(envia|enviar|manda|mandar|pesquisa|pesquisar|busca|buscar|confirma|da\s+enter|aperta\s+enter))?""")?.let { mm ->
            val text = if (mm.has(2)) mm.g(1) else mm.gTail(1)
            val tn = norm(text)
            // "escreve pra ele que..." é discurso indireto: o Claude reescreve melhor.
            if (Regex("""^(?:para|pra|pro|ao|a)\s+(?:ele|ela|eles|elas|o|a)\b|^que\s""").containsMatchIn(tn)) return null
            if (text.isNotBlank()) return Cmd.Type(text, submit = mm.has(2), append = false)
        }
        m("""(?:acrescenta|acrescente|adiciona|adicione|completa|complete)\s+(?:o\s+texto\s+)?:?\s*(.+)""")?.let { mm ->
            val tn = norm(mm.g(1))
            if (!Regex("""\b(?:carrinho|lista|playlist|favoritos|contato|agenda)\b""").containsMatchIn(tn)) return Cmd.Type(mm.gTail(1), submit = false, append = true)
        }

        // ---- abrir site ----
        m("""(?:abre|abra|abrir|entra|entre|entrar|acessa|acesse|acessar|vai|va|ir)(?:\s+(?:no|em|o|na|para|pra|pro))?(?:\s+site(?:\s+(?:do|da|de))?)?\s+(.+)""")?.let { mm ->
            val u = mm.g(1).replace(" ", "").lowercase(Locale.ROOT).trimEnd('.')
            if (Regex("""^(?:https?://)?[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:com|net|org|br|io|app|dev|gov|edu|tv|me|ai|co)(?:\.[a-z]{2})?(?:/\S*)?$""").matches(u))
                return Cmd.OpenUrl(if (u.startsWith("http")) u else "https://$u")
        }

        // ---- busca contextual ("pesquisa X") ----
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|da\s+uma\s+pesquisada(?:\s+(?:em|sobre))?)$F(?:\s+(?:por|sobre))?\s+(.+)""")?.let { mm ->
            val q = mm.g(1)
            if (!COMPOUND.containsMatchIn(" " + mm.s(1)) && q.split(' ').size <= 12) return Cmd.WebSearch(q, "smart")
        }

        // ---- onde fica / destacar ----
        m("""(?:me\s+)?(?:mostra|mostre|mostrar|indica|indique|aponta|aponte|destaca|destaque)\s+(?:onde\s+(?:fica|esta|ta)|o\s+lugar\s+d[oa]s?)(?:\s+(?:o|a|os|as))?\s+(.+)|onde\s+(?:fica|esta|ta)(?:\s+(?:o|a|os|as))?\s+(.+)|(?:destaca|destaque)\s+(?:o|a)?\s*(.+)""")?.let { mm ->
            val t = listOf(1, 2, 3).first { mm.has(it) }.let { mm.g(it) }
            if (!ORDINAL.containsMatchIn(norm(t)) && t.split(' ').size <= 6) return Cmd.Highlight(t)
        }

        // ---- tocar em algo pelo nome ----
        m("""(?:segura|segure|segurar|pressiona\s+e\s+segura|toque\s+longo|da\s+um\s+toque\s+longo|clique\s+longo)(?:\s+(?:em|no|na|o|a))?\s+(.+)""")?.let { mm ->
            val t = mm.g(1); if (!ORDINAL.containsMatchIn(norm(t)) && t.split(' ').size <= 6 && !COMPOUND.containsMatchIn(" " + mm.s(1))) return Cmd.Tap(t, long = true)
        }
        m("""(?:toca|toque|tocar|clica|clique|clicar|aperta|aperte|apertar|pressiona|pressione|seleciona|selecione|selecionar|escolhe|escolha|escolher|marca|marque|desmarca|desmarque|entra|entre|entrar)$F(?:\s+(?:no|na|nos|nas|em|o|a|os|as|sobre|ali\s+em|ali\s+no|ali\s+na))?\s+(.+)""")?.let { mm ->
            val t = mm.g(1)
            if (!ORDINAL.containsMatchIn(norm(t)) && t.split(' ').size <= 6 && !COMPOUND.containsMatchIn(" " + mm.s(1))) return Cmd.Tap(t)
        }

        // ---- abrir app (o executor confere se existe; se não, tenta tocar no item com esse nome) ----
        m("""(?:abre|abra|abrir|abri|inicia|inicie|iniciar|executa|executar|roda|entra|entre|entrar|vai|va|volta|voltar)$F(?:\s+(?:no|na|pro|pra|para\s+o|para\s+a|para|o|a|os|as|em))?(?:\s+(?:app|aplicativo))?(?:\s+(?:do|da|de))?\s+(.+)""")?.let { mm ->
            val name = mm.g(1)
            if (!COMPOUND.containsMatchIn(" " + mm.s(1)) && name.split(' ').size <= 4 && !ORDINAL.containsMatchIn(norm(name))) return Cmd.OpenApp(name)
        }

        return null
    }

    /** "me lembra de X às 8", "me lembra de X daqui a 10 minutos", "me avisa daqui a 5 minutos". */
    private fun lembrete(c: Core): Cmd? {
        val s = c.s
        val lm = Regex("""^(?:me\s+)?(?:lembra|lembre|lembrar|avisa|avise|chama|chame)(?:\s*me)?(?=\s|$)""").find(s) ?: return null
        val restStart = lm.range.last + 1
        val rest = s.substring(restStart)
        fun label(endInRest: Int): String? {
            var l = c.raw.substring(restStart, restStart + endInRest).trim()
            l = l.replace(Regex("""^(?:de|que|pra|para)\s+""", RegexOption.IGNORE_CASE), "").trim()
            return l.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() }
        }
        splitTail(rest, Regex("""(?:^|\s)(?:daqui\s+a|daqui|em|dentro\s+de)\s""")) { parseDuration(it) != null }?.let { (end, tail) ->
            return Cmd.Timer(parseDuration(tail)!!, label(end) ?: "Jarvis")
        }
        splitTail(rest, Regex("""(?:^|\s)(?:amanha\s+|hoje\s+)?(?:as|a|ao|pras|para\s+as)\s""")) { parseTime(it) != null }?.let { (end, tail) ->
            val (h, mi) = parseTime(tail)!!
            return Cmd.Alarm(h, mi, label(end))
        }
        return null
    }

    /** Procura o separador mais à direita cujo resto é válido. Devolve (início do separador, resto). */
    private fun splitTail(s: String, sep: Regex, ok: (String) -> Boolean): Pair<Int, String>? {
        for (m in sep.findAll(s).toList().asReversed()) {
            val tail = s.substring(m.range.last + 1).trim()
            if (tail.isNotEmpty() && ok(tail)) return m.range.first to tail
        }
        return null
    }

    // ---------------- repetição e apelidos ----------------

    /** Comandos que fazem sentido repetir. */
    fun repeatable(c: Cmd?): Boolean = when (c) {
        is Cmd.Global -> c.action == "back"
        is Cmd.Scroll -> !c.toEnd
        is Cmd.Next -> true
        is Cmd.Media -> c.action == "next" || c.action == "previous"
        is Cmd.Volume -> c.mode == "up" || c.mode == "down"
        is Cmd.Brightness -> c.mode == "up" || c.mode == "down"
        is Cmd.Zoom -> true
        else -> false
    }

    private val TIMES = Regex("""^(.+?)\s+(?:mais\s+)?(\d{1,2}|uma|duas|dois|tres|quatro|cinco|seis|sete|oito|nove|dez)\s+vez(?:es)?$""")

    private fun repeatCmd(s: String): Cmd? {
        val t = s.replace(Regex("""\s+"""), " ").trim()
        TIMES.matchEntire(t)?.let { m ->
            val n = parseNumber(m.groupValues[2]) ?: return@let
            val base = parse(m.groupValues[1])
            if (n in 1..10 && repeatable(base)) return if (n == 1) base else Cmd.Repeat(base!!, n)
        }
        val toks = t.split(' ')
        if (toks.size in 2..6) {
            // "volta volta volta", "desce desce", "proxima proxima"
            if (toks.all { it == toks[0] }) parse(toks[0])?.takeIf { repeatable(it) }?.let { return Cmd.Repeat(it, toks.size) }
            // "volta mais uma tela volta" etc. não; mas "pra baixo pra baixo"
            if (toks.size % 2 == 0) {
                val half = toks.size / 2
                val a = toks.subList(0, half).joinToString(" ")
                if (a == toks.subList(half, toks.size).joinToString(" ")) parse(a)?.takeIf { repeatable(it) }?.let { return Cmd.Repeat(it, 2) }
            }
        }
        return null
    }

    private val ALIAS_DEF = Regex("""^(?:salva|salve|salvar|cria|crie|criar|define|defina|adiciona|adicione|guarda|guarde|coloca|coloque)\s+(?:o\s+|um\s+)?apelido\s+(.+?)\s+(?:para|pra|pro|no|na)\s+(?:o\s+|a\s+)?(?:(contato|app|aplicativo)\s+)?(.+)$""")
    private val ALIAS_DEF2 = Regex("""^(?:o\s+|a\s+)?(?:apelido|nome)\s+(.+?)\s+(?:e|significa|quer\s+dizer)\s+(?:o\s+|a\s+)?(?:(contato|app|aplicativo)\s+)?(.+)$""")
    private val ALIAS_DEL = Regex("""^(?:esquece|esqueca|apaga|apague|remove|remova|exclui|exclua|tira)\s+o\s+apelido\s+(.+)$""")

    private fun alias(c: Core): Cmd? {
        val s = c.s
        ALIAS_DEL.find(s)?.let { m -> return Cmd.AliasDel(c.raw.substring(m.groups[1]!!.range.first).trim()) }
        (ALIAS_DEF.find(s) ?: ALIAS_DEF2.find(s))?.let { m ->
            val nick = c.raw.substring(m.groups[1]!!.range.first, m.groups[1]!!.range.last + 1).trim()
            val target = c.raw.substring(m.groups[3]!!.range.first).trim()
            val kind = when (m.groupValues[2]) { "contato" -> "contato"; "app", "aplicativo" -> "app"; else -> "" }
            if (nick.isNotEmpty() && target.isNotEmpty() && nick.split(' ').size <= 4) return Cmd.AliasSet(nick, target, kind)
        }
        return null
    }

    // ---------------- atalhos do usuário ----------------

    private val MACRO_HEAD = Regex("""^(?:(?:cria|crie|criar|faz|faca|fazer)\s+(?:um\s+)?atalho\s+)?(?:quando|sempre\s+que|toda\s+vez\s+que|se)\s+eu\s+(?:disser|dizer|falar|mandar|pedir)\s+""")
    private val MACRO_SEP = Regex("""^(?:(?:voce|vc)\s+)?(?:faz|faca|fazer|executa|execute|executar|entao|e\s+pra|e\s+para|quero\s+que\s+(?:voce\s+)?|e\s+so|isso\s+significa|significa|quer\s+dizer)\s+""")

    /** Chave de comparação de um gatilho (sem "jarvis", "por favor", acentos e pontuação). */
    fun key(input: String): String = core(input)?.let { norm(it.raw) } ?: norm(input)

    private fun macro(c: Core): Cmd? {
        val s = c.s
        Regex("""^(?:esquece|esqueca|esquecer|apaga|apague|apagar|remove|remova|remover|exclui|exclua|excluir|deleta|tira)\s+(?:o\s+)?atalho\s+(?:do\s+|da\s+|de\s+)?(.+)$""").find(s)?.let { m ->
            return Cmd.MacroDel(c.raw.substring(m.groups[1]!!.range.first).trim().trim('"', '“', '”'))
        }
        if (Regex("""^(?:quais\s+(?:sao\s+)?|lista\s+|listar\s+|mostra\s+|mostre\s+|me\s+diz\s+|fala\s+)(?:os\s+|meus\s+|os\s+meus\s+)?atalhos(?:\s+(?:que\s+)?(?:eu\s+)?(?:tenho|criei|salvos))?$""").matches(s)) return Cmd.MacroList
        val head = MACRO_HEAD.find(s) ?: return null
        val restStart = head.range.last + 1
        // 1) separador explícito no texto original: vírgula, dois-pontos ou aspas
        Regex("""^\s*["“]?([^,:"”]{1,60}?)["”]?\s*[,:]\s*(.+)$""").find(c.raw.substring(restStart))?.let { m ->
            val trig = m.groupValues[1].trim(); var body = m.groupValues[2].trim()
            body = body.replace(Regex("""^(?:(?:você|voce|vc)\s+)?(?:faz|faça|faca|fazer|executa|execute)\s+""", RegexOption.IGNORE_CASE), "")
            if (trig.isNotEmpty() && body.isNotEmpty()) return Cmd.MacroSet(trig, body)
        }
        // 2) sem pontuação (reconhecedor de voz): procura a divisão em que o resto é um comando
        val toks = Regex("""\S+""").findAll(s.substring(restStart)).map { it.range.first + restStart }.toList()
        for (k in 1 until toks.size.coerceAtMost(9)) {
            val trig = c.raw.substring(restStart, toks[k]).trim()
            var bodyS = s.substring(toks[k])
            var bodyStart = toks[k]
            MACRO_SEP.find(bodyS)?.let { sep -> bodyStart += sep.range.last + 1; bodyS = s.substring(bodyStart) }
            val body = c.raw.substring(bodyStart).trim()
            if (body.isEmpty()) continue
            val explicitSep = bodyStart != toks[k]
            val isCmd = parse(body)?.let { it !is Cmd.Again && it !is Cmd.MacroSet } == true || parseSequence(body) != null
            if (isCmd || explicitSep) return Cmd.MacroSet(trig, body)
        }
        return null
    }

    private val NUM_LEAD = Regex("""^(?:(toca|toque|tocar|clica|clique|clicar|aperta|aperte|apertar|seleciona|selecione|selecionar|escolhe|escolha|escolher|abre|abra|abrir|vai|va|segura|segure|segurar)\s+)?(?:(?:no|na|o|a|em|pro|pra)\s+)?(?:(numero|item|quadro|quadrado|quadradinho|celula|opcao|rotulo)\s+)?(.+)$""")

    /** "7", "o sete", "número 12", "toca no número 3" → Cmd.Number. Só o número, sem mais nada. */
    private fun bareNumber(s: String): Cmd.Number? {
        val m = NUM_LEAD.find(s.replace(Regex("""\s+"""), " ").trim()) ?: return null
        val verb = m.groupValues[1]
        val noun = m.groupValues[2]
        if (verb.isNotEmpty() && noun.isEmpty()) return null           // "toca no 7" continua sendo toque pelo nome "7"
        val toks = m.groupValues[3].split(' ').filter { it.isNotBlank() }
        if (toks.isEmpty() || toks.size > 4) return null
        if (!toks.all { it.all(Char::isDigit) || isNumWord(it) || it == "e" }) return null
        if (toks.first() == "e" || toks.last() == "e") return null
        val v = wordsToNumber(toks) ?: return null
        if (v != Math.floor(v) || v < 1 || v > 999) return null
        return Cmd.Number(v.toInt(), explicit = noun.isNotEmpty(), long = verb.startsWith("segur"))
    }

    // ---------------- vários comandos numa frase (v1.0.12) ----------------

    private val CONNECTOR = Regex("""\s+(?:e\s+depois|e\s+em\s+seguida|e\s+entao|e\s+ai|e\s+tambem|depois|em\s+seguida|e)\s+""")
    private val CARRY_TAP = Regex("""^(?:em|no|na|nos|nas)\s+(.+)$""")

    /** Comandos "fechados": não carregam texto livre, então é seguro cortar a frase depois deles. */
    private fun closed(c: Cmd): Boolean = when (c) {
        is Cmd.Global, is Cmd.Scroll, is Cmd.Next, is Cmd.Media, is Cmd.Volume, is Cmd.Ringer, is Cmd.Brightness,
        is Cmd.Rotation, is Cmd.Torch, is Cmd.Toggle, is Cmd.ShowAlarms, is Cmd.OpenApp, is Cmd.OpenUrl, is Cmd.Settings,
        is Cmd.Camera, is Cmd.Zoom, is Cmd.Field, is Cmd.Tap, is Cmd.Marks, is Cmd.Undo -> true
        is Cmd.Repeat -> closed(c.cmd)
        is Cmd.Timer -> c.label == "Jarvis"
        is Cmd.Alarm -> c.label == null
        else -> false
    }

    /**
     * "abre o youtube e pesquisa gatos", "volta e abre o whatsapp", "toca em Wi-Fi e depois em Avançado":
     * devolve os comandos em ordem (com o trecho original de cada um) quando TODAS as partes são comandos locais.
     * Só corta depois de um comando fechado; a última parte pode ser qualquer comando. null = não é sequência.
     */
    fun parseSequence(input: String): List<Pair<String, Cmd>>? {
        val c = core(input) ?: return null
        val conns = CONNECTOR.findAll(c.s).toList()
        if (conns.isEmpty() || conns.size > 6) return null
        fun one(text: String, prev: Cmd?): Cmd? {
            parse(text)?.let { return if (it is Cmd.Again) null else it }
            if (prev is Cmd.Tap) CARRY_TAP.find(norm(text))?.let {
                val raw = text.trim().replace(Regex("""^\S+\s+"""), "")
                if (raw.isNotBlank() && raw.split(' ').size <= 6 && !ORDINAL.containsMatchIn(norm(raw))) return Cmd.Tap(raw, prev.long)
            }
            return null
        }
        fun rec(from: Int, prev: Cmd?, depth: Int): List<Pair<String, Cmd>>? {
            if (depth < 4) for (k in conns) {
                if (k.range.first <= from) continue
                val leftRaw = c.raw.substring(from, k.range.first).trim()
                val left = one(leftRaw, prev) ?: continue
                if (!closed(left)) continue
                val tail = rec(k.range.last + 1, left, depth + 1) ?: continue
                return listOf(leftRaw to left) + tail
            }
            val rest = c.raw.substring(from).trim()
            return one(rest, prev)?.let { listOf(rest to it) }
        }
        return rec(0, null, 0)?.takeIf { it.size >= 2 }
    }

    /** Frases só de rolagem ("rola pra baixo", "desce mais um pouco", "pra cima"). */
    private fun scrollDir(s: String): String? {
        val t = s.replace(Regex("""\s+"""), " ").trim()
        val toks = t.split(' ')
        if (toks.size > 8) return null
        val filler = setOf("rola", "rolar", "role", "desce", "descer", "desca", "sobe", "subir", "suba", "vai", "va", "joga", "passa",
            "arrasta", "puxa", "continua", "continuar", "rolando", "descendo", "subindo", "para", "pra", "pro", "baixo", "embaixo", "cima", "direita",
            "esquerda", "lado", "mais", "um", "pouco", "pouquinho", "a", "o", "tela", "pagina", "lista", "la", "ai", "agora", "so", "bem", "de", "novo",
            "isso", "ainda", "outra", "vez", "conversa", "chat", "feed")
        if (toks.any { it !in filler }) return null
        val verb = setOf("rola", "rolar", "role", "desce", "descer", "desca", "sobe", "subir", "suba", "vai", "va", "joga", "passa", "arrasta", "puxa", "continua", "continuar")
        val hasVerb = toks.any { it in verb }
        val down = toks.contains("baixo") || toks.contains("embaixo") || (toks.any { it in setOf("desce", "descer", "desca", "descendo") })
        val up = toks.contains("cima") || toks.any { it in setOf("sobe", "subir", "suba", "subindo") }
        val right = toks.contains("direita")
        val left = toks.contains("esquerda")
        if (!hasVerb && toks.size > 3) return null
        if (!hasVerb && !(down || up || right || left)) return null
        return when {
            right -> "right"
            left -> "left"
            down && !up -> "down"
            up && !down -> "up"
            hasVerb && toks.size <= 3 && (toks.contains("rola") || toks.contains("rolar") || toks.contains("role") || toks.contains("continua")) -> "down"
            else -> null
        }
    }

    /** Lista para a tela "Ver comandos" do app. */
    val HELP = """
NAVEGAÇÃO
• volta / volta mais uma tela • tela inicial / sai do app • apps recentes • app anterior / troca de app
• fecha todos os apps • abre as notificações / fecha as notificações • painel rápido
• tela dividida • bloqueia a tela • tira um print • menu de desligar

ROLAGEM E GESTOS
• rola pra baixo / pra cima / pra direita • desce mais um pouco • vai pro final / pro topo da página
• desce até Configurações avançadas (rola procurando o item)
• próxima / anterior (foto, vídeo, slide) • passa as fotos • dá zoom / tira o zoom

NÚMEROS NA TELA (para tocar em qualquer coisa sem dizer o nome)
• mostra os números → aparece um número em cada item → diga só "sete" (ou "segura o número 7")
• mostra a grade → quadros numerados sobre a tela toda (mapas, fotos, jogos) → "quadro 23"
• esconde os números / esconde a grade

VÁRIOS COMANDOS NUMA FRASE
• volta e abre o WhatsApp • abre o YouTube e pesquisa gatos • liga o Bluetooth e abre o Spotify
• toca em Conexões e depois em Wi‑Fi • volume 30 e brilho 50

TOCAR E DIGITAR (procura o item pelo nome na tela, sem chamar a IA)
• toca em Enviar / clica em Configurações / seleciona Wi‑Fi • segura a mensagem
• mostra onde fica o NFC / onde está o botão de pagar
• digita bom dia / escreve oi tudo bem e envia • acrescenta obrigado
• cola / seleciona tudo / apaga o texto / aperta enter / envia / pode mandar

APPS, SITES E BUSCAS
• abre o WhatsApp / abre a calculadora / volta pro Chrome • abre youtube.com
• pesquisa receita de bolo • pesquisa no Google X • pesquisa X no YouTube • toca Legião no Spotify
• me leva até Cuiabá • pesquisa posto no Maps

MÍDIA E SOM
• pausa / continua / próxima música / música anterior • volume 50 / volume máximo / mais alto / mais baixo
• silencia / tira o mudo • modo silencioso / vibrar / normal

TELA E CONEXÕES
• brilho 70 / brilho máximo / mais brilho / brilho automático • ativa ou trava a rotação
• liga/desliga Wi‑Fi, Bluetooth, NFC, modo avião, localização, dados móveis, economia de energia, não perturbe, modo escuro
• lanterna / desliga a lanterna • abre as configurações de bateria (wifi, som, tela...)

TEMPO E CONTAS
• que horas são • que dia é hoje • alarme às 6 e meia • me acorda às 7 • me lembra de tomar remédio às 8
• timer de 5 minutos • me avisa daqui a 10 minutos • mostra os alarmes
• quanto é 15% de 200 • 25 vezes 4 • raiz quadrada de 81 • 200 mais 10%

APARELHO
• quanto de bateria tem • quanto espaço livre • estou no Wi‑Fi? • versão do Android • que app é esse

CONTATOS (pede confirmação)
• liga para Maria • manda mensagem para João dizendo que já estou chegando • atende / desliga a chamada

CÂMERA
• abre a câmera / câmera frontal • tira uma foto / tira uma selfie

REPETIR, DESFAZER, AJUDA
• volta duas vezes / desce 3 vezes / volta volta volta • mais / mais um pouco (repete a última rolagem ou ajuste)
• desfaz (volume, brilho, Wi‑Fi, lanterna, texto digitado, rolagem…) • ajuda • o que você fez? (histórico)

DITADO
• modo ditado → tudo que você falar é escrito no campo; diga "vírgula", "ponto", "interrogação", "nova linha";
  "apaga a última palavra", "apaga tudo", "envia" (manda e sai) • fim do ditado

APELIDOS
• salva o apelido esposa para o contato Maria Souza → "liga pra esposa" • apelido banco é o app Itaú → "abre o banco"

ATALHOS SEUS
• quando eu disser bom dia, abre o Spotify e volume 30 • quais são meus atalhos • esquece o atalho bom dia

REPETIR E PARAR
• de novo / repete • parar (interrompe) • tchau (desliga a escuta)

Tudo que não estiver aqui vai para o Claude, que vê a tela e resolve em vários passos.
""".trimIndent()
}
