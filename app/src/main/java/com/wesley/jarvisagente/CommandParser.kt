package com.wesley.jarvisagente

import java.text.Normalizer
import java.util.Locale

/**
 * Comandos que o aparelho resolve sozinho (sem chamar modelo, em milissegundos).
 * Este arquivo é Kotlin puro (sem Android) para poder ser testado fora do aparelho.
 */
sealed class Cmd {
    data class Global(val action: String) : Cmd()          // back, home, recents, notifications, close_shade, quick_settings, lock, screenshot, split, power, prev_app, close_all, hide_keyboard, clear_notifications
    data class Scroll(val dir: String, val toEnd: Boolean = false) : Cmd()
    data class ScrollTo(val target: String, val up: Boolean) : Cmd()
    data class Next(val forward: Boolean, val kind: String) : Cmd()   // kind: auto | photo | track | video
    data class Media(val action: String) : Cmd()           // play_pause, play, pause, next, previous
    data class Volume(val mode: String, val value: Int = -1) : Cmd()  // up, down (value>0 = quanto), set, max, min, mute, unmute
    data class Ringer(val mode: String) : Cmd()            // silent, vibrate, normal
    data class Brightness(val mode: String, val value: Int = -1) : Cmd() // up, down (value>0 = quanto), set, max, min, auto
    data class Rotation(val on: Boolean) : Cmd()
    data class Torch(val on: Boolean) : Cmd()
    data class Toggle(val what: String, val on: Boolean) : Cmd()  // wifi, bluetooth, nfc, airplane, location, data, saver, dnd, dark, hotspot
    data class Info(val kind: String) : Cmd()              // time, date, battery, storage, network, android, app
    data class Calc(val expr: String, val value: Double) : Cmd()
    data class Alarm(val hour: Int, val minute: Int, val label: String?) : Cmd()
    data class Timer(val seconds: Int, val label: String) : Cmd()
    object ShowAlarms : Cmd()
    /** app = disse "app"/"aplicativo": nunca é um item da tela com esse nome. */
    data class OpenApp(val name: String, val app: Boolean = false) : Cmd() {
        override fun toString() = "OpenApp(name=$name${if (app) ", app=true" else ""})"
    }
    data class OpenUrl(val url: String) : Cmd()
    data class Navigate(val dest: String) : Cmd()
    data class MapSearch(val q: String) : Cmd()
    data class WebSearch(val q: String, val engine: String) : Cmd()   // google, youtube, spotify, smart
    data class Settings(val key: String) : Cmd()                      // ... + network, about (novos; o router abre as Configurações gerais se não conhecer)
    data class Tap(val target: String, val long: Boolean = false) : Cmd()
    data class Highlight(val target: String) : Cmd()
    data class Type(val text: String, val submit: Boolean, val append: Boolean) : Cmd()
    data class Field(val action: String) : Cmd()           // paste, select_all, clear, enter, send, clear_all, del_word, del_sentence, copy, copy_all, cut, newline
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
    // --- v1.0.17 ---
    /** "fecha o YouTube", "sai do WhatsApp": só vale para o app que está na frente (senão o Claude decide). */
    data class CloseApp(val name: String) : Cmd()
    /** "aumenta", "abaixa um pouco" sem dizer o quê: o mesmo ajuste de agora há pouco, ou o som se algo está tocando. */
    data class Level(val up: Boolean, val value: Int = -1) : Cmd()
    // --- v1.0.18 ---
    /** O registro do Jarvis: to = app dito ("claude"); null = o Android pergunta para onde; copy = só copia. */
    data class ShareLog(val to: String?, val copy: Boolean = false) : Cmd()
    /** Fala que não pede nada: thanks ("obrigado"), ok ("beleza"), wait ("espera"), call ("oi Jarvis"), quiet ("cala a boca"). */
    data class Nop(val kind: String) : Cmd()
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
    fun norm(s: String): String = soft(s).replace(WS, " ").trim()

    /** Regex compiladas uma vez só (o parse roda a cada frase). */
    private val RX = java.util.concurrent.ConcurrentHashMap<String, Regex>()
    private fun rx(p: String): Regex = RX.getOrPut(p) { Regex(p) }
    private fun rxi(p: String): Regex = RX.getOrPut("(?i)$p") { Regex(p, RegexOption.IGNORE_CASE) }
    private val WS = Regex("""\s+""")

    private val LEAD1 = setOf("jarvis", "ei", "oi", "ok", "ola", "entao", "agora", "ai", "bom", "beleza", "e", "hey", "alo", "oh", "pode", "voce", "vc", "consegue", "poderia")
    /** Começos de frase que não mudam o pedido ("você poderia…", "eu queria…", "faz favor de…"). Os mais longos primeiro. */
    private val LEAD_SEQS: List<List<String>> = listOf(
        "eu queria que voce", "eu quero que voce", "eu preciso que voce", "eu gostaria que voce", "queria que voce", "quero que voce",
        "preciso que voce", "gostaria que voce", "sera que da pra", "sera que da para", "sera que voce pode", "sera que voce consegue",
        "me faz um favor", "faz o favor de", "faca o favor de", "faz favor de", "faz um favor", "faca um favor", "e ai jarvis",
        "eu gostaria de", "gostaria de", "eu queria", "eu quero", "eu preciso", "queria", "quero", "preciso",
        "voce pode", "voce poderia", "vc pode", "ce pode", "voce consegue", "sera que", "da pra", "da para", "tem como",
        "por favor", "por gentileza", "o jarvis", "oh jarvis", "ei jarvis", "oi jarvis", "ola jarvis", "ok jarvis", "fala jarvis",
        "hey jarvis", "alo jarvis"
    ).map { it.split(' ') }.sortedByDescending { it.size }
    /** Introduções de pergunta, tiradas só quando vem uma palavra interrogativa depois ("você sabe que horas são"). */
    private val ASK_SEQS: List<List<String>> = listOf(
        "voce sabe me dizer", "sabe me dizer", "voce pode me dizer", "pode me dizer", "eu queria saber", "queria saber", "quero saber",
        "voce sabe", "sabe", "saber", "me diz", "me diga", "me fala", "me fale", "me informa", "diz", "diga", "fala", "fale", "informa",
        "diz pra mim", "fala pra mim", "diga pra mim", "me diz ai", "me fala ai"
    ).map { it.split(' ') }.sortedByDescending { it.size }
    private val LEAD2 = setOf("por favor", "fala jarvis", "ok jarvis", "ei jarvis", "da pra", "tem como", "sera que")
    private val QWORDS = setOf("que", "qual", "quais", "quanto", "quanta", "quantos", "quantas", "como", "onde", "quando", "se", "quem")
    private val ME_NEXT = setOf("mostra", "mostre", "mostra", "mostrar", "diz", "diga", "fala", "fale", "abre", "abra", "passa", "coloca", "bota", "poe", "da")
    private val TRAIL1 = setOf("jarvis", "ai", "agora", "rapidinho", "ja", "la", "aqui", "ali", "porfavor", "ne", "viu", "ta", "mesmo")
    private val THANKS = setOf("obrigado", "obrigada", "valeu", "brigado", "brigada")
    private val ART_BEFORE_NAME = setOf("o", "a", "no", "na", "pro", "pra", "do", "da", "ao", "para")
    private val TRAIL2 = setOf("por favor", "pra mim", "para mim", "pra gente", "para gente", "ai agora", "agora ai", "por gentileza", "faz favor", "fazendo favor")
    private val END_PUNCT = Regex("""[?!]+$""")
    private val POLITE_TAIL = Regex("""(?:\s+jarvis)+\s*$""", RegexOption.IGNORE_CASE)
    /** Verbos depois dos quais "jarvis" é só vocativo ("abre jarvis o whatsapp", "liga jarvis a lanterna"). */
    private val INNER_JARVIS_VERBS = setOf("abre", "abra", "abrir", "liga", "ligar", "desliga", "desligar", "volta", "voltar", "fecha", "fechar",
        "aumenta", "diminui", "abaixa", "sobe", "desce", "rola", "mostra", "coloca", "bota", "poe", "ativa", "desativa", "tira", "pausa",
        "apaga", "acende", "vai", "toca", "clica", "entra", "inicia", "trava", "bloqueia")

    /** Trecho útil da frase (sem "jarvis", "por favor", "aí"...), em texto original e em texto normalizado, com os mesmos índices. */
    private class Core(val raw: String, val s: String, val start: Int, val full: String, val endPunct: String = "")

    private val TOKEN = Regex("""\S+""")

    private fun core(input: String): Core? {
        var r = input.trim().trimEnd('.', '!', '?', ',', ';', ':').trim()
        if (r.isEmpty()) return null
        // "abre jarvis o whatsapp": o "jarvis" logo depois do verbo é vocativo
        run {
            val toks = TOKEN.findAll(soft(r)).map { it.range }.toList()
            if (toks.size >= 3) {
                val s0 = soft(r)
                val w0 = s0.substring(toks[0].first, toks[0].last + 1)
                val w1 = s0.substring(toks[1].first, toks[1].last + 1)
                if (w1 == "jarvis" && w0 in INNER_JARVIS_VERBS) r = r.substring(0, toks[1].first) + r.substring(toks[2].first)
            }
        }
        val s = soft(r)
        val toks = TOKEN.findAll(s).map { it.range }.toList()
        if (toks.isEmpty()) return null
        fun w(k: Int) = s.substring(toks[k].first, toks[k].last + 1)
        fun seqAt(k: Int, seqs: List<List<String>>, end: Int): Int {
            for (q in seqs) {
                if (k + q.size - 1 > end) continue
                if (q.indices.all { w(k + it) == q[it] }) return q.size
            }
            return 0
        }
        var i = 0
        var j = toks.size - 1
        while (i <= j) {
            // "é o número dois": o "é" (verbo) não é o conectivo "e"
            if (w(i) == "e" && r.substring(toks[i].first, toks[i].last + 1).lowercase() == "é") break
            val n = seqAt(i, LEAD_SEQS, j)
            if (n > 0 && i + n <= j) { i += n; continue }
            val qn = seqAt(i, ASK_SEQS, j)
            if (qn > 0 && i + qn <= j && w(i + qn) in QWORDS) { i += qn; continue }
            if (w(i) in LEAD1 && i < j) { i++; continue }
            if (w(i) in LEAD1 && i == j && w(i) == "jarvis") { i++; continue }
            if (i + 1 <= j && (w(i) + " " + w(i + 1)) in LEAD2) { i += 2; continue }
            if (i + 1 <= j && w(i) == "me" && w(i + 1) in ME_NEXT) { i++; continue }
            break
        }
        while (j >= i) {
            // "abre o Jarvis" (o app): "jarvis" depois de artigo não é vocativo
            if (w(j) == "jarvis" && j - 1 >= i && w(j - 1) in ART_BEFORE_NAME) break
            // "abre o whatsapp, obrigado" (mas "acrescenta obrigado" fica)
            if (w(j) in THANKS && j - i >= 2 && w(j - 1) !in setOf("dizendo", "falando", "escrito", "que", "digita", "digite", "escreve", "escreva", "acrescenta", "um", "muito", "e", "texto")) { j--; continue }
            if (w(j) in TRAIL1) { j--; continue }
            if (j - 1 >= i && (w(j - 1) + " " + w(j)) in TRAIL2) { j -= 2; continue }
            break
        }
        if (i > j) return null
        val a = toks[i].first
        val b = toks[j].last + 1
        return Core(r.substring(a, b), s.substring(a, b), a, r, if (POLITE_TAIL.containsMatchIn(input.trim().trimEnd('.', '!', '?'))) "" else END_PUNCT.find(input.trim())?.value ?: "")
    }

    /** Resultado de um casamento: pega os grupos no texto ORIGINAL (com acentos e maiúsculas). */
    private class M(val c: Core, val m: MatchResult) {
        fun g(i: Int): String {
            val gr = m.groups[i] ?: return ""
            return c.raw.substring(gr.range.first, gr.range.last + 1).replace("\"", "").replace("“", "").replace("”", "").trim()
        }
        fun s(i: Int): String = m.groups[i]?.value?.trim() ?: ""
        fun has(i: Int): Boolean = m.groups[i] != null && m.groups[i]!!.value.isNotBlank()
        /** Grupo estendido até o fim da frase original (não corta "agora", "aí" de textos a digitar). */
        fun gTail(i: Int): String {
            val gr = m.groups[i] ?: return ""
            val from = c.start + gr.range.first
            val txt = c.full.substring(from).replace(POLITE_TAIL, "").trim().trim('"', '“', '”', '\'')
            return if (txt.isNotEmpty()) txt + c.endPunct else txt
        }
    }

    private const val F = """(?:\s+(?:ai|la|aqui|ali|pra mim|para mim|agora|por favor|rapidinho|ja|pra gente|para gente|entao))*"""
    private const val ART = """(?:\s+(?:o|a|os|as|um|uma))?"""
    private const val SETV = """coloca|coloque|colocar|poe|por|bota|botar|deixa|deixar|ajusta|ajustar|muda|mudar|define|definir|aumenta|aumentar|diminui|diminuir|abaixa|abaixar|baixa|baixar|sobe|subir|reduz|reduzir|reduza|configura|configurar|regula|regular|altera|alterar"""
    private const val MORE = """(?:\s+(?:mais|um\s+pouco|um\s+pouquinho|so\s+um\s+pouco|so\s+um\s+pouquinho|bem))*"""
    private const val OFX = """(?:\s+(?:da\s+musica|do\s+video|da\s+midia|do\s+celular|do\s+tablet|do\s+som|do\s+audio))?"""
    private const val ENDV = """rola|rolar|role|vai|va|ir|desce|descer|desca|leva|joga"""
    private const val RINGV = """coloca|coloque|colocar|poe|por|bota|botar|deixa|deixar|ativa|ative|ativar|liga|ligar|muda|mudar|entra|entrar|passa|passar"""
    private const val DEV = """(?:\s+(?:o\s+)?(?:celular|telefone|tablet|aparelho))?(?:\s+(?:no|em|o|pra|para|pro))?"""
    private const val ALARMV = """coloca|coloque|cria|crie|poe|bota|define|programa|liga|marca|marque|faz|faca|colocar|criar|definir|programar|ligar|marcar|fazer|configura|configurar|ajusta|ajustar|adiciona|adicionar|adicione|bota|botar"""
    private const val MSGHEAD = """(?:manda|mande|mandar|envia|envie|enviar|escreve|escreva)(?:\s+(?:uma|um))?\s+(?:mensagem|msg|zap|whats|whatsapp|recado|texto)(?:\s+(?:no|pelo)\s+(?:whatsapp|zap|whats))?\s+(?:para|pra|pro|ao|a)\s+"""

    // ---------------- respostas sim/não (para confirmações pendentes) ----------------

    private val YES = Regex("""^(?:sim|pode|claro|confirmo|confirma|confirmar|confirmado|isso|ok|okay|beleza|blz|manda|envia|positivo|afirmativo|correto|exato|bora|yes|faz|faca|liga|com certeza)(?:\s+(?:sim|pode|por favor|jarvis|ai|agora|mandar|manda|enviar|envia|ligar|liga|fazer|faz|isso|mesmo|claro|ir|vai|certeza|ja|confirmo|ok|pode|senhor|senhora|a mensagem|o envio|a ligacao))*$""")
    private val NO = Regex("""^(?:(?:nao|negativo|cancela|cancelar|cancelado|esquece|nunca|nem)(?:\s+\S+){0,4}|(?:para|pare|parar)(?:\s+(?:jarvis|ai|tudo|com isso|por favor|isso))?|deixa(?:\s+(?:pra la|para la|quieto|assim|isso|pra depois|para depois))?|(?:melhor|agora|ainda|pode|manda|liga|envia)\s+nao|de\s+jeito\s+nenhum|nem\s+pensar)$""")

    /** true = sim, false = não, null = outra coisa. */
    fun answer(input: String): Boolean? {
        val s = norm(input).replace(rx("""^(?:jarvis\s+)+"""), "").replace(rx("""(?:\s+jarvis)+$"""), "")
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

    /** "vinte e cinco" → 25, "1 mil" → 1000, "45" → 45. (Tolerante: soma o que vier; para número solto use strictNumber.) */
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

    private val UNIT_W = setOf("um", "uma", "dois", "duas", "tres", "quatro", "cinco", "seis", "sete", "oito", "nove")
    private val TEEN_W = setOf("dez", "onze", "doze", "treze", "quatorze", "catorze", "quinze", "dezesseis", "dezasseis", "dezessete", "dezoito", "dezenove")
    private val TENS_W = setOf("vinte", "trinta", "quarenta", "cinquenta", "sessenta", "setenta", "oitenta", "noventa")
    private val HUND_W = setOf("cento", "duzentos", "duzentas", "trezentos", "trezentas", "quatrocentos", "quinhentos", "seiscentos", "setecentos", "oitocentos", "novecentos")

    /**
     * Número inteiro com gramática estrita: um só token de algarismos, ou por extenso bem formado
     * ("vinte e três", "cento e dez", "dois mil e vinte"). "um dois três", "dois dois", "7 e 15", "25 12" → null.
     */
    fun strictNumber(tokens: List<String>): Int? {
        val t = tokens.filter { it.isNotBlank() }
        if (t.isEmpty()) return null
        if (t.size == 1 && t[0].all(Char::isDigit)) return t[0].takeIf { it.length <= 9 }?.toInt()
        if (t.size == 1 && t[0] == "zero") return 0
        var i = 0
        fun peek(k: Int = 0) = t.getOrNull(i + k)
        fun below1000(): Int? {
            val w = peek() ?: return null
            if (w == "cem") { i++; return 100 }
            var v = 0
            if (w in HUND_W) {
                v = NUMW[w]!!; i++
                if (peek() == "e" && (peek(1) in TENS_W || peek(1) in TEEN_W || peek(1) in UNIT_W)) i++ else return v
            }
            val x = peek() ?: return if (v > 0) v else null
            when (x) {
                in TENS_W -> {
                    v += NUMW[x]!!; i++
                    if (peek() == "e" && peek(1) in UNIT_W) { i++; v += NUMW[peek()!!]!!; i++ }
                }
                in TEEN_W, in UNIT_W -> { v += NUMW[x]!!; i++ }
                else -> return if (v > 0) v else null
            }
            return v
        }
        var total: Int
        if (peek() == "mil") { total = 1000; i++ }
        else {
            val a = if (peek()?.all(Char::isDigit) == true && peek(1) == "mil") { i++; t[i - 1].toIntOrNull() } else below1000()
            if (a == null) return null
            if (peek() == "mil") { total = a * 1000; i++ } else { return if (i == t.size) a else null }
        }
        if (i == t.size) return total
        if (peek() == "e") i++
        val b = below1000() ?: return null
        return if (i == t.size) total + b else null
    }

    /** Porcentagem falada para volume/brilho: número estrito de 0 a 100 ("50", "cinquenta", "5 0" → null). */
    private fun pct(text: String): Int? = strictNumber(norm(text).split(' ').filter { it.isNotBlank() && it != "%" && it != "por" && it != "cento" })?.takeIf { it in 0..100 }

    fun parseNumber(text: String): Int? {
        val toks = norm(text).split(' ').filter { it.isNotBlank() && it != "%" && it != "por" && it != "cento" }
        return wordsToNumber(toks)?.let { if (it > Int.MAX_VALUE || it < Int.MIN_VALUE) null else it.toInt() }
    }

    // ---------------- horário e duração ----------------

    private val PERIODS = listOf(
        "da manha" to "m", "de manha" to "m", "pela manha" to "m", "da tarde" to "t", "de tarde" to "t", "a tarde" to "t",
        "da noite" to "n", "de noite" to "n", "a noite" to "n", "da madrugada" to "d", "de madrugada" to "d"
    )

    /** "7", "7 30", "7h30", "19:30", "sete e meia", "meio dia e meia", "quinze pras oito", "10 da noite" → (h, m) */
    fun parseTime(textSoft: String): Pair<Int, Int>? {
        var t = " " + textSoft.lowercase(Locale.ROOT).replace(rx("""(\d)h(\d)"""), "$1 $2").replace(rx("""(\d)h\b"""), "$1")
            .replace(rx("""(\d)\s*min\b"""), "$1") + " "
        t = t.replace(rx("""\s+"""), " ")
        for (w in listOf(" horas ", " hora ", " hs ", " h ", " min ", " minutos ", " minuto ", " em ponto ", " certinho ", " certo ")) t = t.replace(w, " ")
        var period = ""
        for ((p, k) in PERIODS) if (t.contains(" $p ")) { period = k; t = t.replace(" $p ", " ") }
        t = t.trim().replace(rx("""\s+"""), " ")
        if (t.isEmpty()) return null
        // "quinze pras oito", "dez para as seis", "cinco pro meio dia"
        rx("""^(.+?) (?:pras|pra as|para as|pro|para o|pra o|para|pra) (.+)$""").matchEntire(t)?.let { mm ->
            val before = strictNumber(mm.groupValues[1].split(' '))
            val hp = parseTime(mm.groupValues[2] + (if (period.isNotEmpty()) " " + PERIODS.first { it.second == period }.first else ""))
            if (before != null && before in 1..30 && hp != null) {
                val tot = (hp.first * 60 + hp.second - before + 1440) % 1440
                return tot / 60 to tot % 60
            }
        }
        var h: Int
        var m = 0
        var rest: String
        when {
            t == "meio dia" || t.startsWith("meio dia ") || t == "meiodia" -> { h = 12; rest = t.removePrefix("meio dia").removePrefix("meiodia").trim() }
            t == "meia noite" || t.startsWith("meia noite ") -> { h = 0; rest = t.removePrefix("meia noite").trim() }
            else -> {
                val parts = t.split(" e ", limit = 2)
                val hourTokens = parts[0].split(' ').filter { it.isNotBlank() }
                if (hourTokens.size == 2 && hourTokens.all { it.all(Char::isDigit) }) {
                    h = hourTokens[0].toIntOrNull() ?: return null; m = hourTokens[1].toIntOrNull() ?: return null
                    if (hourTokens[1].length != 2) return null
                } else {
                    h = strictNumber(hourTokens) ?: return null
                }
                rest = if (parts.size == 2) "e " + parts[1].trim() else ""
            }
        }
        if (rest.isNotEmpty()) {
            if (!rest.startsWith("e ")) return null
            val mt = rest.removePrefix("e ").trim()
            m = when (mt) {
                "meia" -> 30
                "quinze" -> 15
                else -> strictNumber(mt.split(' ')) ?: return null
            }
        }
        when (period) {
            "t", "n" -> if (h in 1..11) h += 12 else if (h == 12 && period == "n") h = 0
            "d" -> if (h == 12) h = 0
        }
        if (h !in 0..23 || m !in 0..59) return null
        return h to m
    }

    /** "5 minutos", "um minuto e meio", "meia hora", "1h30", "1 hora e 20 minutos", "30 segundos", "uns 10 minutinhos" → segundos */
    fun parseDuration(textSoft: String): Int? {
        var t = " " + textSoft.lowercase(Locale.ROOT)
            .replace(rx("""(\d+)\s*h\s*(\d+)\s*(?:min|m)?\b"""), "$1 horas e $2 minutos")
            .replace(rx("""(\d+)\s*min\s*(\d+)\s*s?\b"""), "$1 minutos e $2 segundos")
            .replace(rx("""(\d)(h|min|s)\b"""), "$1 $2").replace(rx("""\s+"""), " ").trim() + " "
        t = t.replace(rx(""" (minutinhos?) """), " minutos ").replace(rx(""" (segundinhos?) """), " segundos ").replace(rx(""" (horinhas?) """), " horas ")
        t = t.replace(rx("""^ (?:uns|umas|cerca de|mais ou menos|tipo|aproximadamente|uns) """), " ")
        t = t.replace(" meia hora ", " 30 minutos ").replace(" uma hora e meia ", " 90 minutos ").replace(Regex("""^ hora e meia """), " 90 minutos ")
            .replace(" meio minuto ", " 30 segundos ")
        // "1 minuto e 30" → segundos; "1 hora e 20" → minutos
        t = t.replace(rx("""(minutos?|min) e (?!mei[oa] )(\d+|[a-z]+(?: e [a-z]+)?) $"""), "$1 e $2 segundos ")
        t = t.replace(rx("""(horas?|h) e (?!mei[oa] )(\d+|[a-z]+(?: e [a-z]+)?) $"""), "$1 e $2 minutos ")
        var total = 0L
        var any = false
        val re = rx("""((?:\d+|[a-z]+)(?:\s+e\s+(?:\d+|[a-z]+))*)\s+(segundos?|seg|minutos?|min|horas?|h)(\s+e\s+meio|\s+e\s+meia)?""")
        val matches = re.findAll(t).toList()
        if (matches.isEmpty()) return null
        // tudo que não for casado tem de ser "e" ou vazio
        val leftover = re.replace(t, " ").replace(rx("""\b(e|de|por|durante)\b"""), " ").trim()
        if (leftover.isNotEmpty()) return null
        for (mm in matches) {
            val n = wordsToNumber(mm.groupValues[1].split(' ').filter { it.isNotBlank() }) ?: return null
            val unit = mm.groupValues[2]
            val mult = when { unit.startsWith("seg") -> 1; unit.startsWith("min") -> 60; else -> 3600 }
            if (n > 1_000_000) return null
            total += (n * mult).toLong()
            if (mm.groupValues[3].isNotBlank()) total += mult / 2
            any = true
        }
        return if (any && total in 1..(99L * 3600)) total.toInt() else null
    }

    // ---------------- calculadora ----------------

    private fun calcNorm(raw: String): String? {
        var s = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(rx("""\p{M}+"""), "")
        s = s.replace("×", " * ").replace("÷", " / ")
        repeat(3) { s = s.replace(rx("""(\d)\.(\d{3})(?!\d)"""), "$1$2") }
        s = s.replace(rx("""(\d),(\d)"""), "$1.$2")
        s = s.replace(rx("""r\$\s*"""), " ")
        s = s.replace("%", " % ").replace("+", " + ").replace("*", " * ").replace("/", " / ").replace("^", " ^ ")
            .replace("(", " ( ").replace(")", " ) ")
        s = s.replace(rx("""(?<=\d)\s*-\s*(?=\d)"""), " - ")
        s = s.replace(rx("""(?<=\d)\s*x\s*(?=\d)"""), " * ")
        s = s.replace(rx("""[^a-z0-9.%+\-*/^() ]"""), " ")
        s = s.replace(rx("""\b(?:reais|real|dolares|dolar|euros|euro|pila|contos|centavos)\b"""), " ")
        s = s.replace(rx("""\b(?:elevado\s+)?ao\s+quadrado\b"""), " ^ 2 ").replace(rx("""\b(?:elevado\s+)?ao\s+cubo\b"""), " ^ 3 ")
        return s.replace(rx("""\s+"""), " ").trim()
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
            eat("a") || eat("o")
            if (eat("raiz", "quadrada", "de") || eat("raiz", "de") || eat("raiz", "quadrada")) { ops++; return unary()?.let { Math.sqrt(it) } }
            if (eat("dobro", "de") || eat("dobro", "do") || eat("dobro", "da")) { ops++; return unary()?.let { it * 2 } }
            if (eat("triplo", "de") || eat("triplo", "do") || eat("triplo", "da")) { ops++; return unary()?.let { it * 3 } }
            if (eat("metade", "de") || eat("metade", "do") || eat("metade", "da")) { ops++; return unary()?.let { it / 2 } }
            if (eat("(")) { val v = expr() ?: return null; if (!eat(")")) return null; return v }
            val n = number() ?: return null
            if (eat("%") || eat("por", "cento")) {
                if (eat("de") || eat("do") || eat("da") || eat("sobre")) {
                    ops++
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
                if (p.toDoubleOrNull() != null) {
                    if (toks.isNotEmpty()) break
                    toks.add(p); i++
                    // "2 mil", "1 milhão"
                    while (peek() == "mil" || peek() == "milhao" || peek() == "milhoes") { toks.add(peek()!!); i++ }
                    break
                }
                if (isNumWordStatic(p) || (p == "e" && toks.isNotEmpty() && peek(1)?.let { isNumWordStatic(it) && it.toDoubleOrNull() == null } == true && toks.last().toDoubleOrNull() == null)) {
                    toks.add(p); i++
                } else break
            }
            val v = wordsToNumber(toks)
            if (v == null) i = start
            return v
        }
    }

    private fun isNumWordStatic(t: String) = isNumWord(t)

    private val CALC_PREFIX = Regex("""^(?:jarvis\s+)?(?:(?:me\s+)?(?:diz|diga|fala|fale)\s+)?(?:quanto\s+(?:que\s+)?(?:e|da|fica|faz|sao|seria|vale)|qual\s+(?:e\s+)?(?:o\s+resultado\s+de|o\s+valor\s+de|o\s+resultado\s+da\s+conta|a|o)?|calcula|calcule|calcular|faz\s+a\s+conta(?:\s+de)?|faca\s+a\s+conta(?:\s+de)?|conta)\s+""")

    private val URL_RE = Regex("""^(?:https?://)?[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:com|net|org|br|io|app|dev|gov|edu|tv|me|ai|co)(?:\.[a-z]{2})?(?:/\S*)?$""")
    private val PHONE_LIKE = Regex("""\d{4,}-\d{3,}|\d{3,}-\d{4,}""")
    private val DATE_LIKE = Regex("""(?<![\d.,])\d{1,2}/\d{1,2}(?:/\d{2,4})?(?![\d.,])|\d{4}-\d{1,2}-\d{1,2}|\d{1,2}-\d{1,2}-\d{2,4}""")

    fun calc(raw: String): Cmd.Calc? {
        var s = calcNorm(raw) ?: return null
        val before = s
        s = s.replace(CALC_PREFIX, "")
        // sem "quanto é/calcula" na frente, "99999-1234" (telefone), "78000-000" (CEP) e "25/12" (data) não são conta
        if (s == before && (PHONE_LIKE.containsMatchIn(raw) || DATE_LIKE.containsMatchIn(raw))) return null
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

    private val TARGET_PREFIX = Regex("""^(?:(?:o|a|os|as|um|uma|no|na|em|ali|aqui)\s+)*(?:(?:botao|botaozinho|opcao|item|link|icone|aba|menu|campo|palavra|texto|tecla|caixa\s+de\s+selecao|caixinha|escrito|onde\s+(?:esta|ta)\s+escrito|onde\s+diz)\s+(?:de\s+|do\s+|da\s+)?(?:(?:que\s+diz|que\s+(?:esta|ta)\s+escrito|chamad[oa]|escrito)\s+)?)?""")

    private val GENERIC = Regex("""^(?:(?:a|o)\s+)?(?:conversa|chat|grupo|contato|anuncio|produto|video|foto|imagem|musica|playlist|album|pasta|arquivo|perfil|pagina|post|publicacao|noticia|email|mensagem|guia)\s+(?:do|da|de|dos|das|com\s+o|com\s+a|com)\s+""")

    /** "o botão Enviar" → "enviar" (normalizado). */
    fun cleanTarget(target: String): String {
        var t = norm(target)
        t = t.replace(TARGET_PREFIX, "").trim()
        t = t.replace(rx("""\s+(?:ai|ali|aqui|la|agora|na tela|da tela|em cima|embaixo|pra mim|para mim)$"""), "").trim()
        val g = t.replace(GENERIC, "").trim()
        if (g in setOf("voz", "audio", "video", "perfil", "capa", "fundo", "texto")) return t
        return if (g.length >= 2) g else t
    }

    /** Grafias que o reconhecedor separa ou junta ("wifi" × "Wi-Fi", "e-mail" × "email"). */
    private fun canon(s: String): String = (" $s ").replace(" wi fi ", " wifi ").replace(" e mail ", " email ").replace(" whats app ", " whatsapp ")
        .replace(" you tube ", " youtube ").replace(" bluetooth ", " bluetooth ").trim()

    /** Singular aproximado de uma palavra em português ("conexoes" → "conexao", "sons" → "som", "notificacoes" → "notificacao");
     *  verbo no infinitivo vira a forma falada ("pesquisar" → "pesquisa", "compartilhar" → "compartilha"). */
    private fun stem(w: String): String {
        val s = when {
            w.length <= 3 -> w
            w.endsWith("oes") || w.endsWith("aes") -> w.dropLast(3) + "ao"
            w.endsWith("ais") -> w.dropLast(3) + "al"
            w.endsWith("eis") -> w.dropLast(3) + "el"
            w.endsWith("ns") -> w.dropLast(2) + "m"
            w.endsWith("res") || w.endsWith("zes") || w.endsWith("ses") -> w.dropLast(2)
            w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }
        return if (s.length >= 5 && (s.endsWith("ar") || s.endsWith("er") || s.endsWith("ir"))) s.dropLast(1) else s
    }

    /** Palavras que invertem ou tornam perigoso o sentido de um rótulo: só casam se o alvo falado também as tiver. */
    private val LABEL_NEG = setOf("nao", "deixar", "parar", "cancelar", "remover", "excluir", "apagar", "deletar", "desinstalar", "sair",
        "bloquear", "denunciar", "desativar", "desligar", "descartar", "desfazer", "silenciar", "arquivar")

    /** Apelidos de ícones comuns: o que a pessoa fala → rótulos de acessibilidade usuais. */
    /** Cada app chama a busca de um jeito: "Pesquisar no YouTube", "Pesquise configurações" (Android 17), "Buscar", "Procurar". */
    private val SEARCH_WORDS = listOf("pesquisar", "pesquisa", "pesquise", "buscar", "busca", "busque", "procurar", "procure", "search")

    private val ICON_ALIASES = mapOf(
        "lupa" to SEARCH_WORDS,
        "pesquisar" to SEARCH_WORDS, "pesquisa" to SEARCH_WORDS, "buscar" to SEARCH_WORDS, "busca" to SEARCH_WORDS, "procurar" to SEARCH_WORDS,
        "barra de pesquisa" to SEARCH_WORDS, "campo de pesquisa" to SEARCH_WORDS, "barra de busca" to SEARCH_WORDS, "campo de busca" to SEARCH_WORDS,
        "tres pontinhos" to listOf("mais opcoes", "opcoes", "more options", "menu"),
        "tres pontos" to listOf("mais opcoes", "opcoes", "more options", "menu"),
        "menu" to listOf("mais opcoes", "abrir menu", "menu de navegacao", "abrir gaveta de navegacao"),
        "x" to listOf("fechar", "close"),
        "xis" to listOf("fechar", "close"),
        "engrenagem" to listOf("configuracoes", "ajustes", "settings"),
        "casinha" to listOf("inicio", "pagina inicial", "home"),
        "sininho" to listOf("notificacoes", "notificacao"),
        "coracao" to listOf("curtir", "gostei", "like"),
        "clipe" to listOf("anexar", "anexo"),
        "setinha" to listOf("voltar", "navegar para cima"),
        "seta" to listOf("voltar", "navegar para cima")
    )

    /** Pontuação 0..100 de quanto um rótulo da tela combina com o alvo falado. */
    fun matchScore(targetNorm: String, labelRaw: String): Int {
        val label0 = canon(norm(labelRaw))
        val t = canon(targetNorm)
        if (t.isEmpty() || label0.isEmpty()) return 0
        if (label0 == t) return 100
        // "Inscrever-se", "Lembrar-me": o pronome colado não conta
        val label = label0.replace(rx("""\s+(?:se|me)$"""), "").ifEmpty { label0 }
        if (label == t) return 100
        val lt = label.split(' ')
        val tt = t.split(' ')
        // rótulo com "não", "deixar de", "excluir"... que o alvo não tem: nunca é o mesmo botão
        if (lt.any { it in LABEL_NEG && it !in tt && stem(it) !in tt.map(::stem) }) return 0
        var best = base(t, label, lt, tt)
        if (best >= 88) return best
        // singular × plural ("conexão" × "Conexões", "som" × "Sons e vibração")
        val ls = lt.map(::stem); val ts = tt.map(::stem)
        val lsj = ls.joinToString(" "); val tsj = ts.joinToString(" ")
        if (lsj == tsj) best = maxOf(best, 95)
        else if (tsj.length >= 3 && (lsj.startsWith("$tsj ") || lsj.endsWith(" $tsj"))) best = maxOf(best, 84)
        else if (tsj.length >= 3 && (" $lsj ").contains(" $tsj ")) best = maxOf(best, 74)
        // "enviar mensagem" com o botão "Enviar" na tela: o verbo no começo do alvo é o botão
        if (lt.size == 1 && tt.size in 2..3 && tt[0] == label && label.length >= 4) best = maxOf(best, 70)
        // apelidos de ícones ("lupa" → Pesquisar)
        ICON_ALIASES[t]?.let { al -> for (a in al) { if (label == a) best = maxOf(best, 95) else if (lt.size <= 3 && (label.startsWith("$a ") || label.endsWith(" $a"))) best = maxOf(best, 80) } }
        return best
    }

    private fun base(t: String, label: String, lt: List<String>, tt: List<String>): Int {
        if (t.length >= 3 && (label.startsWith("$t ") || label.endsWith(" $t"))) return 88
        if (t.length >= 3 && (" $label ").contains(" $t ")) return 78
        if (label.length >= 4 && (" $t ").contains(" $label ") && label.length * 2 >= t.length) return 65
        val inter = tt.count { it.length >= 3 && it in lt }
        val big = tt.count { it.length >= 3 }
        if (big > 0 && inter == big && lt.size <= big + 4) return 60
        if (big >= 2 && inter * 10 >= big * 7) return 50
        return 0
    }

    private val ORDINAL = Regex("""^(?:o\s+|a\s+)?(?:primeir|segund|terceir|quart|quint|sext|setim|oitav|non[oa]\b|decim|ultim|penultim|antepenultim)""")
    private val ORDINAL_NUM = Regex("""(?:^|\s)\d+\s*[ºª°](?:\s|$)""")
    private val POSITIONAL = Regex("""(?:^|\s)(?:de\s+cima|de\s+baixo|do\s+meio|do\s+lado|da\s+esquerda|da\s+direita|do\s+canto|azul|verde|vermelh[oa]|amarel[oa]|branc[oa]|pret[oa]|cinza|roxo|laranja)(?:\s|$)""")
    private val DEICTIC_START = Regex("""^(?:isso|isto|aquilo|esse|essa|este|esta|esses|essas|aquele|aquela|aqueles|aquelas|ele|ela|eles|elas|nele|nela|neles|nelas|nisso|nisto|naquilo|naquele|naquela|nesse|nessa|neste|nesta|ai|ali|la|aqui|lo|o\s+que\s+eu)(?:\s|$)""")
    private const val CMD_VERBS = """abre|abra|abrir|clica|clique|toca|toque|mostra|manda|envia|pesquisa|digita|escreve|volta|fecha|copia|cola|compartilha|me\s|apaga|salva|liga|desliga|procura|seleciona|coloca|adiciona|remove|tira|faz|faca|ve|veja|le|leia|pergunta|responde|aperta|pressiona|entra|vai|rola|desce|sobe|marca|curte|segue|chama|avisa|fala|diz|paga|compra|baixa|exclui|deleta|encaminha|imprime|assina|transfere|agenda|cria|traduz|resume|clica|limpa|pausa|ativa|desativa|aumenta|diminui|abaixa|silencia|olha"""
    private val COMPOUND = Regex("""\s+e\s+depois\b|\s+(?:e\s+)?em\s+seguida\b|\s+e\s+(?:$CMD_VERBS)\b|\s+depois\s+(?:$CMD_VERBS)\b""")

    /** Alvo que só o Claude resolve: "isso", "o segundo", "o 2º", "o de cima", "o botão azul". */
    private val VAGUE_MORE = Regex("""^(?:mais|menos|maior|menor|mesmo|mesma|meio\s+da\s+tela|canto|cima|baixo|em\s+cima|embaixo|voce|vc|tu|mim|eu|meu|minha|meus|minhas|seu|sua|quem|outro|outra)(?:\s|$)""")
    private fun vagueTarget(tn: String, allowPossessive: Boolean = false): Boolean {
        val t = tn.replace(rx("""^(?:o|a|os|as|no|na|nos|nas|em|um|uma)\s+"""), "")
        if (VAGUE_MORE.containsMatchIn(t) && !(allowPossessive && rx("""^(?:meu|minha|meus|minhas)\s""").containsMatchIn(t))) return true
        return DEICTIC_START.containsMatchIn(t) || ORDINAL.containsMatchIn(t) || ORDINAL_NUM.containsMatchIn(" $t ") || POSITIONAL.containsMatchIn(" $t ") ||
            rx("""^(?:botao|icone|item|opcao)?\s*(?:de\s+cima|de\s+baixo|do\s+meio|do\s+lado)$""").matches(t)
    }

    // ---------------- vocabulário de apps ----------------

    /** Apps conhecidos (normalizados): com "vai/volta/entra pro X" só viram "abrir app" se X for um deles ou vier com "app". */
    private val KNOWN_APPS = setOf(
        "whatsapp", "zap", "zapzap", "whats", "whatsapp business", "youtube", "youtube music", "chrome", "google chrome", "instagram", "insta",
        "facebook", "face", "messenger", "spotify", "gmail", "maps", "google maps", "mapa", "mapas", "waze", "uber", "99", "ifood",
        "telegram", "tiktok", "tik tok", "kwai", "netflix", "prime video", "globoplay", "disney", "max", "hbo max", "mercado livre",
        "mercado pago", "shopee", "amazon", "magalu", "americanas", "olx", "aliexpress", "shein", "nubank", "itau", "bradesco", "santander",
        "caixa", "banco do brasil", "inter", "picpay", "c6", "sicredi", "sicoob", "outlook", "teams", "word", "excel", "powerpoint",
        "onedrive", "drive", "google drive", "fotos", "google fotos", "galeria", "camera", "relogio", "calculadora", "calendario", "agenda",
        "contatos", "telefone", "discador", "mensagens", "configuracoes", "ajustes", "play store", "loja", "galaxy store", "x", "twitter",
        "linkedin", "pinterest", "discord", "zoom", "meet", "google meet", "google", "assistente", "notas", "samsung notes", "bloco de notas",
        "keep", "arquivos", "meus arquivos", "gravador", "radio", "musica", "deezer", "kindle", "duolingo", "gov br", "carteira",
        "samsung wallet", "google wallet", "wallet", "claude", "gemini", "chatgpt", "home assistant", "dji fly", "dji pilot", "starlink",
        "power bi", "planner", "sharepoint", "copilot", "threads", "snapchat", "moovit", "jarvis", "smartthings", "samsung health",
        "health", "bixby", "internet", "samsung internet", "navegador", "firefox", "edge", "opera", "lens", "google lens", "tradutor"
    )

    /** Apps com busca própria: "pesquisa X no APP" vira "abre APP" + "pesquisa X". */
    private val SEARCH_APPS = setOf(
        "mercado livre", "amazon", "shopee", "ifood", "netflix", "instagram", "insta", "play store", "tiktok", "kwai", "whatsapp", "zap",
        "contatos", "galeria", "fotos", "google fotos", "prime video", "globoplay", "disney", "max", "magalu", "americanas", "olx",
        "aliexpress", "shein", "linkedin", "facebook", "twitter", "x", "pinterest", "gmail", "drive", "google drive", "telegram", "deezer",
        "youtube music", "outlook", "teams", "uber", "waze", "chrome", "meus arquivos", "arquivos", "configuracoes", "loja", "galaxy store",
        "sharepoint", "onedrive", "planner", "power bi", "notas", "samsung notes", "keep", "agenda", "calendario", "email", "e mail"
    )

    /** Coisas físicas que não são app ("abre a porta", "fecha a janela"). */
    private val NOT_APPS = setOf("porta", "janela", "gaveta", "geladeira", "olho", "olhos", "boca", "mao", "garrafa", "cerveja", "torneira",
        "carro", "casa", "cama", "rua", "escola", "trabalho", "praia", "cidade", "embora", "dormir", "conta", "agua", "luz", "tv", "televisao",
        "ar", "forno", "fogao", "cortina", "armario", "guarda roupa", "pacote", "presente", "mala", "bolsa", "caderno", "livro",
        "cima", "baixo", "lado", "frente", "tras", "atras", "meio", "esquerda", "direita")

    /** "abre a foto", "abre o link", "abre a mensagem": é um item da tela (o Claude escolhe qual), não um app. */
    private val SCREEN_NOUNS = setOf("link", "foto", "fotos", "mensagem", "notificacao", "video", "arquivo", "pasta", "conversa", "chat",
        "documento", "pdf", "anexo", "imagem", "print", "pagina", "site", "aba", "post", "publicacao", "story", "comentario", "resultado",
        "opcao", "item", "botao", "anuncio", "produto", "audio", "figurinha", "contato", "grupo", "nao", "sim", "isso")

    private fun appish(nameNorm: String): Boolean {
        val n = nameNorm.replace(rx("""^(?:o|a|os|as|no|na|do|da)\s+"""), "")
        return n in KNOWN_APPS || rx("""^(?:app|aplicativo)\s+\S""").containsMatchIn(n)
    }

    // ---------------- interpretação ----------------

    private val SETTINGS_KEYS = listOf(
        "wifi" to """wi\s*fi|wireless|internet sem fio|rede wi\s*fi""",
        "bluetooth" to """bluetooth|blutu|bluetoot""",
        "nfc" to """nfc|pagamento por aproximacao|nfc e pagamentos""",
        "display" to """tela|display|visor|brilho|tempo limite(?: da tela)?|modo escuro|tema escuro""",
        "sound" to """som|sons|volume|toque|toques|vibracao|sons e vibracao""",
        "battery" to """bateria|economia de energia|economia de bateria""",
        "location" to """localizacao|gps""",
        "data" to """dados moveis|rede movel|redes moveis|chip""",
        "network" to """conexoes|conexao|rede|redes|rede e internet|redes e internet""",
        "accessibility" to """acessibilidade""",
        "apps" to """aplicativos|apps""",
        "date" to """data e hora|hora|data""",
        "language" to """idioma|idiomas|teclado""",
        "dnd" to """nao perturbe""",
        "notifications" to """notificacoes""",
        "storage" to """armazenamento|memoria""",
        "security" to """seguranca|biometria|digital|senha""",
        "about" to """sobre o (?:telefone|celular|tablet|aparelho|dispositivo)|informacoes do (?:telefone|celular|tablet|aparelho)"""
    )

    private val TOGGLE_KEYS = listOf(
        "wifi" to """wi\s*fi|wireless|internet sem fio""",
        "bluetooth" to """bluetooth|blutu""",
        "nfc" to """nfc""",
        "airplane" to """modo aviao|modo de aviao|modo aviao do celular|aviao""",
        "location" to """localizacao|gps""",
        "data" to """dados moveis|dados|internet movel|4g""",
        "saver" to """economia de energia|economia de bateria|modo economia|economizador de bateria|modo economia de energia|modo economia de bateria""",
        "dnd" to """nao perturbe|modo nao perturbe""",
        "dark" to """modo escuro|tema escuro|modo noturno""",
        "hotspot" to """hotspot|hotspot movel|roteador|roteador wi\s*fi|ponto de acesso|ancoragem|compartilhamento de internet|roteamento"""
    )

    private fun keyOf(list: List<Pair<String, String>>, what: String): String? =
        list.firstOrNull { (_, re) -> rx("""^(?:$re)$""").matches(what) }?.first

    private val NEG_START = Regex("""^(?:nao|nem|nunca|jamais)\s+(?!era\s+isso|gira\s+a\s+tela|perturbe)""")
    private val STOP_DOING = Regex("""^(?:para|pare|parar)\s+de\s+(\S+)""")
    private val MUSIC_WORDS = Regex("""^(?:a\s+|uma\s+|um\s+|o\s+|as\s+|os\s+|umas\s+|uns\s+)?(?:musica|musicas|cancao|cancoes|playlist|album|podcast|radio|sertanejo|rock|funk|pagode|samba|forro|mpb|gospel|rap|pop|eletronica|jazz|blues|reggae|axe|lofi|clipe|hino|modao|louvor|trilha|som|violao|violino|piano|guitarra|flauta|sanfona|campainha|sino|buzina|tambor|bateria|pandeiro|cavaquinho|ukulele|teclado|barco|telefone|celular|interfone|alarme|despertador)(?:\s|$)""")

    /** "Jarvis", "oi Jarvis", "tá me ouvindo?": só está chamando. */
    private val CALLING = Regex("""^(?:(?:ei|oi|ola|alo|hey|ok|o|oh|fala|e ai|bom dia|boa tarde)\s+)?jarvis(?:\s+jarvis)*$|^(?:jarvis\s+)?(?:voce\s+)?(?:ta|esta)\s+(?:me\s+)?(?:ouvindo|escutando|ai)(?:\s+(?:ai|jarvis))?$""")
    /** Reações que não pedem nada. "ok/isso" depois de uma pergunta do Jarvis são resposta: quem decide é o LocalRouter. */
    private val THANKING = Regex("""^(?:muito\s+)?(?:obrigad[oa]|brigad[oa]|valeu)(?:\s+(?:viu|mesmo|demais|hein|ai|cara|amigo|mano))*$""")
    private val OKAY = Regex("""^(?:ok|okay|beleza|blz|(?:ta|esta)\s+(?:bom|certo|otimo)|certo|certinho|isso(?:\s+(?:ai|mesmo))?|perfeito|otimo|show(?:\s+de\s+bola)?|legal|massa|maravilha|joia|muito\s+bem|muito\s+bom|entendi|exato|exatamente|bacana|excelente)$""")
    private val WAITING = Regex("""^(?:per\s*ai|pera(?:\s+ai)?|perai|espera|espere|aguarda|aguarde|calma|segura\s+ai|(?:so\s+)?um\s+(?:minuto|minutinho|momento|momentinho|segundo|segundinho|instante|instantinho))(?:\s+(?:ai|um\s+(?:pouco|pouquinho|minuto|minutinho|momento|segundo|segundinho|instante)))*$""")
    private val HUSHING = Regex("""^(?:cala\s+(?:a\s+|essa\s+)?boca|quieto|cala\s+te)$""")

    fun parse(input: String): Cmd? {
        val whole = norm(input)
        if (CALLING.matches(whole)) return Cmd.Nop("call")
        val c = core(input) ?: return null
        val s = c.s
        if (LITERAL.containsMatchIn(c.full.substring(c.start))) return literal(c)
        when {
            THANKING.matches(whole) || THANKING.matches(s) -> return Cmd.Nop("thanks")
            OKAY.matches(whole) || OKAY.matches(s) -> return Cmd.Nop("ok")
            WAITING.matches(whole) || WAITING.matches(s) -> return Cmd.Nop("wait")
            HUSHING.matches(s) -> return Cmd.Nop("quiet")
        }
        fun m(p: String): M? = rx(p).matchEntire(s)?.let { M(c, it) }
        val words = norm(c.raw).split(' ').size

        // ---- repetir ----
        m("""(?:faz|faca|fazer)?\s*(?:isso\s+)?(?:de novo|denovo|novamente|outra vez|mais uma vez)(?:\s+(?:isso|o ultimo comando))?|(?:repete|repita|repetir)(?:\s+(?:isso|o ultimo comando|o comando|o ultimo|a ultima))?|again""")?.let { return Cmd.Again }

        // ---- atalhos do usuário (v1.0.12) ----
        macro(c)?.let { return it }
        alias(c)?.let { return it }

        // ---- controle: desfazer, ajuda, histórico, ditado, repetição, "mais" (v1.0.12) ----
        m("""(?:desfaz|desfazer|desfaca|desfaça)(?:\s+(?:isso|o\s+ultimo(?:\s+comando)?|a\s+ultima(?:\s+acao)?|o\s+que\s+(?:voce|vc)\s+fez))?|nao\s+era\s+isso|volta\s+o\s+que\s+(?:voce|vc)\s+fez""")?.let { return Cmd.Undo }
        m("""ajuda|socorro\s+jarvis|comandos|(?:o\s+)?que\s+(?:eu\s+)?posso\s+(?:falar|dizer|pedir)|(?:o\s+)?que\s+(?:voce|vc)\s+(?:sabe|consegue)\s+fazer|quais\s+(?:sao\s+)?(?:os\s+)?(?:seus\s+)?comandos|(?:mostra|lista|me\s+mostra)\s+(?:os\s+|a\s+lista\s+de\s+)?comandos""")?.let { return Cmd.Help }
        m("""(?:mostra\s+o\s+)?historico(?:\s+de\s+comandos)?|(?:o\s+)?que\s+(?:voce|vc)\s+(?:fez|acabou\s+de\s+fazer)|(?:quais\s+foram\s+)?(?:os\s+)?ultimos\s+comandos""")?.let { return Cmd.History }
        m("""(?:(?:entra|entrar|liga|ligar|ativa|ativar|abre|abrir)\s+(?:o\s+)?)?modo\s+(?:de\s+)?ditado|(?:comeca|comecar|inicia|iniciar|liga|ativa)\s+(?:a\s+ditar|o\s+ditado|ditado)|vou\s+ditar|(?:quero\s+)?ditar\s+(?:um\s+texto|uma\s+mensagem)""")?.let { return Cmd.Dictation(true) }
        m("""fim\s+d[oe]\s+ditado|(?:para|pare|parar|encerra|encerrar|termina|terminar|sai|sair|desliga|desligar)\s+(?:de\s+ditar|o\s+ditado|do\s+ditado|do\s+modo\s+(?:de\s+)?ditado|o\s+modo\s+(?:de\s+)?ditado|ditado)|terminei\s+de\s+ditar""")?.let { return Cmd.Dictation(false) }

        // ---- negação e "para de ..." (não executa: "não volta", "não precisa fechar", "para de rolar") ----
        if (NEG_START.containsMatchIn(s)) return null
        STOP_DOING.find(s)?.let { st ->
            return when {
                rx("""^(?:para|pare|parar)\s+de\s+(?:tocar|reproduzir)(?:\s+(?:a\s+musica|o\s+video|o\s+audio|musica))?$""").matches(s) -> Cmd.Media("pause")
                rx("""^(?:para|pare|parar)\s+de\s+girar(?:\s+a\s+tela)?$""").matches(s) -> Cmd.Rotation(false)
                else -> null
            }
        }
        // "sobe aqui", "desce aqui", "volta aqui" = chamar alguém, não rolar
        if (rx("""^(?:sobe|desce|volta|vem|vai|passa)\s+(?:aqui|ca|pra\s+ca)(?:\s+\S+){0,2}$""").matches(key(c.full))) return null

        repeatCmd(s)?.let { return it }
        m("""continua(?:r)?\s+(descendo|subindo)""")?.let { mm -> return Cmd.Scroll(if (mm.s(1) == "descendo") "down" else "up") }
        m("""(?:so\s+)?mais(?:\s+(?:um\s+)?(?:pouco|pouquinho|pouco\s+mais))?(?:\s+ainda)?|continua(?:r)?(?:\s+rolando)?|mais\s+um\s+pouquinho""")?.let { return Cmd.More(if (s.startsWith("continua")) "continua" else "mais") }
        m("""(?:mais\s+quadrados|grade\s+mais\s+fina|quadrados\s+menores|quadradinhos\s+menores)""")?.let { return Cmd.Marks("finer") }
        m("""(?:menos\s+quadrados|grade\s+mais\s+grossa|quadrados\s+maiores)""")?.let { return Cmd.Marks("coarser") }

        // ---- números e grade na tela (v1.0.12) ----
        m("""(?:(?:mostra|mostre|mostrar|exibe|exibir|coloca|colocar|liga|ligar|ativa|ativar|bota|poe)\s+)?(?:os\s+)?(?:numeros|rotulos|numeracao)(?:\s+(?:na\s+tela|da\s+tela|dos\s+botoes|dos\s+itens))?|(?:numera|numerar|enumera|enumerar)(?:\s+(?:a\s+tela|os\s+botoes|os\s+itens|tudo))?""")?.let { return Cmd.Marks("numbers") }
        m("""(?:(?:mostra|mostre|mostrar|exibe|exibir|coloca|colocar|liga|ligar|ativa|ativar|bota|poe)\s+)?(?:a\s+)?(?:grade|grelha|quadriculado|malha)(?:\s+(?:na\s+tela|da\s+tela|de\s+numeros))?""")?.let { return Cmd.Marks("grid") }
        m("""(?:esconde|esconder|esconda|tira|tirar|tire|remove|remover|some\s+com|sumir\s+com|fecha|fechar|desliga|desligar|oculta|ocultar|limpa|limpar)\s+(?:os\s+|a\s+)?(?:numeros|rotulos|numeracao|grade|grelha|quadriculado|malha)|sem\s+numeros|sem\s+grade""")?.let { return Cmd.Marks("hide") }
        if (!rx("""\d\s*[-+*/x×÷^]\s*\d|[()]""").containsMatchIn(c.raw)) bareNumber(s)?.let { return it }

        // ---- calculadora (antes de tudo que tem número) ----
        if (rx("""^(?:quanto|qual|calcula|calcule|calcular|faz a conta|faca a conta|conta|raiz|o dobro|o triplo|a metade|dobro|triplo|metade|a raiz|\d|\()""").containsMatchIn(s) ||
            rx("""^(?:diz|diga|fala|fale)\s+quanto\b""").containsMatchIn(s) || isNumWord(s.substringBefore(' '))) {
            (calc(c.raw) ?: calc(c.full))?.let { return it }
        }

        // ---- sistema ----
        m("""(?:aperta|aperte|apertar|pressiona|pressione|pressionar|toca|toque|tocar|clica|clique|clicar|da)(?:\s+(?:no|em|o|na|um\s+toque\s+no))?\s+(?:o\s+)?botao\s+(?:de\s+|do\s+)?(voltar|volta|home|inicio|tela\s+inicial|recentes|multitarefa)""")?.let { mm ->
            return Cmd.Global(when (mm.s(1)) { "voltar", "volta" -> "back"; "recentes", "multitarefa" -> "recents"; else -> "home" })
        }
        m("""(?:volta|voltar|vai|va|troca|trocar|muda|mudar|alterna|alternar)(?:\s+(?:para|pra|pro))?(?:\s+(?:o|a))?\s+(?:app|aplicativo)\s+anterior|(?:app|aplicativo)\s+anterior|(?:troca|trocar|alterna|alternar)\s+(?:de\s+)?(?:app|aplicativo|janela)|(?:(?:volta|voltar|vai|va)\s+(?:para|pra|pro)\s+)?(?:o\s+)?ultimo\s+(?:app|aplicativo)""")?.let { return Cmd.Global("prev_app") }
        m("""(?:fecha|fechar|feche|limpa|limpar|limpe|encerra|encerrar|mata|matar)\s+(?:todos\s+)?(?:os\s+)?(?:apps|aplicativos|programas)(?:\s+(?:abertos|recentes|em segundo plano))?|fecha tudo|fechar tudo|limpa tudo da memoria""")?.let { return Cmd.Global("close_all") }
        m("""(?:volta|voltar|vai|va|ir)?(?:\s+(?:para|pra|pro))?(?:\s+(?:a|o))?\s*(?:tela inicial|tela principal|inicio|home|area de trabalho|tela de inicio)|(?:sai|sair|saia)\s+(?:do|desse|deste)\s+(?:app|aplicativo)|(?:fecha|fechar|feche|minimiza|minimizar)\s+(?:o|esse|este)\s+(?:app|aplicativo)(?:\s+atual)?|minimiza|minimizar""")?.let { return Cmd.Global("home") }
        m("""(?:mostra|mostre|mostrar|exibe|exibir|abre|abra|ver|abrir)?\s*(?:os\s+)?(?:apps|aplicativos)?\s*recentes|multitarefa|(?:(?:mostra|mostrar|abre|abrir|ver)\s+)?(?:os\s+)?(?:apps|aplicativos)\s+abertos""")?.let { return Cmd.Global("recents") }
        m("""(?:fecha|fechar|feche|esconde|esconder|esconda|abaixa|abaixar|abaixe|baixa|tira|tirar|tire|recolhe|recolher|some\s+com|sumir\s+com|oculta|ocultar)\s+(?:o\s+|esse\s+)?teclado""")?.let { return Cmd.Global("hide_keyboard") }
        m("""(?:limpa|limpar|limpe|apaga|apagar|apague|remove|remover|exclui|excluir|tira|tirar|dispensa|dispensar)\s+(?:todas\s+)?(?:as\s+)?notificacoes(?:\s+todas)?""")?.let { return Cmd.Global("clear_notifications") }
        m("""(?:fecha|fechar|feche|sobe|subir|recolhe|recolher|esconde|esconder)(?:\s+(?:a|as|o))?\s+(?:barra(?:\s+de\s+notificac(?:ao|oes))?|notificacoes|painel(?:\s+de\s+notificac(?:ao|oes)|\s+rapido)?|cortina)""")?.let { return Cmd.Global("close_shade") }
        m("""(?:mostra|mostre|mostrar|exibe|exibir|abre|abra|abrir|ver)?\s*(?:as\s+)?notificacoes|(?:abre|abra|abrir|mostra|mostre|mostrar)\s+o\s+(?:painel|centro)\s+de\s+notificac(?:ao|oes)|(?:abaixa|abaixe|baixa|puxa|puxe|desce|descer|abre|abra|abrir)(?:\s+(?:a|as))?\s+(?:barra|cortina)\s+(?:de|das)\s+notificac(?:ao|oes)|(?:abaixa|abaixe|baixa|puxa|puxe|desce|descer)\s+a\s+(?:barra|cortina)(?:\s+de\s+cima)?""")?.let { return Cmd.Global("notifications") }
        m("""(?:mostra|mostre|mostrar|abre|abra|abrir)?\s*(?:o\s+|as\s+|os\s+)?(?:painel|configuracoes|ajustes)\s+rapid[oa]s?|(?:abre|abra|abrir)\s+o\s+painel\s+de\s+(?:controle|configuracoes\s+rapidas|ajustes\s+rapidos)""")?.let { return Cmd.Global("quick_settings") }
        m("""(?:bloqueia|bloquear|bloqueie|trava|travar|trave|apaga|apagar|desliga|desligar)\s+(?:a\s+)?tela|(?:bloqueia|bloquear|bloqueie|trava|travar|trave)\s+(?:o\s+)?(?:celular|tablet|aparelho|dispositivo|telefone)""")?.let { return Cmd.Global("lock") }
        m("""(?:tira|tirar|tire|faz|faca|fazer|bate|bater|da)\s+(?:um\s+|uma\s+|o\s+|a\s+)?(?:print|printscreen|captura(?:\s+de\s+tela)?|screenshot|foto\s+da\s+tela)(?:\s+da\s+tela)?|print(?:\s+da\s+tela)?|printa(?:\s+(?:a\s+tela|isso))?|(?:captura|capturar)\s+(?:a\s+)?tela|captura\s+de\s+tela|screenshot""")?.let { return Cmd.Global("screenshot") }
        m("""(?:abre\s+(?:em\s+)?|ativa\s+(?:a\s+)?|modo\s+)?tela\s+dividida|divide\s+a\s+tela|dividir\s+a\s+tela""")?.let { return Cmd.Global("split") }
        m("""(?:abre\s+o\s+|mostra\s+o\s+)?menu\s+de\s+(?:desligar|energia|reiniciar)|(?:reinicia|reiniciar|reinicie|desliga|desligar|desligue)\s+o\s+(?:celular|tablet|aparelho|telefone|dispositivo)""")?.let { return Cmd.Global("power") }

        // ---- ligações (antes de "liga ...") ----
        m("""(?:atende|atender|atenda|aceita|aceitar|aceite)(?:\s+(?:a|o))?(?:\s+(?:ligacao|chamada|telefone|celular))?""")?.let { if (!s.startsWith("aceit") || s.contains(" ")) return Cmd.Phone("answer") }
        m("""(?:desliga|desligar|encerra|encerrar|recusa|recusar|rejeita|rejeitar|termina|terminar)\s+(?:a\s+)?(?:ligacao|chamada)""")?.let { return Cmd.Phone("end") }

        // ---- lanterna ----
        m("""(?:liga|ligar|ligue|acende|acender|acenda|ativa|ativar|ative)$F(?:\s+(?:a|o))?\s+(?:lanterna|flash)(?:\s+(?:do|da)\s+(?:celular|telefone|tablet|camera))?|lanterna(?:\s+ligada)?""")?.let { return Cmd.Torch(true) }
        m("""(?:desliga|desligar|apaga|apagar|apague|desligue|desativa|desativar|desative)$F(?:\s+(?:a|o))?\s+(?:lanterna|flash)(?:\s+(?:do|da)\s+(?:celular|telefone|tablet|camera))?|lanterna\s+desligada""")?.let { return Cmd.Torch(false) }

        // ---- mídia ----
        m("""(?:(?:toca|tocar|toque|coloca|colocar|bota|ir|vai|va|pula|pular|pule|avanca|avancar|passa|passar)\s+(?:para\s+|pra\s+|pro\s+)?(?:a\s+|o\s+)?)?(?:proxima|proximo|pula|pular|pule|avanca|avancar|passa|passar)(?:\s+(?:a|essa|esta))?\s+(?:musica|faixa|cancao)|(?:troca|trocar|muda|mudar)\s+(?:de|a|essa)\s+musica|outra\s+musica""")?.let { return Cmd.Media("next") }
        m("""(?:musica|faixa)\s+anterior|(?:volta|voltar|volte)(?:\s+(?:a|pra|para a|uma))?\s+(?:musica|faixa)(?:\s+anterior)?|(?:toca|tocar|toque|coloca|colocar|bota)\s+(?:a\s+)?(?:musica|faixa)\s+anterior""")?.let { return Cmd.Media("previous") }
        m("""(?:pausa|pausar|pause|para|parar|pare)\s+(?:a\s+|o\s+|esse\s+|essa\s+|este\s+|esta\s+)?(?:musica|video|som|audio|reproducao|podcast)|pausa|pausar|pause|(?:da|dar|de)\s+(?:um\s+|o\s+|uma\s+)?(?:pause|pausa)""")?.let { return Cmd.Media("pause") }
        m("""(?:continua|continuar|continue)\s+(?:a\s+|o\s+)?(?:musica|video|audio|som|podcast|tocando)|(?:retoma|retomar|despausa|despausar|play|solta|reproduz|reproduzir)(?:\s+(?:a|o))?(?:\s+(?:musica|video|audio|som|podcast|reproducao))?|(?:da|dar|de)\s+(?:um\s+|o\s+)?play|(?:toca|tocar|toque)(?:\s+(?:a|uma))?\s+musica|volta\s+a\s+tocar""")?.let { return Cmd.Media("play") }

        // ---- próxima / anterior (fotos, vídeos) ----
        m("""(?:passa|passar|passe)\s+(?:a|as|o|os)?\s*(?:foto|fotos|imagem|imagens|slide|slides)(?:\s+(?:pra\s+frente|pro\s+lado|seguinte|adiante))?|(?:foto|imagem|slide)\s+seguinte""")?.let { return Cmd.Next(true, "photo") }
        m("""(?:pula|pular|pule|passa|passar)\s+(?:o|esse|este)\s+(?:video|reels|reel|short)""")?.let { return Cmd.Next(true, "video") }
        m("""(?:passa|passar|passe|vira|virar|vire)\s+(?:a|de|essa)\s+pagina|(?:passa|passar|passe)\s+(?:pro|para\s+o)\s+lado""")?.let { return Cmd.Next(true, "photo") }
        m("""(?:pula|pule|passa)\s+(?:essa|esse)""")?.let { return Cmd.Next(true, "auto") }
        m("""(?:(?:ir|vai|va|passa|passar|pula|pular|mostra|mostrar|abre|abrir)\s+(?:para\s+|pra\s+|pro\s+)?(?:a\s+|o\s+)?)?(?:proxima|proximo|seguinte|avanca|avancar|pula|pular)(?:\s+(foto|imagem|slide|pagina|item|video|story|stories|reels|reel|short|shorts))?""")?.let { mm ->
            val k = mm.s(1)
            return Cmd.Next(true, when (k) { "" -> "auto"; "video", "reels", "reel", "short", "shorts" -> "video"; else -> "photo" })
        }
        m("""(foto|imagem|slide|pagina|item|video|reels|reel|short|shorts|story|stories)\s+anterior|(?:volta|voltar|volte)(?:\s+(?:para|pra|pro))?(?:\s+(?:a|o|uma|um))?\s*(foto|imagem|slide|video|reels|reel|story)(?:\s+anterior)?|anterior""")?.let { mm ->
            val k = if (mm.has(1)) mm.s(1) else mm.s(2)
            return Cmd.Next(false, if (k in setOf("video", "reels", "reel", "short", "shorts")) "video" else "photo")
        }

        // ---- volume e brilho: "aumenta o volume em 10" (relativo) ----
        m("""(aumenta|aumentar|aumente|sobe|subir|suba|diminui|diminuir|diminua|abaixa|abaixar|abaixe|baixa|baixar|reduz|reduzir|reduza|desce|descer)(?:\s+(?:o|a))?\s+(volume|som|brilho)(?:\s+da\s+tela)?\s+(?:em|mais)\s+([a-z0-9 ]+?)(?:\s*(?:%|por cento|pontos|graus))?""")?.let { mm ->
            val up = mm.s(1).let { it.startsWith("aument") || it.startsWith("sob") || it.startsWith("sub") || it.startsWith("sub") }
            pct(mm.s(3))?.takeIf { it >= 1 }?.let { n ->
                return if (mm.s(2) == "brilho") Cmd.Brightness(if (up) "up" else "down", n) else Cmd.Volume(if (up) "up" else "down", n)
            }
        }

        // ---- volume ----
        m("""(?:(?:$SETV)(?:\s+(?:o|a))?\s+)?(?:volume|som)(?:\s+(?:da\s+musica|do\s+video|da\s+midia|do\s+celular|do\s+tablet))?(?:\s+(?:no|na|em|pra|para|pro|ao|a|ate|pela|pelo))?(?:\s+(?:o|a))?\s+(maximo|max|minimo|zero|talo|metade|[a-z0-9 ]+?)(?:\s*(?:%|por cento))?""")?.let { mm ->
            when (val v = mm.s(1)) {
                "maximo", "max", "talo" -> return Cmd.Volume("max")
                "minimo" -> return Cmd.Volume("min")
                "zero" -> return Cmd.Volume("set", 0)
                "metade" -> return Cmd.Volume("set", 50)
                else -> pct(v)?.let { return Cmd.Volume("set", it) }
            }
        }
        m("""(?:aumenta|aumentar|aumente|sobe|subir|suba|mais|levanta)$MORE(?:\s+(?:o|a))?\s+(?:volume|som)$OFX$MORE|(?:fala|fale|bem|um\s+pouco|um\s+pouquinho)?\s*mais\s+alto|(?:o\s+)?volume\s+mais\s+alto|(?:o\s+)?volume\s+(?:pra|para)\s+cima""")?.let { return Cmd.Volume("up") }
        m("""(?:diminui|diminuir|diminua|abaixa|abaixar|abaixe|baixa|baixar|reduz|reduzir|reduza|desce|descer|desca|menos)$MORE(?:\s+(?:o|a))?\s+(?:volume|som)$OFX$MORE|(?:fala|fale|bem|um\s+pouco|um\s+pouquinho)?\s*mais\s+baixo|(?:o\s+)?volume\s+mais\s+baixo|(?:o\s+)?volume\s+(?:pra|para)\s+baixo""")?.let { return Cmd.Volume("down") }
        m("""(?:silencia|silenciar|silencie)\s+(?:o\s+)?(?:celular|telefone|tablet|aparelho)""")?.let { return Cmd.Ringer("silent") }
        m("""(?:muta|mutar|mute|silencia|silenciar|silencie)(?:\s+(?:o|a))?(?:\s+(?:som|volume|video|musica|midia))?|(?:tira|tirar|desliga|desligar|corta|cortar)\s+o\s+(?:som|audio)|sem\s+som|mudo|(?:coloca|colocar|deixa|deixar|poe|bota)\s+(?:no|em)\s+mudo""")?.let { return Cmd.Volume("mute") }
        m("""(?:desmuta|desmutar|tira\s+(?:do|o)\s+mudo|volta\s+o\s+som|(?:liga|ligar|ativa|ativar|religa)\s+o\s+som)""")?.let { return Cmd.Volume("unmute") }

        // ---- voltar (depois de "volta a música", "volta o app anterior") ----
        m("""(?:volta|voltar|volte|retorna|retornar|retorne|bota|vota)(?:\s+(?:mais|uma|um|pra|para|a|o|tras|atras|tela|pagina|anterior|vez|de|novo))*""")?.let { return Cmd.Global("back") }

        // ---- rolagem ----
        m("""(?:(?:$ENDV)(?:\s+(?:a\s+pagina|a\s+tela|a\s+lista|tudo))?(?:\s+(?:ate|pro|pra|para|ao|a|o|la|no|bem))*\s+)?(?:final|fim|fundo)(?:\s+(?:da|de|do)\s+(?:pagina|tela|lista|conversa|chat|site))?|(?:desce|descer|desca|rola|rolar|vai)\s+(?:ate\s+)?(?:la\s+)?(?:embaixo|em\s+baixo)|(?:desce|descer|desca)\s+tudo|(?:rola|rolar)\s+tudo\s+(?:pra|para)\s+baixo""")?.let {
            if (s.split(' ').size >= 2 || s == "final") return Cmd.Scroll("down", toEnd = true)
        }
        m("""(?:(?:rola|rolar|role|vai|va|ir|sobe|subir|suba|leva|volta|voltar)(?:\s+(?:a\s+pagina|a\s+tela|a\s+lista|tudo))?(?:\s+(?:ate|pro|pra|para|ao|a|o|la|no|bem))*\s+)?(?:topo|comeco)(?:\s+(?:da|de|do)\s+(?:pagina|tela|lista|conversa|chat|site))?|(?:rola|sobe|volta|vai)(?:\s+(?:ate|pro|pra|para|ao|a|o))*\s+inicio\s+da\s+(?:pagina|lista|conversa)|(?:sobe|subir|suba|volta|voltar|rola|vai)\s+(?:ate\s+)?la\s+(?:pra\s+|para\s+)?(?:em\s+)?cima|(?:sobe|subir|suba)\s+tudo|(?:rola|rolar)\s+tudo\s+(?:pra|para)\s+cima|(?:o\s+)?(?:inicio|topo|comeco)\s+da\s+(?:pagina|lista|tela|conversa)""")?.let {
            if (s.split(' ').size >= 2 || s == "topo") return Cmd.Scroll("up", toEnd = true)
        }
        m("""(rola|rolar|role|desce|descer|desca|sobe|subir|suba)(?:\s+(?:a\s+tela|a\s+pagina|a\s+lista))?\s+ate\s+(?:(?:achar|encontrar|aparecer|ver)\s+)?(?:(?:o|a|os|as)\s+)?(.+)""")?.let { mm ->
            val t = mm.g(2)
            val tn = norm(t)
            if (t.isNotBlank() && !rx("""^(?:o\s+|a\s+)?(?:final|fim|fundo|topo|comeco|inicio)\b""").containsMatchIn(tn) &&
                !COMPOUND.containsMatchIn(" $tn") && !vagueTarget(tn) && tn.split(' ').size <= 6)
                return Cmd.ScrollTo(t, up = mm.s(1).startsWith("sob") || mm.s(1).startsWith("sub"))
            return null
        }
        m("""(?:volta|voltar)\s+(?:pra|para)\s+cima""")?.let { return Cmd.Scroll("up") }
        scrollDir(s)?.let { return Cmd.Scroll(it) }

        // ---- modo de toque ----
        m("""(?:(?:$RINGV)$DEV\s+)?(?:modo\s+(?:silencioso|silencio)|silencioso)|(?:$RINGV)$DEV\s+silencio""")?.let { return Cmd.Ringer("silent") }
        m("""(?:(?:$RINGV)$DEV\s+)?(?:modo\s+)?(?:vibrar|vibracao|vibratorio|vibra|so\s+vibrar)""")?.let { return Cmd.Ringer("vibrate") }
        m("""(?:(?:coloca|coloque|colocar|poe|bota|deixa|deixar|volta|voltar)$DEV\s+)?modo\s+(?:normal|com\s+som|toque|som)|(?:tira|tirar|desativa|desativar|desliga|desligar|sai|sair)(?:\s+o\s+(?:celular|telefone|tablet|aparelho))?\s+(?:do|o|da)\s+(?:modo\s+)?(?:silencioso|silencio|vibrar|vibracao)|(?:desliga|desligar|desativa|desativar)\s+(?:o\s+)?(?:modo\s+)?(?:silencioso|vibrar|vibracao)""")?.let { return Cmd.Ringer("normal") }

        // ---- brilho ----
        m("""(?:(?:$SETV)(?:\s+(?:o|a))?\s+)?brilho(?:\s+(?:da\s+tela))?(?:\s+(?:no|na|em|pra|para|pro|ao|a|ate|pela|pelo))?(?:\s+(?:o|a))?\s+(maximo|max|minimo|metade|total|automatico|[a-z0-9 ]+?)(?:\s*(?:%|por cento))?""")?.let { mm ->
            when (val v = mm.s(1)) {
                "maximo", "max", "total" -> return Cmd.Brightness("max")
                "minimo" -> return Cmd.Brightness("min")
                "automatico" -> return Cmd.Brightness("auto")
                "metade" -> return Cmd.Brightness("set", 50)
                else -> pct(v)?.let { return Cmd.Brightness("set", it) }
            }
        }
        m("""(?:aumenta|aumentar|aumente|sobe|subir|suba|mais)$MORE(?:\s+o)?\s+brilho(?:\s+da\s+tela)?$MORE|tela\s+mais\s+clara|(?:clareia|clarear|clareie)\s+(?:a\s+)?tela|(?:aumenta|aumentar|aumente|mais)$MORE(?:\s+a)?\s+luz(?:\s+da\s+tela)?$MORE""")?.let { return Cmd.Brightness("up") }
        m("""(?:diminui|diminuir|diminua|abaixa|abaixar|baixa|baixar|reduz|reduzir|desce|descer|menos)$MORE(?:\s+o)?\s+brilho(?:\s+da\s+tela)?$MORE|tela\s+mais\s+escura|(?:escurece|escurecer|escureca)\s+(?:a\s+)?tela|(?:diminui|diminuir|diminua|abaixa|abaixar|menos)$MORE(?:\s+a)?\s+luz(?:\s+da\s+tela)?$MORE""")?.let { return Cmd.Brightness("down") }
        m("""(?:ativa|ativar|liga|ligar|coloca|colocar|poe|deixa|deixar)?\s*(?:o\s+)?brilho\s+automatico""")?.let { return Cmd.Brightness("auto") }

        m("""(aumenta|aumentar|aumente|diminui|diminuir|diminua|abaixa|abaixar|abaixe|reduz|reduza|reduzir)(?:$MORE|(?:\s+(?:muito|bastante))?)(?:\s+(?:em\s+|mais\s+)?([a-z0-9 ]+?)(?:\s*(?:%|por cento))?)?""")?.let { mm ->
            val up = mm.s(1).startsWith("aument")
            if (!mm.has(2)) return Cmd.Level(up)
            pct(mm.s(2))?.takeIf { it >= 1 }?.let { return Cmd.Level(up, it) }
        }

        // ---- rotação ----
        m("""(?:ativa|ativar|ative|liga|ligar|ligue|habilita|habilitar)(?:\s+(?:a|o))?\s+(?:rotacao|giro)(?:\s+automatic[ao])?(?:\s+da\s+tela)?|gira\s+a\s+tela|girar\s+a\s+tela|rotacao\s+automatica""")?.let { return Cmd.Rotation(true) }
        m("""(?:desativa|desativar|desative|desliga|desligar|trava|travar|bloqueia|bloquear)(?:\s+(?:a|o))?\s+(?:rotacao|giro)(?:\s+automatic[ao])?(?:\s+da\s+tela)?|nao\s+gira\s+a\s+tela""")?.let { return Cmd.Rotation(false) }

        // ---- liga/desliga Wi-Fi, Bluetooth, etc. ----
        m("""(liga|ligar|ligue|ativa|ativar|ative|habilita|habilitar|acende|desliga|desligar|desligue|desativa|desativar|desative|desabilita|desabilitar|tira|apaga)$F(?:\s+(?:o|a|os|as))?\s+(.+?)(?:\s+(?:do|da)\s+(?:celular|telefone|tablet|aparelho))?""")?.let { mm ->
            val on = mm.s(1).let { it.startsWith("lig") || it.startsWith("ativ") || it.startsWith("habil") || it == "acende" }
            keyOf(TOGGLE_KEYS, mm.s(2))?.let { return Cmd.Toggle(it, on) }
        }
        m("""(?:coloca|coloque|colocar|poe|bota|botar|deixa|deixar|entra|entrar|passa|passar)(?:\s+o\s+(?:celular|telefone|tablet|aparelho))?\s+(?:no|em)\s+(modo\s+aviao|modo\s+escuro|modo\s+noturno|modo\s+claro|modo\s+nao\s+perturbe|nao\s+perturbe|modo\s+economia(?:\s+de\s+(?:energia|bateria))?)|(?:tira|tirar|sai|sair)(?:\s+o\s+(?:celular|telefone|tablet|aparelho))?\s+(?:do|da)\s+(modo\s+aviao|modo\s+escuro|modo\s+noturno|modo\s+nao\s+perturbe|modo\s+economia(?:\s+de\s+(?:energia|bateria))?)|(?:ativa|ativar|liga|ligar|volta|voltar)(?:\s+(?:pro|para\s+o|pra|o))?\s+(modo\s+claro|tema\s+claro)""")?.let { mm ->
            val w = listOf(1, 2, 3).first { mm.has(it) }
            val what = mm.s(w).replace(rx("""\s+"""), " ")
            return when {
                what.contains("claro") -> Cmd.Toggle("dark", false)
                else -> keyOf(TOGGLE_KEYS, what)?.let { Cmd.Toggle(it, w == 1) }
            }
        }

        m("""(?:modo|tema)\s+(escuro|noturno|claro)|(modo\s+aviao)|((?:modo\s+)?nao\s+perturbe)""")?.let { mm ->
            return when {
                mm.has(1) -> Cmd.Toggle("dark", mm.s(1) != "claro")
                mm.has(2) -> Cmd.Toggle("airplane", true)
                else -> Cmd.Toggle("dnd", true)
            }
        }

        // ---- informações ----
        m("""qual\s+(?:e\s+)?a\s+hora(?:\s+(?:atual|agora|certa))?|(?:me\s+)?(?:diga|informe|informa|informar)\s+(?:a|as)\s+horas?(?:\s+(?:atual|agora|certa))?|(?:que|qual|quais)\s+(?:horas?|hora)(?:\s+(?:sao|e|que\s+e))?(?:\s+agora)?|(?:me\s+)?(?:diz|fala|da|mostra|mostrar|mostre|exibe|exibir|dizer|informa|informar|ver|verificar)\s+(?:a|as)\s+horas?|(?:as\s+)?horas|que\s+horas\s+sao|hora\s+certa""")?.let { return Cmd.Info("time") }
        m("""(?:que|qual)\s+(?:dia|data)(?:\s+da\s+semana)?\s+(?:e|eh|e\s+hoje|de\s+hoje|que\s+e\s+hoje)(?:\s+hoje)?|(?:qual|que)\s+(?:e\s+)?a\s+data(?:\s+de\s+hoje)?|hoje\s+e\s+que\s+dia|(?:o\s+|a\s+)?(?:dia|data)\s+de\s+hoje|que\s+dia\s+e\s+hoje|(?:em\s+)?que\s+dia\s+estamos|estamos\s+em\s+que\s+dia|qual\s+(?:e\s+)?o\s+dia\s+(?:de\s+)?hoje|hoje\s+e\s+dia\s+quanto""")?.let { return Cmd.Info("date") }
        if (words <= 9 && rx("""\bbateria\b""").containsMatchIn(s) && batteryOnly(s)) return Cmd.Info("battery")
        if (words <= 10 && rx("""\b(?:espaco|armazenamento|memoria)\b""").containsMatchIn(s) && storageOnly(s)) return Cmd.Info("storage")
        m("""(?:estou|to|tou|ta|esta|estamos|o\s+celular\s+esta|o\s+tablet\s+esta)\s+(?:conectado|ligado|com|no|na)\s*(?:a|na|no|ao)?\s*(?:wi\s*fi|internet|rede|dados\s+moveis|4g|5g)|(?:estou|to|tou)\s+conectado|(?:qual|que)\s+(?:internet|rede|conexao)\s+(?:estou|to|esta|eu\s+estou)?\s*(?:usando|conectado)?|tem\s+internet""")?.let { return Cmd.Info("network") }
        m("""(?:que|qual)\s+(?:e\s+)?(?:a\s+)?versao\s+do\s+android(?:\s+(?:e\s+(?:esta|essa|essa\s+aqui)|desse\s+(?:celular|tablet|aparelho)))?|qual\s+(?:o\s+)?android\s+(?:desse|deste)\s+(?:celular|tablet|aparelho)|(?:a\s+)?versao\s+do\s+android|(?:qual|que)\s+(?:e\s+)?(?:o\s+)?android\s+(?:e\s+)?(?:esse|este)""")?.let { return Cmd.Info("android") }
        m("""(?:que|qual)\s+(?:app|aplicativo)\s+(?:e\s+esse|e\s+este|esta\s+aberto|ta\s+aberto|e\s+essa\s+tela|eu\s+estou|to)(?:\s+.*)?|em\s+que\s+(?:app|aplicativo)\s+(?:eu\s+)?(?:to|estou|tou)""")?.let { return Cmd.Info("app") }

        // ---- alarmes / timer / lembretes ----
        m("""(?:(?:mostra|mostre|mostrar|abre|abra|abrir|ver|lista|listar|exibe|exibir)\s+)?(?:os\s+)?(?:meus\s+)?alarmes""")?.let { if (s != "alarmes") return Cmd.ShowAlarms }
        lembrete(c)?.let { return it }
        m("""(?:(?:$ALARMV)\s+)?(?:o\s+|um\s+|uma\s+)?(?:alarme|despertador)(?:\s+novo)?(?:\s+(?:para|pra|pro))?(?:\s+(?:amanha|hoje)(?:\s+(?:de\s+manha|cedo))?)?\s+(.+)|(?:me\s+)?(?:acorda|acorde)(?:\s*me)?(?:\s+(?:amanha|hoje))?\s+(.+)""")?.let { mm ->
            val rest = (if (mm.has(1)) mm.s(1) else mm.s(2)).trim()
            // "alarme para daqui a 10 minutos", "me acorda daqui a 20 minutos" = timer
            rx("""^(?:para\s+|pra\s+)?(?:daqui\s+a|daqui|em|dentro\s+de)\s+(.+)$""").find(rest)?.let { d ->
                parseDuration(d.groupValues[1])?.let { return Cmd.Timer(it, "Jarvis") }
            }
            val ts = rest.replace(rx("""^(?:as|a|ao|pras|para\s+as|pra\s+as|pro|para|pra)\s+"""), "")
            parseTime(ts)?.let { (h, mi) -> return Cmd.Alarm(h, mi, null) }
        }
        m("""(?:(?:coloca|coloque|cria|crie|poe|bota|liga|inicia|inicie|marca|marque|programa|faz|faca|colocar|criar|ligar|iniciar|marcar|programar|fazer|define|definir|configura|configurar|comeca|comecar|ativa|ativar)\s+)?(?:o\s+|um\s+|uma\s+)?(?:timer|temporizador|cronometro|contagem\s+regressiva)(?:\s+(?:de|para|pra|por|com))?\s+(.+)|(?:me\s+)?(?:avisa|avise|chama|lembra|acorda|acorde)(?:\s*me)?\s+(?:daqui\s+a|daqui|em|dentro\s+de)\s+(.+)|(?:coloca|coloque|poe|bota)\s+(.+?)\s+no\s+(?:timer|temporizador|cronometro)""")?.let { mm ->
            val k = listOf(1, 2, 3).first { mm.has(it) }
            val ts = mm.s(k)
            parseDuration(ts)?.let { return Cmd.Timer(it, "Jarvis") }
            // "timer 10", "coloca um timer de 15": sem unidade são minutos (a resposta mostra quanto ficou)
            if (k == 1) strictNumber(norm(ts).split(' '))?.takeIf { it in 1..180 }?.let { return Cmd.Timer(it * 60, "Jarvis") }
            rx("""^(.+?)\s+(?:pro|pra|para\s+o|para\s+a|para|do|da)\s+(.+)$""").matchEntire(ts)?.let { lm ->
                parseDuration(lm.groupValues[1])?.let { sec ->
                    val g = mm.m.groups[k]!!
                    val off = g.value.length - g.value.trimStart().length
                    val lab = c.raw.substring(g.range.first + off + lm.groups[2]!!.range.first, g.range.last + 1).trim().replaceFirstChar { it.uppercase() }
                    if (lab.split(' ').size <= 4) return Cmd.Timer(sec, lab)
                }
            }
        }

        // ---- câmera ----
        m("""(?:tira|tirar|tire|bate|bater|faz|faca)\s+(?:uma\s+)?(foto|selfie)(\s+(?:minha|frontal|de\s+mim))?""")?.let { mm -> return Cmd.Camera(selfie = mm.s(1) == "selfie" || mm.has(2), shoot = true) }
        m("""(?:(?:abre|abra|abrir|liga|ligar)\s+(?:a\s+)?)?camera(\s+(?:frontal|de\s+selfie|da\s+frente|de\s+tras|traseira))?""")?.let { mm ->
            val sel = mm.has(1) && !mm.s(1).contains("tras")
            if (s.startsWith("camera") && !mm.has(1)) return null
            return Cmd.Camera(selfie = sel, shoot = false)
        }

        // ---- zoom ----
        m("""(?:da|dar|faz|faca|aumenta|aumentar|mais)\s+(?:um\s+|o\s+|mais\s+)?zoom(?:\s+(?:na|no|nessa|nesse)\s+(?:foto|imagem|mapa|tela|pagina|video))?|zoom\s+in|amplia|ampliar|aproxima|aproximar|aproxima\s+mais|(?:aproxima|amplia|ampliar|aproximar)\s+(?:a|o)\s+(?:imagem|foto|mapa|tela)""")?.let { return Cmd.Zoom(true) }
        m("""(?:diminui|diminuir|tira|tirar|menos|reduz|reduzir)\s+(?:o\s+)?zoom|zoom\s+out|afasta|afastar""")?.let { return Cmd.Zoom(false) }

        // ---- navegação e buscas específicas ----
        m("""(?:me\s+leve|me\s+leva|leve\s+me|leva\s+eu|navegar|navega|navegue|rota|traca(?:r)?(?:\s+a)?\s+rota|como\s+(?:eu\s+)?chego|como\s+chegar|(?:iniciar|inicia|inicie)\s+(?:a\s+)?navegacao|navegacao)\s+(?:ate|para|pra|pro|ao|a|no|na|em)\s+(.+?)(?:\s+(?:pelo|no|usando\s+o)\s+(?:google\s+)?maps)?""")?.let { mm ->
            var d = mm.g(1)
            val dn = norm(d)
            if (rx("""\b(?:pelo|no|usando\s+o|com\s+o)\s+(?:waze|uber|99|moovit)\b""").containsMatchIn(dn) || rx("""\b(?:amanha|depois|mais\s+tarde|hoje\s+a\s+noite|de\s+noite)$""").containsMatchIn(dn)) return null
            d = d.replace(rxi("""^(?:o|a|os|as)\s+"""), "").trim()
            if (rx("""^(?:tela\s+inicial|tela\s+principal|inicio|home)$""").matches(norm(d))) return Cmd.Global("home")
            if (d.length >= 2 && !COMPOUND.containsMatchIn(" " + mm.s(1)) && !vagueTarget(norm(d), allowPossessive = true)) return Cmd.Navigate(d)
            return null
        }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|mostra|mostre|acha|ache)$F\s+(?:no|pelo|em)\s+(?:google\s+)?(?:maps|mapa)\s+(?:por\s+)?(.+)|(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|acha|ache)$F\s+(?:por\s+)?(.+?)\s+(?:no|pelo)\s+(?:google\s+)?(?:maps|mapa)""")?.let { mm ->
            return Cmd.MapSearch(if (mm.has(1)) mm.g(1) else mm.g(2))
        }
        m("""onde\s+(?:tem|fica|e\s+que\s+tem|que\s+tem|eu\s+acho|acho)\s+(?:um\s+|uma\s+|o\s+|a\s+)?(.+?)\s+(?:aqui\s+)?(?:perto|por\s+perto|perto\s+daqui|perto\s+de\s+mim|mais\s+proxim[oa]s?|proxim[oa]|nas\s+redondezas|na\s+regiao)|(?:o\s+|a\s+|um\s+|uma\s+)?(.+?)\s+mais\s+proxim[oa]s?|((?:\S+\s+){0,2}\S+)\s+(?:perto\s+de\s+mim|aqui\s+perto|perto\s+daqui)""")?.let { mm ->
            val q = (if (mm.has(1)) mm.g(1) else if (mm.has(2)) mm.g(2) else mm.g(3)).replace(rxi("""^(?:qual|quais|onde\s+fica|pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|acha|ache|encontra|encontre|mostra|mostre|ver|tem)(?:\s+(?:e|por))?(?:\s+(?:o|a|os|as|um|uma|algum|alguma))?\s+"""), "").trim()
            if (q.length < 3 || norm(q) in setOf("o", "a", "os", "as", "um", "uma", "ele", "ela")) return null
            if (mm.has(3) && rx("""\b(?:ta|esta|to|estou|fica|mora|vive|sentou|ficou|e|era|foi|tem|vem|vai|chegou|mesmo|sempre|ja)\b""").containsMatchIn(norm(q))) return null
            if (q.split(' ').size <= 5 && !vagueTarget(norm(q)) && !rx("""^(?:abre|toca|liga|clica|manda|envia|volta|vai)\b""").containsMatchIn(norm(q))) return Cmd.MapSearch(q)
        }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|toca|toque|tocar|coloca|coloque|bota|poe|abre|reproduz|reproduzir|reproduza|assiste|assistir|assista)$F\s+(?:por\s+|sobre\s+)?(.+?)\s+no\s+youtube|(?:pesquisa|pesquise|pesquisar|procura|busca|busque)$F\s+no\s+youtube\s+(?:por\s+|sobre\s+)?(.+)""")?.let { mm ->
            val q = if (mm.has(1)) mm.g(1) else mm.g(2)
            return if (okQuery(q)) Cmd.WebSearch(q, "youtube") else null
        }
        m("""(?:toca|toque|tocar|coloca|coloque|bota|poe|pesquisa|pesquise|procura|busca|reproduz|reproduzir|reproduza|ouvir|ouve|escuta|escutar)$F\s+(?:por\s+)?(.+?)\s+no\s+spotify""")?.let { mm ->
            val q = mm.g(1)
            return if (okQuery(q) && !rx("""^(?:uma\s+|a\s+)?musica$""").matches(norm(q))) Cmd.WebSearch(q, "spotify") else null
        }
        m("""(?:digita|digite|digitar|escreve|escreva)\s+(?:na\s+busca|na\s+pesquisa|na\s+barra\s+de\s+(?:pesquisa|busca)|no\s+campo\s+de\s+(?:busca|pesquisa))\s+(.+)""")?.let { mm ->
            val q = mm.g(1)
            return if (okQuery(q)) Cmd.WebSearch(q, "smart") else null
        }
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|joga|jogar)$F\s+(?:no\s+google|na\s+internet|na\s+web|online)\s+(?:por\s+|sobre\s+)?(.+)|(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar)$F\s+(?:por\s+|sobre\s+)?(.+?)\s+(?:no\s+google|na\s+internet|na\s+web)""")?.let { mm ->
            val q = if (mm.has(1)) mm.g(1) else mm.g(2)
            return if (okQuery(q)) Cmd.WebSearch(q, "google") else null
        }

        // ---- configurações ----
        m("""(?:abre|abra|abrir|vai|va|ir|entra|entre|entrar|mostra|mostrar)(?:\s+(?:em|na|nas|no|para|pra))?(?:\s+(?:as|a|o))?\s+(?:configuracao|configuracoes|ajuste|ajustes|config)(?:\s+(?:de|do|da|dos|das))?\s+(.+)""")?.let { mm ->
            keyOf(SETTINGS_KEYS, mm.s(1))?.let { return Cmd.Settings(it) }
            if (rx("""^(?:sistema|celular|aparelho|tablet|telefone)$""").matches(mm.s(1))) return Cmd.OpenApp("configurações")
        }
        m("""(?:abre|abra|abrir)\s+(?:o\s+|a\s+|as\s+)?(wi\s*fi|bluetooth|nfc|gps|localizacao|dados\s+moveis|acessibilidade)""")?.let { mm ->
            keyOf(SETTINGS_KEYS, mm.s(1))?.let { return Cmd.Settings(it) }
        }

        // ---- o log do Jarvis ("compartilhar logar" é como o reconhecedor costuma ouvir) ----
        m("""(?:copia|copie|copiar)\s+(?:$LOG|logar)""")?.let { return Cmd.ShareLog(null, copy = true) }
        m("""(?:abre|abra|abrir|mostra|mostre|mostrar|ver)\s+$LOG""")?.let { return Cmd.OpenApp("Jarvis", app = true) }
        m("""(?:(?:vamos|bora)\s+)?(?:(?:compartilha|compartilhe|compartilhar|exporta|exporte|exportar)\s+(?:$LOG|logar|loga|logue)|(?:manda|mande|mandar|envia|envie|enviar|passa|passe|passar|joga|jogar)\s+$LOG|(?:coloca|coloque|colocar|poe|bota|botar|prepara|prepare|preparar)\s+$LOG\s+(?:para|pra)\s+(?:compartilhar|enviar|mandar))$LOG_TO""")?.let { mm ->
            val to = if (mm.has(1)) mm.g(1) else null
            if (to == null || norm(to) in LOG_NOBODY) return Cmd.ShareLog(null)
            return if (to.split(' ').size <= 2) Cmd.ShareLog(to) else null         // "pro Claude na conversa do tablet": é com o Claude
        }

        // ---- mensagens e ligações para contatos ----
        message(c)?.let { return it }
        m("""(?:manda|mande|mandar|envia|envie|enviar)\s+(?:um\s+|uma\s+)?(oi|ola|bom\s+dia|boa\s+tarde|boa\s+noite|beijo|abraco|tchau|obrigado|obrigada|parabens|feliz\s+aniversario|feliz\s+natal|ok)\s+(?:para|pra|pro|ao)\s+(.+)""")?.let { mm ->
            val w = mm.g(2).replace(rxi("""^(?:o|a)\s+"""), "").trim()
            val wn = norm(w)
            if (w.isEmpty() || w.split(' ').size > 4 || DEICTIC_START.containsMatchIn(wn) || VAGUE_MORE.containsMatchIn(wn) && !wn.startsWith("minha ") && !wn.startsWith("meu ") || rx("""\b(?:depois|amanha|hoje|quando|pelo|pela|no|na)\b""").containsMatchIn(wn)) return null
            return Cmd.Message(w, mm.g(1))
        }
        if (rx("""^(?:manda|mande|mandar|envia|envie|enviar|escreve|escreva)(?:\s+(?:uma|um))?\s+(?:mensagem|msg|zap|whats|whatsapp|recado|texto)\s""").containsMatchIn(s)) return null
        m("""(?:liga|ligue|ligar|telefona|telefone|telefonar|chama|faz\s+uma\s+(?:ligacao|chamada)|faca\s+uma\s+(?:ligacao|chamada)|fazer\s+uma\s+(?:ligacao|chamada)|disca|discar|disque)\s+(?:para|pra|pro|ao)\s+(.+)""")?.let { mm ->
            val who = mm.g(1).replace(rxi("""^(?:o|a)\s+"""), "").trim()
            val wn = norm(who)
            if (rx("""\b(?:whatsapp|zap|video|viva\s+voz|depois|amanha|hoje|tarde|noite|manha|quando|mais\s+tarde|urgente|de\s+novo|agora\s+mesmo)\b""").containsMatchIn(wn)) return null
            if (rx("""\bas\s+\d|\bas\s+(?:uma|duas|tres|quatro|cinco|seis|sete|oito|nove|dez|onze|doze)\b""").containsMatchIn(wn)) return null
            if (rx("""^(?:ele|ela|eles|elas|mim|voce|vc|la|ti|nos|gente|a\s+gente|alguem|ninguem|esse|essa|este|esta|aquele|aquela|ela\s+depois|o\s+numero|esse\s+numero|este\s+numero|quem|seu|sua)\b""").containsMatchIn(wn) || ORDINAL.containsMatchIn(wn)) return null
            if (who.isNotEmpty() && who.split(' ').size <= 5) return Cmd.Call(who)
            return null
        }

        // ---- campos de texto ----
        m("""(?:cola|colar|cole)(?:\s+(?:o|a))?(?:\s+(?:texto|link|log|isso|aqui|ai|o\s+que\s+copiei|o\s+que\s+eu\s+copiei))*""")?.let { return Cmd.Field("paste") }
        m("""(?:seleciona|selecionar|selecione)\s+(?:todo\s+o\s+texto|tudo)""")?.let { return Cmd.Field("select_all") }
        m("""(?:apaga|apagar|apague|limpa|limpar|limpe)\s+(?:o\s+)?(?:texto|campo(?:\s+de\s+(?:texto|busca|pesquisa))?|que\s+(?:eu\s+)?escrevi|o\s+que\s+(?:eu\s+)?escrevi|o\s+que\s+(?:eu\s+)?digitei|a\s+busca|a\s+pesquisa)""")?.let { return Cmd.Field("clear") }
        // só valem com o cursor num campo com texto (senão o Claude decide): "apaga tudo" numa lista é outra coisa
        m("""(?:apaga|apagar|apague|limpa|limpar|limpe|deleta)\s+(?:tudo|tudo\s+(?:isso|que\s+(?:eu\s+)?escrevi)|o\s+texto\s+(?:todo|inteiro)|todo\s+o\s+texto)""")?.let { return Cmd.Field("clear_all") }
        m("""(?:apaga|apagar|apague|deleta|tira|remove)\s+(?:a\s+)?ultima\s+(palavra|frase|linha)""")?.let { mm -> return Cmd.Field(if (mm.s(1) == "palavra") "del_word" else "del_sentence") }
        m("""(?:copia|copiar|copie)(?:\s+(?:isso|o\s+texto|esse\s+texto|o\s+que\s+(?:ta|esta)\s+selecionado|a\s+selecao))?""")?.let { return Cmd.Field("copy") }
        m("""(?:copia|copiar|copie)\s+(?:tudo|o\s+texto\s+todo|todo\s+o\s+texto)""")?.let { return Cmd.Field("copy_all") }
        m("""(?:recorta|recortar|recorte)(?:\s+(?:isso|o\s+texto|esse\s+texto|a\s+selecao))?""")?.let { return Cmd.Field("cut") }
        m("""(?:pula|pular|pule|nova|proxima|quebra|quebrar)\s+(?:a\s+|uma\s+|de\s+)?linha""")?.let { return Cmd.Field("newline") }
        m("""(?:aperta|aperte|apertar|pressiona|pressione|pressionar|da|dar|tecla)\s+(?:o\s+)?enter|enter""")?.let { return Cmd.Field("enter") }
        m("""(?:envia|enviar|envie|manda|mandar|mande)(?:\s+(?:a|o))?(?:\s+(?:mensagem|isso|texto|ai|agora|ja|logo))*|pode\s+(?:enviar|mandar)""")?.let { return Cmd.Field("send") }
        m("""(?:digita|digite|digitar|escreve|escreva|escrever|preenche|preencha|insere|insira|inserir)$F\s*:?\s+(.+?)(?:\s+e\s+(envia|enviar|manda|mandar|pesquisa|pesquisar|busca|buscar|confirma|da\s+enter|aperta\s+enter))?""")?.let { mm ->
            var text = if (mm.has(2)) mm.g(1) else mm.gTail(1)
            // "Digite o texto: bom dia", "digita na busca tênis", "Inserir o texto bom dia"
            text = text.replace(rxi("""^(?:o\s+texto|a\s+frase|a\s+palavra|o\s+seguinte)\s*:?\s*"""), "")
            val here = rxi("""^(?:na\s+busca|na\s+pesquisa|aqui|ai|(?:n[oa]|ness[ea]|nest[ea]|naquel[ea])\s+(?:campo|caixa|caixinha|barra|espaço|espaco)(?:\s+(?:de|da|do|para|pra)\s+(?:texto|mensagem|mensagens|digitação|digitacao|conversa|chat|escrever|digitar|busca|pesquisa))?)\s*:?\s+""").find(text)
            if (here != null) {
                text = text.substring(here.range.last + 1)
                if (FIELD_NAME.containsMatchIn(norm(text))) return null        // "no campo nome João": escolher o campo é com o Claude
            }
            text = text.trim().trim('"', '“', '”', '\'')
            val tn = norm(text)
            if (aboutText(text)) return null
            // "escreve pra ele que..." é discurso indireto: o Claude reescreve melhor.
            if (rx("""^(?:para|pra|pro|ao|a)\s+(?:ele|ela|eles|elas|o|a)\b|^que\s""").containsMatchIn(tn)) return null
            // pedido de redação ("escreve um email pro chefe...") e dados pessoais ("digita meu email") vão para o Claude
            if (rx("""^(?:um|uma)\s+(?:email|e\s+mail|mensagem|texto|recado|resposta|carta|post|comentario|resumo|bilhete|poema|historia|legenda|convite|parabens|elogio|agradecimento|desculpa|pedido)\b|^(?:um|uma)\s+\S+\s+(?:\S+\s+)?(?:pra|para|pro)\s""").containsMatchIn(tn)) return null
            if (rx("""\b(?:meu|minha|meus|minhas)\s+(?:email|e\s+mail|senha|cpf|rg|endereco|telefone|numero|cartao|cep|dados|conta|pix|chave|login|usuario|data\s+de\s+nascimento)\b|\b(?:cpf|senha|endereco\s+da\s+minha|numero\s+do\s+cartao|codigo\s+de\s+verificacao)\b""").containsMatchIn(tn)) return null
            if (rx("""^(?:isso|isto|aquilo|ai|ali|aqui|la)(?:\s+(?:ai|ali|aqui|la))?$""").matches(tn) || rx("""^(?:no|na|o|a|em)?\s*(?:primeir|segund|terceir|quart|ultim)\S*\s+campo""").containsMatchIn(tn)) return null
            if (rx("""^(?:o\s+|a\s+)?(?:meu|minha|meus|minhas|seu|sua)\s+(?:email|e\s+mail|senha|cpf|rg|endereco|telefone|numero|cartao|cep|nome|dados|conta|pix|chave|login|usuario|data\s+de\s+nascimento)\b|^(?:a\s+)?senha\b|^(?:o\s+)?codigo\b|^(?:o\s+)?formulario\b|\bcom\s+(?:os\s+)?meus\s+dados\b""").containsMatchIn(tn)) return null
            if (COMPOUND.containsMatchIn(" $tn")) return null
            if (text.isNotBlank()) return Cmd.Type(text, submit = mm.has(2), append = false)
            return null
        }
        // "acrescenta obrigado", "completa a frase com até amanhã". Só o que é texto mesmo: "completa dizendo que…", "completa o cadastro"
        // e "acrescenta uma frase…" são ordens (até a v1.0.17 a própria ordem ia parar no campo).
        m("""(acrescenta|acrescente|acrescentar|completa|complete|completar|adiciona|adicione|adicionar)$F\s*:?\s+(.+)""")?.let { mm ->
            var text = mm.gTail(2)
            val into = rxi("""^(?:(?:o|ao|no)\s+texto|(?:a|à|na)\s+(?:frase|mensagem)|a\s+palavra|no\s+final|no\s+fim)(?:\s*:\s*|\s+)(?=\S)""").find(text)
            if (into != null) text = text.substring(into.range.last + 1)
            val with = if (mm.s(1).startsWith("complet")) rxi("""^com(?:\s*:\s*|\s+)(?=\S)""").find(text) else null
            if (with != null) text = text.substring(with.range.last + 1)
            if (!mm.s(1).startsWith("acrescent") && into == null && with == null) return null
            text = text.trim().trim('"', '“', '”', '\'')
            val tn = norm(text)
            if (tn.isEmpty() || aboutText(text) || COMPOSE.containsMatchIn(tn) || COMPOUND.containsMatchIn(" $tn") ||
                rx("""^(?:isso|isto|aquilo|ele|ela|esse|essa)(?:\s+(?:ai|ali|aqui|la))?$""").matches(tn) ||
                rx("""\b(?:carrinho|lista|playlist|favoritos|contato|agenda|sacola|grupo|lembrete|evento)\b""").containsMatchIn(tn) ||
                rx("""^(?:o\s+|a\s+|os\s+|as\s+)?(?:meu|minha|meus|minhas|seu|sua)\s""").containsMatchIn(tn)) return null
            return Cmd.Type(text, submit = false, append = true)
        }

        // ---- abrir site ----
        m("""(?:abre|abra|abrir|entra|entre|entrar|acessa|acesse|acessar|vai|va|ir)(?:\s+(?:no|em|o|na|para|pra|pro))?(?:\s+site(?:\s+(?:do|da|de))?)?\s+(.+)""")?.let { mm ->
            val g1 = mm.g(1).trim().trimEnd('.')
            val spoken = norm(g1)
            val u = when {
                !g1.contains(' ') -> g1.lowercase(Locale.ROOT)
                spoken.contains(" ponto ") && spoken.split(' ').size <= 6 -> spoken.replace(" ponto com ponto br", ".com.br").replace(" ponto com", ".com")
                    .replace(" ponto br", ".br").replace(" ponto ", ".").replace(" ", "")
                else -> ""
            }
            if (u.isNotEmpty() && URL_RE.matches(u)) return Cmd.OpenUrl(if (u.startsWith("http")) u else "https://$u")
        }

        // ---- busca contextual ("pesquisa X") ----
        if (appSearch(c) != null) return null   // "pesquisa X no iFood": parseSequence abre o app e pesquisa
        m("""(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar|da\s+uma\s+pesquisada(?:\s+(?:em|sobre))?)$F(?:\s+(?:por|sobre))?\s+(.+)""")?.let { mm ->
            val q = mm.g(1)
            if (okQuery(q) && q.split(' ').size <= 12) return Cmd.WebSearch(q, "smart")
            return null
        }

        // ---- onde fica / destacar ----
        m("""(?:me\s+)?(?:mostra|mostre|mostrar|indica|indique|aponta|aponte|destaca|destaque)\s+(?:onde\s+(?:fica|esta|ta)|o\s+lugar\s+d[oa]s?)(?:\s+(?:o|a|os|as))?\s+(.+)|onde\s+(?:que\s+)?(?:fica|esta|ta)(?:\s+(?:o|a|os|as))?\s+(.+)|(?:destaca|destaque)\s+(?:(?:o|a|os|as)\s+)?(.+)|cade\s+(?:o\s+|a\s+|os\s+|as\s+)?(.+)""")?.let { mm ->
            val k = listOf(1, 2, 3, 4).first { mm.has(it) }
            val t = mm.g(k)
            if (!vagueTarget(norm(t)) && t.split(' ').size <= (if (k == 4) 3 else 6)) return Cmd.Highlight(t)
            return null
        }

        // ---- tocar em algo pelo nome ----
        m("""(?:segura|segure|segurar|pressiona\s+e\s+segura|(?:clica|clique|toca|toque|aperta|aperte)\s+e\s+segura|toque\s+longo|da\s+um\s+toque\s+longo|clique\s+longo|(?:mantem|mantenha|manter)\s+pressionad[oa])(?:\s+(?:em|no|na|o|a))?\s+(.+)""")?.let { mm ->
            val t = mm.g(1); val tn = norm(t)
            if (!vagueTarget(tn) && t.split(' ').size <= 6 && !COMPOUND.containsMatchIn(" " + mm.s(1))) return Cmd.Tap(t, long = true)
            return null
        }
        m("""(toca|toque|tocar|clica|clique|clicar|aperta|aperte|apertar|pressiona|pressione|pressionar|seleciona|selecione|selecionar|escolhe|escolha|escolher|marca|marque|desmarca|desmarque|entra|entre|entrar)$F(?:\s+(?:no|na|nos|nas|em|o|a|os|as|sobre|ali\s+em|ali\s+no|ali\s+na))?\s+(.+)""")?.let { mm ->
            val verb = mm.s(1)
            val t = mm.g(2); val tn = norm(t)
            if (vagueTarget(tn) || t.split(' ').size > 6 || COMPOUND.containsMatchIn(" " + mm.s(2))) return null
            if (verb.startsWith("toc") || verb.startsWith("toq")) {
                // "toca uma música", "toca rock", "toca o barco": tocar = reproduzir, não tocar na tela
                if (!rx("""^(?:toca|toque|tocar)\s+(?:no|na|nos|nas|em|sobre)\b""").containsMatchIn(s) && MUSIC_WORDS.containsMatchIn(tn)) return null
            }
            if (verb.startsWith("marc") || verb.startsWith("desmarc")) {
                if (rx("""^(?:um|uma|o\s+\S+\s+n[ao]|a\s+\S+\s+n[ao])\b|\b(?:na|no)\s+(?:foto|post|video|publicacao|story|comentario)\b""").containsMatchIn(tn)) return null
            }
            if (verb.startsWith("entr")) {
                val nm = tn.replace(rx("""^(?:o|a|os|as)\s+"""), "")
                if (nm in NOT_APPS) return null
                if (appish(nm)) return Cmd.OpenApp(t.replace(rxi("""^(?:o|a|os|as)\s+"""), ""))
            }
            return Cmd.Tap(t)
        }

        m("""(?:sai|sair|saia|fecha|fechar|feche)\s+(?:dessa|desta|essa|esta|a)\s+(?:tela|pagina)""")?.let { return Cmd.Global("back") }
        // ---- "fecha o YouTube", "sai do WhatsApp": vale se for o app da frente (o LocalRouter confere); senão → Claude ----
        m("""(?:fecha|fechar|feche|sai|sair|saia|encerra|encerrar)(?:\s+(?:o|a|os|as|do|da|dos|das|de))?(?:\s+(?:app|aplicativo))?(?:\s+(?:do|da|de))?\s+(.+)""")?.let { mm ->
            val name = mm.g(1); val nn = norm(name)
            if (name.split(' ').size <= 3 && nn.length >= 2 && nn !in NOT_APPS && nn !in SCREEN_NOUNS && !vagueTarget(nn) &&
                !COMPOUND.containsMatchIn(" " + mm.s(1)) && !rx("""^(?:de|do|da|dos|das|dess[ea]s?|dest[ea]s?|tela|teclado|sessao|aplicativos?|apps?)\b""").containsMatchIn(nn)) return Cmd.CloseApp(name)
        }
        if (rx("""^(?:fecha|fechar|feche|sai|sair|saia|encerra|encerrar|mata|matar|finaliza|finalizar)\s""").containsMatchIn(s)) return null

        // ---- abrir app (o executor confere se existe; se não, tenta tocar no item com esse nome) ----
        m("""(abre|abra|abrir|abri|inicia|inicie|iniciar|executa|executar|roda|entra|entre|entrar|vai|va|volta|voltar|(?:troca|trocar|muda|mudar|passa|passar)(?=\s+(?:para|pra|pro|pras|pros)\s))$F(?:\s+(?:no|na|nos|nas|pro|pra|pros|pras|para\s+os|para\s+as|para\s+o|para\s+a|para|o|a|os|as|em))?(?:\s+(app|aplicativo))?(?:\s+(?:do|da|de))?\s+(.+)""")?.let { mm ->
            var name = mm.g(3).replace(rxi("""^(?:o|a|os|as)\s+(?=\S{3,})"""), "")
            var nn = norm(name)
            // "abre minhas mensagens" → mensagens
            rx("""^(?:meu|minha|meus|minhas)\s+(?=\S)""").find(nn)?.let { p ->
                val cut = name.indexOfFirst { it.isWhitespace() }.let { if (it < 0) 0 else it }
                name = name.substring(cut).trim(); nn = norm(name)
            }
            if (COMPOUND.containsMatchIn(" " + mm.s(3)) || name.split(' ').size > 4 || vagueTarget(nn)) return null
            if (nn in NOT_APPS || nn in SCREEN_NOUNS || nn.split(' ').firstOrNull() in setOf("de", "do", "da", "dos", "das")) return null
            val verb = mm.s(1)
            // "vai pra casa", "volta amanhã", "vai chover": com vai/volta/entra só abre app conhecido ou dito como app
            if (verb.startsWith("v") || verb.startsWith("entr") || verb.startsWith("troc") || verb.startsWith("mud") || verb.startsWith("pass")) {
                if (!mm.has(2) && !appish(nn)) return null
            }
            return Cmd.OpenApp(name, app = mm.has(2))
        }

        return null
    }

    // ---------------- texto a digitar × ordem sobre o texto ----------------

    private const val SAYING = """(?:dizendo|falando|escrevendo|avisando|informando|explicando|perguntando|pedindo|contando|comentando|respondendo|agradecendo)"""
    /** "(digitado) dizendo que…", "que eu chego às 8": discurso indireto, quem escreve bem é o Claude. */
    private val INDIRECT = Regex("""^(?:(?:que\s+)?(?:eu\s+)?(?:ja\s+)?(?:digitad[oa]s?|escrit[oa]s?|digitei|escrevi)\s+)?(?:$SAYING|que)\b""")
    /** "de novo", "a mesma coisa", "o que eu falar", "qualquer coisa": fala do texto, não é o texto. */
    private val REFERS = Regex("""^(?:de\s+novo|outra\s+vez|novamente|(?:a|essa)\s+mesma\s+(?:coisa|frase|mensagem|palavra)|o\s+mesmo(?:\s+texto)?|o\s+que\s+(?:eu|voce|vc|ele|ela|esta|ta|tem|foi|estiver)\b.*|(?:qualquer|alguma|outra)\s+(?:coisa|frase|mensagem|palavra)|algo|algum\s+texto)$""")
    /** "na conversa…", "no assunto…", "embaixo…", "depois disso…": diz onde escrever. */
    private val PLACE = Regex("""^(?:(?:n[oa]s?|ness[ea]s?|nest[ea]s?|naquel[ea]s?)\s+(?:conversa|chat|grupo|whatsapp|zap|email|e\s+mail|mensagem|assunto|corpo|titulo|comentarios?|resposta|legenda|descricao|notas?|bloco|documento|planilha|celula|tela|linha|comeco|inicio|fim|final|meio|google|claude|chatgpt|gemini|parte|lugar)|embaixo|em\s+baixo|em\s+cima|ao\s+lado|(?:logo\s+)?abaixo|acima|em\s+seguida|(?:depois|antes)\s+d\w+)\b""")
    /** "em inglês…", "em maiúsculo…", "bem grande…", "com emoji…": diz como escrever. */
    private val STYLE = Regex("""^(?:(?:tudo\s+)?(?:em|com|no|na)\s+(?:ingles|espanhol|frances|italiano|alemao|japones|portugues|maiuscul\w+|minuscul\w+|negrito|italico|caixa\s+alta|letras?|emojis?)\b|bem\s+(?:grande|pequen\w+|formal|informal|educad\w+|curt\w+|resumid\w+|bonit\w+)\b)""")
    /** "o nome dela", "o número do pedido", "a data de hoje": o dado, que só dá para saber olhando. */
    private val DATUM = Regex("""^(?:o|a|os|as)\s+(?:nome|sobrenome|endereco|telefone|numero|celular|email|e\s+mail|cnpj|link|site|preco|valor|data|hora|titulo|assunto|placa|resultado|resposta|texto|trecho|conteudo|total|soma)(?:\s+(?:d[aeo]s?|del[ea]s?|dess[ea]|dest[ea]|que|aqui|ai|atual|complet[oa]|tod[oa])\b.*)?$""")
    private val STATES = Regex("""\s(?:é|está|tá|foi|era|ficou|vai|será|são|deu|mudou)\s""", RegexOption.IGNORE_CASE)
    /** Rótulo de campo depois de "no campo": "digita no campo nome João". */
    private val FIELD_NAME = Regex("""^(?:nome|sobrenome|email|e\s+mail|telefone|celular|endereco|rua|bairro|cidade|estado|cep|usuario|assunto|titulo|descricao|observac\w+|valor|quantidade|data|numero|complemento)\b""")

    private val LITERAL = Regex("""^\s*(digita|digite|digitar|acrescenta|acrescente|acrescentar)\s*:\s*(?=\S)""", RegexOption.IGNORE_CASE)
    private val LITERAL_SEND = Regex("""\s*,?\s+e\s+(?:pode\s+)?(?:envia|enviar|envie|manda|mandar|mande|pesquisa|pesquisar|busca|buscar|confirma|d[aá]\s+enter|aperta\s+(?:o\s+)?enter)\s*$""", RegexOption.IGNORE_CASE)
    /** Depois dos dois-pontos ainda veio a ordem ("acrescenta: dizendo que…", "digita: que eu chego…"): quem monta o texto é o Claude. */
    private val STILL_ORDER = Regex("""^(?:que\s|(?i:(?:e\s+)?(?:diz|fal|avis|inform|pergunt|explic|cont|mencion|escrev|coloc|ped)[aei]ndo\s))""")
    private val PRIVATE = Regex("""^(?:o\s+|a\s+)?(?:meu|minha|meus|minhas)\s+(?:email|e\s+mail|senha|cpf|rg|endereco|telefone|numero|cartao|cep|nome|dados|conta|pix|chave|login|usuario|data\s+de\s+nascimento)$""")

    /** "digita: Chego às oito", "acrescenta: e levo o bolo" (é assim que o Gemini manda): depois dos dois-pontos é o texto, palavra por palavra. */
    private fun literal(c: Core): Cmd? {
        val all = c.full.substring(c.start)
        val m = LITERAL.find(all) ?: return null
        var text = all.substring(m.range.last + 1).trim()
        val send = LITERAL_SEND.find(text)
        if (send != null) text = text.substring(0, send.range.first)
        text = text.trim().trim('"', '“', '”', '\'').let { if (it.isNotEmpty() && send == null) it + c.endPunct else it }
        if (text.isBlank() || PRIVATE.matches(norm(text)) || STILL_ORDER.containsMatchIn(text)) return null
        return Cmd.Type(text, submit = send != null, append = m.groupValues[1].startsWith("acrescent", ignoreCase = true))
    }

    /** O que foi dito depois de "digita"/"acrescenta" é uma ordem sobre o texto, e não o próprio texto? */
    private fun aboutText(text: String): Boolean {
        val tn = norm(text)
        return INDIRECT.containsMatchIn(tn) || REFERS.matches(tn) || PLACE.containsMatchIn(tn) || STYLE.containsMatchIn(tn) ||
            DATUM.matches(tn) && !STATES.containsMatchIn(" $text ")
    }

    /** "acrescenta uma frase…", "acrescenta mais uma linha", "completa com um agradecimento": pede para inventar o texto. */
    private val COMPOSE = Regex("""^(?:mais\s+)?(?:mais|outr[oa]s?|um|uma|uns|umas|dois|duas|tres|algum|alguma)\s+(?:coisas?|frases?|linhas?|palavras?|paragrafos?|textos?|mensagem|mensagens|emojis?|figurinhas?|pontos?|virgulas?|espacos?|itens|item|fotos?|imagens|imagem|links?|vez(?:es)?|agradecimento|despedida|saudacao|pedido|parte|assinatura|resumo|comentario)\b""")

    private const val LOG = """(?:(?:o|os|esse|este|meu|um)\s+)?(?:arquivo\s+(?:de\s+|do\s+)?)?(?:logs?|registro\s+do\s+jarvis)(?:\s+(?:do|deste|desse)\s+(?:jarvis|app|aplicativo)(?:\s+(?:do\s+)?jarvis)?(?:\s+agente)?)?"""
    private const val LOG_TO = """(?:\s+(?:com|para|pra|pro|no|na|ao|pelo|pela)\s+(?:o\s+|a\s+)?(.+))?"""
    private val LOG_NOBODY = setOf("ele", "ela", "mim", "voce", "vc", "a gente", "compartilhar", "enviar", "mandar", "alguem")

    /** Só a bateria do aparelho ("quanto de bateria", "tô com quanto de bateria"), não a do carro/drone/fone nem preço. */
    private val BATTERY_OK = setOf("quanto", "quanta", "quantos", "de", "tem", "ta", "esta", "estou", "to", "tou", "com", "a", "o", "minha", "meu", "nivel",
            "da", "do", "celular", "tablet", "telefone", "aparelho", "porcentagem", "por", "cento", "qual", "e", "ainda", "resta", "sobrou",
            "falta", "verificar", "verifica", "ver", "mostra", "status", "carga", "como", "no", "na", "agora", "bateria", "estado", "nivel",
            "percentual", "quantos", "restante", "tenho", "temos", "ainda", "sabe", "fala", "diz", "me", "informa", "informe", "olha", "checa", "em", "eu")
    private fun batteryOnly(s: String): Boolean {
        val ok = BATTERY_OK
        return s.split(' ').filter { it.isNotBlank() }.all { it in ok }
    }

    /** Só o espaço do aparelho ("quanto espaço livre tem"), não agenda, nuvem, RAM ou cartão de memória à venda. */
    private val STORAGE_OK = setOf("quanto", "quanta", "quantos", "de", "espaco", "livre", "tem", "ainda", "no", "na", "o", "a", "celular", "tablet",
            "telefone", "aparelho", "armazenamento", "memoria", "interna", "disponivel", "sobrando", "sobra", "resta", "qual", "e", "meu",
            "minha", "ta", "esta", "gigas", "giga", "gb", "tenho", "temos", "livres", "ocupado", "usado", "do", "da", "eu", "em")
    private fun storageOnly(s: String): Boolean {
        val ok = STORAGE_OK
        return s.split(' ').filter { it.isNotBlank() }.all { it in ok }
    }

    /** Busca com texto utilizável: nada de "isso", "esse produto", "o primeiro vídeo", nem um comando dentro. */
    private fun okQuery(q: String): Boolean {
        val qn = norm(q)
        if (qn.isEmpty() || vagueTarget(qn) || COMPOUND.containsMatchIn(" $qn")) return false
        return true
    }

    /** "pesquisa tênis nike no mercado livre" → (app, consulta); só para apps com busca própria. */
    private fun appSearch(c: Core): Pair<String, String>? {
        val mm = rx("""^(?:pesquisa|pesquise|pesquisar|procura|procure|procurar|busca|busque|buscar)(?:\s+(?:por|sobre))?\s+(.+?)\s+(?:no|na|nos|nas|dentro\s+do|dentro\s+da)\s+(.+)$""").matchEntire(c.s) ?: return null
        val app = mm.groupValues[2].trim()
        if (app !in SEARCH_APPS) return null
        val q = c.raw.substring(mm.groups[1]!!.range.first, mm.groups[1]!!.range.last + 1).trim()
        if (!okQuery(q)) return null
        return c.raw.substring(mm.groups[2]!!.range.first, mm.groups[2]!!.range.last + 1).trim() to q
    }

    /** Mensagem para um contato ("manda mensagem pro João dizendo que já vou", "Mandar mensagem para Maria: chego em 10 minutos"). */
    private fun message(c: Core): Cmd? {
        val s = c.s
        var who: String? = null
        var text: String? = null
        var asking = false
        // forma com dois-pontos (comum quando o Gemini reescreve)
        rx("""^$MSGHEAD(.+?)\s*$""").find(s)?.let { _ ->
            val colon = c.raw.indexOf(':')
            if (colon > 0) {
                rx("""^$MSGHEAD(.+)$""").matchEntire(s.substring(0, colon).trimEnd())?.let { hm ->
                    who = c.raw.substring(hm.groups[1]!!.range.first, hm.groups[1]!!.range.last + 1).trim()
                    text = c.full.substring(c.start + colon + 1).replace(POLITE_TAIL, "").trim().trim('"', '“', '”', '\'')
                }
            }
        }
        if (who == null) {
            val mm = rx("""^$MSGHEAD(.+?)\s+(dizendo|falando|escrito|perguntando|com\s+o\s+texto|que)\s+(.+)$""").matchEntire(s)
                ?: rx("""^(?:manda|mande|mandar|envia|envie|enviar)(?:\s+(?:no|pelo)\s+(?:whatsapp|zap|whats))?\s+(?:para|pra|pro|ao)\s+(.+?)\s+(dizendo|falando|escrito|perguntando|que)\s+(.+)$""").matchEntire(s)
                ?: return null
            who = c.raw.substring(mm.groups[1]!!.range.first, mm.groups[1]!!.range.last + 1).trim()
            asking = mm.groupValues[2] == "perguntando"
            val from = c.start + mm.groups[3]!!.range.first
            text = c.full.substring(from).replace(POLITE_TAIL, "").trim().trim('"', '“', '”', '\'')
        }
        val w = who!!.replace(rxi("""^(?:o|a)\s+"""), "").trim()
        val wn = norm(w); val tn = norm(text!!)
        if (w.isEmpty() || tn.isEmpty() || w.split(' ').size > 5) return null
        if (DEICTIC_START.containsMatchIn(wn) || rx("""^(?:seu|sua|quem|voce|vc|mim)\b""").containsMatchIn(wn)) return null
        // outro canal ("pelo Instagram"), pergunta indireta, pronome da 3ª pessoa ("pra ela me ligar") ou comando dentro do texto → Claude
        if (rx("""\b(?:pelo|pela|no|na|via|por)\s+(?:instagram|insta|telegram|sms|email|e\s+mail|messenger|facebook|linkedin|teams|direct|signal)\b""").containsMatchIn(wn)) return null
        if (asking) return null
        if (rx("""(?:^|\s)(?:ele|ela|eles|elas|dele|dela|deles|delas|lhe)(?:\s|$)""").containsMatchIn(tn)) return null
        if (COMPOUND.containsMatchIn(" $tn")) return null
        return Cmd.Message(w, text!!)
    }

    /** "me lembra de X às 8", "me lembra às 8 de X", "me lembra daqui a 10 minutos de X", "me avisa daqui a 5 minutos". */
    private fun lembrete(c: Core): Cmd? {
        val s = c.s
        val lm = rx("""^(me\s+)?(?:lembra|lembre|lembrar|avisa|avise|chama|chame)(\s*me)?(?=\s|$)""").find(s) ?: return null
        val restStart = lm.range.last + 1
        val rest = s.substring(restStart)
        val hasMe = lm.groups[1] != null || lm.groups[2] != null
        // "lembra o João de...", "avisa a Maria que...", "chama o uber..." = outra pessoa ou outra coisa → Claude
        if (!hasMe && rx("""^\s*(?:o|a|os|as|ao|aos|ele|ela|eles|elas|todo\s+mundo|o\s+pessoal|a\s+gente)\s+(?!\d)(?!(?:uma|duas|tres|quatro|cinco|seis|sete|oito|nove|dez|onze|doze|meia|meio)\b)""").containsMatchIn(rest)) return null
        fun label(endInRest: Int): String? = labelAt(c, restStart, endInRest)
        // tempo primeiro: "às 8 de tomar o remédio", "daqui a 10 minutos de tirar o bolo"
        rx("""^\s+(?:amanha\s+|hoje\s+)?(?:as|a|ao|pras|para\s+as)\s+""").find(rest)?.let { head ->
            val body = rest.substring(head.range.last + 1)
            for (sep in rx("""\s(?:de|que|pra|para)\s""").findAll(body).toList().asReversed()) {
                val tp = parseTime(body.substring(0, sep.range.first)) ?: continue
                val lab = c.raw.substring(restStart + head.range.last + 1 + sep.range.last + 1).trim().replaceFirstChar { it.uppercase() }
                if (lab.isNotEmpty()) return Cmd.Alarm(tp.first, tp.second, lab)
            }
        }
        rx("""^\s+(?:daqui\s+a|daqui|em|dentro\s+de)\s+(.+?)\s+(?:de|que|pra|para)\s+(.+)$""").find(rest)?.let { tm ->
            parseDuration(tm.groupValues[1])?.let { sec ->
                val lab = c.raw.substring(restStart + tm.groups[2]!!.range.first).trim().replaceFirstChar { it.uppercase() }
                return Cmd.Timer(sec, lab)
            }
        }
        splitTail(rest, rx("""(?:^|\s)(?:daqui\s+a|daqui|em|dentro\s+de)\s""")) { parseDuration(it) != null }?.let { (end, tail) ->
            return Cmd.Timer(parseDuration(tail)!!, label(end) ?: "Jarvis")
        }
        splitTail(rest, rx("""(?:^|\s)(?:amanha\s+|hoje\s+)?(?:as|a|ao|pras|para\s+as)\s""")) { parseTime(it) != null }?.let { (end, tail) ->
            val (h, mi) = parseTime(tail)!!
            return Cmd.Alarm(h, mi, label(end))
        }
        return null
    }

    private fun labelAt(c: Core, restStart: Int, endInRest: Int): String? {
        var l = c.raw.substring(restStart, restStart + endInRest).trim()
        l = l.replace(rxi("""^(?:de|do|da|dos|das|que|pra|para)\s+"""), "").trim()
        return l.takeIf { it.isNotEmpty() }?.replaceFirstChar { it.uppercase() }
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
        is Cmd.Level -> true
        else -> false
    }

    private val TIMES = Regex("""^(.+?)\s+(?:mais\s+)?(\d{1,2}|uma|duas|dois|tres|quatro|cinco|seis|sete|oito|nove|dez)\s+vez(?:es)?$""")

    private fun repeatCmd(s: String): Cmd? {
        val t = s.replace(rx("""\s+"""), " ").trim()
        TIMES.matchEntire(t)?.let { m ->
            val n = parseNumber(m.groupValues[2]) ?: return@let
            val base = parse(m.groupValues[1])
            if (n in 1..10 && repeatable(base)) return if (n == 1) base else Cmd.Repeat(base!!, n)
        }
        // "volta 3 telas", "volta duas páginas"
        rx("""^(?:volta|voltar|volte|retorna)\s+(\d{1,2}|uma|duas|dois|tres|quatro|cinco|seis|sete|oito|nove|dez)\s+(?:telas|paginas|tela|pagina)$""").matchEntire(t)?.let { m ->
            val n = parseNumber(m.groupValues[1]) ?: return@let
            if (n in 1..10) return if (n == 1) Cmd.Global("back") else Cmd.Repeat(Cmd.Global("back"), n)
        }
        val toks = t.split(' ')
        if (toks.size in 2..6) {
            // "volta volta volta", "desce desce", "proxima proxima"
            if (toks.all { it == toks[0] }) parse(toks[0])?.takeIf { repeatable(it) }?.let { return Cmd.Repeat(it, toks.size) }
            // "pra baixo pra baixo"
            if (toks.size % 2 == 0) {
                val half = toks.size / 2
                val a = toks.subList(0, half).joinToString(" ")
                if (a == toks.subList(half, toks.size).joinToString(" ")) parse(a)?.takeIf { repeatable(it) }?.let { return Cmd.Repeat(it, 2) }
            }
        }
        return null
    }

    private val ALIAS_DEF = Regex("""^(?:salva|salve|salvar|cria|crie|criar|define|defina|adiciona|adicione|guarda|guarde|coloca|coloque)\s+(?:o\s+|um\s+)?apelido\s+(.+?)\s+(?:para|pra|pro|no|na)\s+(?:o\s+|a\s+)?(?:(contato|app|aplicativo)\s+)?(.+)$""")
    /** "apelido banco é o app Itaú". Só com a palavra "apelido": "o nome dele é João" é conversa. */
    private val ALIAS_DEF2 = Regex("""^(?:o\s+)?apelido\s+(.+?)\s+(?:e|significa|quer\s+dizer)\s+(?:o\s+|a\s+)?(?:(contato|app|aplicativo)\s+)?(.+)$""")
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

    /**
     * Chave de comparação de um gatilho: minúsculas, sem acentos e pontuação, sem "Jarvis"/"ei Jarvis" nas pontas e sem
     * "por favor" no fim. (Não tira "bom", "agora", "aí": "bom dia" continua "bom dia".)
     */
    fun key(input: String): String {
        val t = norm(input).split(' ').filter { it.isNotBlank() }.toMutableList()
        while (t.isNotEmpty()) {
            if (t[0] == "jarvis") { t.removeAt(0); continue }
            if (t.size >= 2 && t[1] == "jarvis" && t[0] in setOf("ei", "ok", "oi", "o", "oh", "ola", "hey", "fala", "alo")) { t.removeAt(0); t.removeAt(0); continue }
            break
        }
        while (t.isNotEmpty()) {
            if (t.last() == "jarvis") { t.removeAt(t.size - 1); continue }
            if (t.size >= 2 && t[t.size - 2] == "por" && (t.last() == "favor" || t.last() == "gentileza")) { t.removeAt(t.size - 1); t.removeAt(t.size - 1); continue }
            break
        }
        return t.joinToString(" ")
    }

    // ---------------- parar / encerrar (o LocalRouter testa isto antes de tudo) ----------------

    private val STOP_RE = Regex("""^(?:(?:jarvis|ei\s+jarvis|o\s+jarvis)\s+)?(?:(?:pode|ja|agora)\s+)?(?:para|pare|parar|cancela|cancelar|chega|stop|interrompe|interromper)(?:\s+(?:tudo|isso|ai|jarvis|com\s+isso|por\s+favor|agora|ja|o\s+que\s+(?:voce|vc)\s+(?:ta|esta)\s+fazendo))*$""")
    private val END_RE = Regex("""^(?:(?:jarvis|ei\s+jarvis)\s+)?(?:(?:pode\s+)?(?:desligar|desliga|encerrar|encerra)(?:\s+(?:o\s+microfone|a\s+escuta|o\s+jarvis))?|tchau(?:\s+tchau)?|ate\s+mais|ate\s+logo|(?:pode\s+)?(?:parar|para|pare)\s+de\s+(?:ouvir|escutar)|obrigado\s+jarvis|valeu\s+jarvis|boa\s+noite\s+jarvis)(?:\s+jarvis)?$""")

    /** "para", "para aí", "pode parar", "para jarvis", "já chega", "cancela isso", "para com isso": interrompe a tarefa. */
    fun isStop(raw: String): Boolean = STOP_RE.matches(norm(raw))

    /** "tchau", "até mais", "pode desligar", "desliga o microfone", "para de ouvir": desliga a escuta. */
    fun isEndSession(raw: String): Boolean = END_RE.matches(norm(raw))

    /**
     * Gatilho de atalho que roubaria outra coisa: resposta de confirmação ("sim", "não", "pode", "ok", "isso"), palavra de parar
     * ("para", "tchau"), número (escolhe item com os números na tela) ou comando que já existe. null = pode usar.
     * O LocalRouter.macroSet deve recusar o gatilho quando isto não for null (o atalho é expandido ANTES da confirmação pendente).
     */
    fun reservedTrigger(trigger: String): String? {
        val k = key(trigger)
        if (k.isEmpty()) return "vazio"
        if (answer(k) != null) return "resposta"
        if (isStop(k) || isEndSession(k)) return "parar"
        if (k.split(' ').all { isNumberWord(it) }) return "numero"
        if (parse(trigger) != null || parseSequence(trigger) != null) return "comando"
        return null
    }

    private fun macro(c: Core): Cmd? {
        val s = c.s
        rx("""^(?:esquece|esqueca|esquecer|apaga|apague|apagar|remove|remova|remover|exclui|exclua|excluir|deleta|tira)\s+(?:o\s+)?atalho\s+(?:do\s+|da\s+|de\s+)?(.+)$""").find(s)?.let { m ->
            return Cmd.MacroDel(c.raw.substring(m.groups[1]!!.range.first).trim().trim('"', '“', '”'))
        }
        if (rx("""^(?:(?:quais\s+(?:sao\s+)?|lista\s+|listar\s+|mostra\s+|mostre\s+|me\s+diz\s+|fala\s+)(?:os\s+|meus\s+|os\s+meus\s+)?|(?:os\s+)?meus\s+)atalhos(?:\s+(?:que\s+)?(?:eu\s+)?(?:tenho|criei|salvos))?$""").matches(s)) return Cmd.MacroList
        val head = MACRO_HEAD.find(s) ?: return null
        val restStart = head.range.last + 1
        // 1) separador explícito no texto original: vírgula, dois-pontos ou aspas
        rx("""^\s*["“]?([^,:"”]{1,60}?)["”]?\s*[,:]\s*(.+)$""").find(c.raw.substring(restStart))?.let { m ->
            val trig = m.groupValues[1].trim(); var body = m.groupValues[2].trim()
            body = body.replace(rxi("""^(?:(?:você|voce|vc)\s+)?(?:faz|faça|faca|fazer|executa|execute)\s+"""), "")
            if (trig.isNotEmpty() && body.isNotEmpty()) return Cmd.MacroSet(trig, body)
        }
        // 2) sem pontuação (reconhecedor de voz): procura a divisão em que o resto é um comando
        val toks = rx("""\S+""").findAll(s.substring(restStart)).map { it.range.first + restStart }.toList()
        for (k in 1 until toks.size.coerceAtMost(9)) {
            val trig = c.raw.substring(restStart, toks[k]).trim()
            var bodyS = s.substring(toks[k])
            var bodyStart = toks[k]
            MACRO_SEP.find(bodyS)?.let { sep -> bodyStart += sep.range.last + 1; bodyS = s.substring(bodyStart) }
            val body = c.raw.substring(bodyStart).trim()
            if (body.isEmpty()) continue
            val explicitSep = bodyStart != toks[k]
            val isCmd = parse(body)?.let { it !is Cmd.Again && it !is Cmd.MacroSet && it !is Cmd.Number && it !is Cmd.More } == true || parseSequence(body) != null
            if (isCmd || explicitSep) return Cmd.MacroSet(trig, body)
        }
        return null
    }

    private val NUM_LEAD = Regex("""^(?:(toca|toque|tocar|clica|clique|clicar|aperta|aperte|apertar|seleciona|selecione|selecionar|escolhe|escolha|escolher|abre|abra|abrir|vai|va|segura|segure|segurar)\s+)?(?:(?:no|na|o|a|em|pro|pra)\s+)?(?:(numero|item|quadro|quadrado|quadradinho|celula|opcao|rotulo)\s+)?(.+)$""")

    /** "7", "o sete", "número 12", "toca no número 3" → Cmd.Number. Só o número, sem mais nada. */
    private fun bareNumber(s: String): Cmd.Number? {
        val m = NUM_LEAD.find(s.replace(rx("""\s+"""), " ").trim()) ?: return null
        val verb = m.groupValues[1]
        val noun = m.groupValues[2]
        if (verb.isNotEmpty() && noun.isEmpty()) return null           // "toca no 7" continua sendo toque pelo nome "7"
        val toks = m.groupValues[3].split(' ').filter { it.isNotBlank() }
        if (toks.isEmpty() || toks.size > 5) return null
        val v = strictNumber(toks) ?: return null
        if (v < 1 || v > 999) return null
        return Cmd.Number(v, explicit = noun.isNotEmpty(), long = verb.startsWith("segur"))
    }

    // ---------------- vários comandos numa frase (v1.0.12) ----------------

    private val CONNECTOR = Regex("""\s+(?:e\s+depois|e\s+em\s+seguida|e\s+entao|e\s+ai|e\s+tambem|depois|em\s+seguida|e)\s+""")
    private val CARRY_TAP = Regex("""^(?:em|no|na|nos|nas)\s+(.+)$""")
    private val NUMERAL_START = Regex("""^(?:\d|meia\b|meio\b|um\b|uma\b|dois\b|duas\b|tres\b|quatro\b|cinco\b|seis\b|sete\b|oito\b|nove\b|dez\b|onze\b|doze\b|treze\b|quatorze\b|catorze\b|quinze\b|dezesseis\b|dezessete\b|dezoito\b|dezenove\b|vinte\b|trinta\b|quarenta\b|cinquenta\b|sessenta\b|setenta\b|oitenta\b|noventa\b|cem\b|cento\b)""")

    /** Comandos "fechados": não carregam texto livre, então é seguro cortar a frase depois deles. */
    private fun closed(c: Cmd): Boolean = when (c) {
        is Cmd.Global, is Cmd.Scroll, is Cmd.Next, is Cmd.Media, is Cmd.Volume, is Cmd.Ringer, is Cmd.Brightness,
        is Cmd.Rotation, is Cmd.Torch, is Cmd.Toggle, is Cmd.ShowAlarms, is Cmd.OpenApp, is Cmd.OpenUrl, is Cmd.Settings,
        is Cmd.Camera, is Cmd.Zoom, is Cmd.Field, is Cmd.Tap, is Cmd.Marks, is Cmd.Undo, is Cmd.CloseApp -> true
        is Cmd.Repeat -> closed(c.cmd)
        is Cmd.Timer -> c.label == "Jarvis"
        is Cmd.Alarm -> c.label == null
        else -> false
    }

    /**
     * "abre o youtube e pesquisa gatos", "volta e abre o whatsapp", "toca em Wi-Fi e depois em Avançado":
     * devolve os comandos em ordem (com o trecho original de cada um) quando TODAS as partes são comandos locais.
     * Só corta depois de um comando fechado; a última parte pode ser qualquer comando. null = não é sequência.
     * Também: "pesquisa X no iFood" → [abre o iFood, pesquisa X].
     */
    fun parseSequence(input: String): List<Pair<String, Cmd>>? {
        val c = core(input) ?: return null
        appSearch(c)?.let { (app, q) -> return listOf("abre o $app" to Cmd.OpenApp(app), "pesquisa $q" to Cmd.WebSearch(q, "smart")) }
        val conns = CONNECTOR.findAll(c.s).toList()
            .filter { k -> !NUMERAL_START.containsMatchIn(c.s.substring(k.range.last + 1)) }   // "1 minuto e 30", "sete e meia"
        if (conns.isEmpty() || conns.size > 6) return null
        fun one(text: String, prev: Cmd?): Cmd? {
            parse(text)?.let { return if (it is Cmd.Again || it is Cmd.Number || it is Cmd.More || it is Cmd.MacroSet || it is Cmd.MacroDel || it is Cmd.AliasSet || it is Cmd.AliasDel || it is Cmd.Nop || it is Cmd.Level) null else it }
            if (prev is Cmd.Tap) CARRY_TAP.find(norm(text))?.let {
                val raw = text.trim().replace(rx("""^\S+\s+"""), "")
                if (raw.isNotBlank() && raw.split(' ').size <= 6 && !vagueTarget(norm(raw))) return Cmd.Tap(raw, prev.long)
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
        val seq = rec(0, null, 0)?.takeIf { it.size >= 2 } ?: return null
        // "abre o Waze e me leva pra casa": a rota iria para o Google Maps, não para o app aberto
        for (i in 1 until seq.size) {
            val st = seq[i].second
            if ((st is Cmd.Navigate || st is Cmd.MapSearch) && seq.take(i).any { it.second is Cmd.OpenApp && norm((it.second as Cmd.OpenApp).name) !in setOf("maps", "google maps", "mapa", "mapas") }) return null
        }
        return seq
    }

    /** Frases só de rolagem ("rola pra baixo", "desce mais um pouco", "pra cima", "arrasta pra cima"). */
    private fun scrollDir(s: String): String? {
        val t = s.replace(rx("""\s+"""), " ").trim()
        val toks = t.split(' ')
        if (toks.size > 8) return null
        val filler = setOf("rola", "rolar", "role", "desce", "descer", "desca", "sobe", "subir", "suba", "vai", "va", "joga", "passa",
            "arrasta", "arrastar", "puxa", "puxar", "desliza", "deslizar", "deslize", "empurra", "continua", "continuar", "rolando", "descendo", "subindo",
            "para", "pra", "pro", "baixo", "embaixo", "cima", "direita",
            "esquerda", "lado", "mais", "um", "pouco", "pouquinho", "a", "o", "tela", "pagina", "lista", "la", "ai", "agora", "so", "bem", "de", "novo",
            "isso", "ainda", "outra", "vez", "conversa", "chat", "feed", "dedo")
        if (toks.any { it !in filler }) return null
        val finger = setOf("arrasta", "arrastar", "puxa", "puxar", "desliza", "deslizar", "deslize", "empurra")
        val verb = setOf("rola", "rolar", "role", "desce", "descer", "desca", "sobe", "subir", "suba", "vai", "va", "joga", "passa", "continua", "continuar") + finger
        val hasVerb = toks.any { it in verb }
        val down = toks.contains("baixo") || toks.contains("embaixo") || (toks.any { it in setOf("desce", "descer", "desca", "descendo") })
        val up = toks.contains("cima") || toks.any { it in setOf("sobe", "subir", "suba", "subindo") }
        val right = toks.contains("direita")
        val left = toks.contains("esquerda")
        if (!hasVerb && toks.size > 6) return null
        if (!hasVerb && !(down || up || right || left)) return null
        // verbo de dedo ("arrasta/desliza/puxa pra cima") diz para onde o DEDO vai; a tela rola para o outro lado
        val inv = toks.any { it in finger }
        val dir = when {
            right -> "right"
            left -> "left"
            down && !up -> "down"
            up && !down -> "up"
            hasVerb && toks.size <= 3 && (toks.contains("rola") || toks.contains("rolar") || toks.contains("role") || toks.contains("continua")) -> "down"
            else -> null
        } ?: return null
        if (!inv) return dir
        return when (dir) { "up" -> "down"; "down" -> "up"; "left" -> "right"; else -> "left" }
    }

    /** Lista para a tela "Ver comandos" do app. */
    val HELP = """
NAVEGAÇÃO
• volta / volta mais uma tela / volta 3 telas • tela inicial / sai do app • apps recentes • app anterior / troca de app
• fecha todos os apps • abre as notificações / fecha as notificações
• limpa as notificações • painel rápido • fecha o teclado • tela dividida • bloqueia a tela • tira um print • menu de desligar

ROLAGEM E GESTOS
• rola pra baixo / pra cima / pra direita • desce mais um pouco • vai pro final / pro topo da página
• arrasta pra cima / desliza pra esquerda (direção do dedo)
• desce até Configurações avançadas (rola procurando o item)
• próxima / anterior (foto, vídeo, slide) • passa as fotos • dá zoom / tira o zoom

NÚMEROS NA TELA (para tocar em qualquer coisa sem dizer o nome)
• mostra os números → aparece um número em cada item → diga só "sete" (ou "segura o número 7")
• mostra a grade → quadros numerados sobre a tela toda (mapas, fotos, jogos) → "quadro 23"
• esconde os números / esconde a grade

VÁRIOS COMANDOS NUMA FRASE
• volta e abre o WhatsApp • abre o YouTube e pesquisa gatos • liga o Bluetooth e abre o Spotify
• toca em Conexões e depois em Wi‑Fi • volume 30 e brilho 50 • pesquisa pizza no iFood (abre o app e pesquisa)

TOCAR E DIGITAR (procura o item pelo nome na tela, sem chamar a IA)
• toca em Enviar / clica em Configurações / seleciona Wi‑Fi • toca na lupa / toca em pesquisar • segura a mensagem
• mostra onde fica o NFC / onde está o botão de pagar / cadê o Wi‑Fi
• digita bom dia / escreve oi tudo bem e envia • acrescenta obrigado
• cola / seleciona tudo / apaga o texto / aperta enter / envia / pode mandar
• com o cursor no texto: copia / copia tudo / recorta / apaga a última palavra / apaga a última frase / nova linha

APPS, SITES E BUSCAS
• abre o WhatsApp / abre a calculadora / volta pro Chrome / troca pro WhatsApp • abre youtube.com
• fecha o YouTube (com ele na tela) • vai para as configurações
• pesquisa receita de bolo • pesquisa no Google X • pesquisa X no YouTube • toca Legião no Spotify
• me leva até Cuiabá • pesquisa posto no Maps • farmácia mais próxima

MÍDIA E SOM
• pausa / continua / próxima música / música anterior • volume 50 / volume máximo / mais alto / mais baixo
• aumenta o volume em 10 • volume zero • só "aumenta" ou "abaixa um pouco" (o som, ou o que você acabou de ajustar)
• silencia / tira o mudo • modo silencioso / vibrar / normal

TELA E CONEXÕES
• brilho 70 / brilho máximo / mais brilho / brilho automático • ativa ou trava a rotação
• liga/desliga Wi‑Fi, Bluetooth, NFC, modo avião, localização, dados móveis, economia de energia, não perturbe, modo escuro, roteador
• lanterna / desliga a lanterna • abre as configurações de bateria (wifi, som, tela, conexões...)

TEMPO E CONTAS
• que horas são • que dia é hoje • alarme às 6 e meia • alarme quinze pras oito • me acorda às 7
• me lembra de tomar remédio às 8 • timer de 5 minutos • timer de 1h30 • me avisa daqui a 10 minutos • mostra os alarmes
• quanto é 15% de 200 • 25 vezes 4 • raiz quadrada de 81 • 200 mais 10% • 5 ao quadrado

APARELHO
• quanto de bateria tem • quanto espaço livre • estou no Wi‑Fi? • versão do Android • que app é esse
• compartilha o log / manda o log pro Claude / copia o log (quando algo der errado)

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
• quando eu disser bom dia, abre o Spotify e volume 30 • meus atalhos • esquece o atalho bom dia

REPETIR E PARAR
• de novo / repete • parar (interrompe) • tchau (desliga a escuta)
• "obrigado", "beleza" e "espera" não atrapalham o que ele está fazendo nem gastam a IA

Frases com "não" na frente ("não volta", "não precisa fechar") não executam nada.
Tudo que não estiver aqui vai para o Claude, que vê a tela e resolve em vários passos.
""".trimIndent()
}
