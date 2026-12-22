package com.wesley.jarvisagente

/**
 * Regras de texto da voz em tempo real (Gemini). Kotlin puro, sem Android: testado em tests/LiveTextTest.kt.
 *  - frase fechada no meio: o Gemini entende uma pausa como fim de frase e manda "colocar o log para" como se fosse o pedido
 *    inteiro. Aqui se decide se a frase ainda vai continuar ([cut]) e como emendar os pedaços ([join]);
 *  - fala que não é para o usuário: raciocínio do modelo em voz alta ("I need to wait for the user…"), marcação ([stray]);
 *  - pedido repetido com outras palavras ([sameAsk]).
 */
object LiveText {

    // ------------------------------------------------------------------------------------------ frase cortada

    /** [now] != null: o começo já é um comando inteiro e o fim solto não diz nada ("abre o app do Jarvis e vamos"). null = esperar o resto. */
    class Cut(val now: String?)

    /** Palavras com que ninguém termina um pedido. */
    private val OPEN = Regex("""(?:^|\s)(?:e|ou|mas|que|se|quando|enquanto|de|do|da|dos|das|no|na|nos|nas|em|num|numa|com|sem|para|pra|pro|pras|pros|por|pelo|pela|pelos|pelas|ao|aos|o|a|os|as|um|uma|uns|umas|ate|sobre|meu|minha|meus|minhas|nosso|nossa)\s*$""")

    /** "…e", "…e vamos", "…e aí eu quero": emenda que ficou no ar. */
    private val TAIL = Regex("""\s+e(?:\s+(?:ai|entao|depois|agora|tambem))?(?:\s+(?:a\s+gente\s+|eu\s+)?(?:vamos|vai|bora|vou|quero|pode))?\s*$""")

    /** "eu quero que você", "eu queria", "agora vamos": pedido que nem começou. ("eu quero" sozinho pode ser resposta: não entra.) */
    private val STARTING = Regex("""^\s*(?:jarvis\s+)?(?:(?:agora|entao|ai)\s+)?(?:(?:eu\s+)?(?:quero|queria|preciso|gostaria)\s+(?:que|de)(?:\s+(?:voce|vc))?|eu\s+(?:queria|gostaria|preciso)|(?:agora|entao|ai)\s+(?:eu\s+)?(?:vamos|vou|quero))\s*$""")

    /** Aqui a última palavra é o nome da coisa: "letra a", "opção e", "número um", "clica em Sobre", "por quê", "o quê". */
    private val CLOSED = Regex("""(?:^|\s)(?:(?:letra|opcao|alternativa|resposta|questao|vitamina|plano|turma|classe|nota|serie|coluna|linha|item|bloco|setor|tecla|grupo|canal|botao|numero)\s+(?:a|e|o|um|uma)|(?:por|pra|para|o)\s+que|(?:em|no|na|o|a)\s+sobre|to\s+do)\s*$""")

    /** Sem o acento virariam palavra de ligação: "o que que é", "vê se dá", "para nós". */
    private val ACCENTED = setOf("é", "dá", "dê", "nós", "quê", "pôr", "vê")

    /** "o um", "vinte e um", "volume um": o "um" é o número, não o começo de "um…". */
    private val NUMBER_ONE = Regex("""(?:^|\s)(?:no|na|o|a|e|numero|opcao|volume|nivel|brilho|episodio|temporada|capitulo|item|canal|quadro|vezes|mais|menos)\s+(?:um|uma)\s*$""")

    private val NUMBER_WORD = Regex("""^(?:\d+|uma?|dois|duas|tres|quatro|cinco|seis|sete|oito|nove|dez|onze|doze|treze|quatorze|catorze|quinze|dezesseis|dezessete|dezoito|dezenove|vinte|trinta|quarenta|cinquenta|sessenta|setenta|oitenta|noventa|cem|cento|mil|horas?|minutos?|segundos?|dias?)$""")

    /** O pedido parou no meio? null = frase inteira (o normal). Nunca vale para "para", "sim", "não" e outras de uma palavra só. */
    fun cut(ask: String): Cut? {
        val s = CommandParser.soft(ask).trimEnd()
        val words = s.trim().split(WS)
        if (words.size < 2 || ask.trimEnd().endsWith('?')) return null
        // "abre youtube.com", "inscrever-se", "volume 20": o fim é um nome ou um número, não uma palavra de ligação
        val last = ask.trimEnd(' ', '.', ',', '!', '…', ';', ':').substringAfterLast(' ').lowercase()
        if (last in ACCENTED || last.any { !it.isLetter() }) return null
        if (CommandParser.isStop(ask) || CommandParser.isEndSession(ask) || CommandParser.answer(ask) != null) return null
        if (STARTING.matches(s)) return Cut(null)
        if (CLOSED.containsMatchIn(s) || NUMBER_ONE.containsMatchIn(s)) return null
        TAIL.find(s)?.let { t ->
            val head = ask.substring(0, t.range.first).trim().trimEnd(',', '.')
            // "alarme para as sete e (meia)", "volume vinte e (cinco)": o número ainda não acabou
            if (head.isEmpty() || NUMBER_WORD.matches(CommandParser.norm(head).substringAfterLast(' '))) return Cut(null)
            return Cut(if (runsNow(head)) head else null)
        }
        return if (OPEN.containsMatchIn(s)) Cut(null) else null
    }

    /** Comando inteiro, inofensivo e que não muda com o que vier depois do "e". */
    private fun runsNow(head: String): Boolean = when (val c = parse(head)) {
        is Cmd.OpenApp -> c.name.isNotBlank() && !OPEN.containsMatchIn(CommandParser.soft(head))
        is Cmd.OpenUrl, is Cmd.Settings, is Cmd.Scroll, is Cmd.Torch, is Cmd.Toggle -> true
        is Cmd.Global -> c.action in setOf("back", "home", "recents", "notifications", "quick_settings", "close_shade")
        else -> false
    }

    /**
     * Emenda [held] (o pedaço que ficou esperando) com [next] (o que veio depois). O Gemini às vezes manda só o resto, às vezes
     * a frase inteira de novo, e às vezes o usuário desistiu do começo e pediu outra coisa.
     */
    fun join(held: String, next: String): String {
        val h = CommandParser.norm(held).split(' ')
        val whole = CommandParser.norm(next).split(' ')
        // já veio inteira
        if (whole.size > h.size && whole.subList(0, h.size) == h) return next
        if (whole.size > h.size && h.size >= 3 && h.count { it in whole } * 10 >= h.size * 9) return next
        val typing = TYPING.containsMatchIn(held)
        val more = if (typing) TYPING.find(next)?.let { next.substring(it.range.last + 1) } ?: next else next
        val x = CommandParser.norm(more).split(' ')
        // a palavra da emenda veio nas duas partes: "colocar o log para" + "para compartilhar"
        var k = minOf(h.size, x.size - 1, 4)
        while (k > 0 && h.subList(h.size - k, h.size) != x.subList(0, k)) k--
        val rest = if (k > 0) dropWords(more, k) else more.trim()
        val open = held.trim().trimEnd('.', ',', '…', '!', '?', ';', ':').trim()
        // texto ditado em pedaços: "digita: Levo o bolo e" + "acrescenta: Chego às oito"
        if (typing) return "$open ${glue(open, rest)}".trim()
        val all = "$open $rest"
        if (parse(all) != null) return all
        if (parse(next) != null && !fragment(next)) return next
        return all
    }

    private val TYPING = Regex("""^\s*(?:digit(?:a|e|ar)|escrev(?:e|a|er)|acrescent(?:a|e|ar))(?:\s*:\s*|\s+)(?=\S)""", RegexOption.IGNORE_CASE)

    /** [done] já foi feito ("abre o WhatsApp e" …) e a chamada seguinte trouxe a frase inteira: devolve só o que falta. */
    fun without(done: String, ask: String): String {
        val d = CommandParser.norm(done).split(' ')
        val x = CommandParser.norm(ask).split(' ')
        return if (x.size > d.size + 1 && x.subList(0, d.size) == d && x[d.size] == "e") dropWords(ask, d.size + 1) else ask
    }

    /** Sozinho isto é só um pedaço ("o Pedro", "YouTube"), mesmo que o parser consiga ler. */
    private fun fragment(t: String): Boolean = parse(t).let { it is Cmd.Number || it is Cmd.Nop || it is Cmd.More || it is Cmd.Again }

    private fun dropWords(t: String, k: Int): String {
        var i = 0
        val s = CommandParser.soft(t)
        repeat(k) {
            while (i < s.length && s[i] == ' ') i++
            while (i < s.length && s[i] != ' ') i++
        }
        return t.substring(i).trim().trimStart(',', '.', ' ')
    }

    // ------------------------------------------------------------------------------------------ texto ditado em pedaços

    /** Palavras comuns com que uma frase começa (as outras, em maiúscula, podem ser nome próprio: não se mexe nelas). */
    private val STARTERS = setOf("eu", "ele", "ela", "eles", "elas", "nós", "você", "vocês", "a", "o", "as", "os", "um", "uma", "e", "mas", "ou", "que", "se",
        "isso", "isto", "esse", "essa", "este", "esta", "aquele", "aquela", "é", "está", "estou", "estava", "tá", "tô", "foi", "vai", "vou", "vamos", "tem", "tenho",
        "pode", "posso", "quero", "queria", "preciso", "não", "sim", "já", "ainda", "também", "só", "hoje", "amanhã", "ontem", "agora", "depois", "antes", "aí",
        "então", "quando", "como", "onde", "porque", "por", "para", "pra", "com", "sem", "de", "do", "da", "no", "na", "em", "até", "meu", "minha", "seu", "sua",
        "obrigado", "obrigada", "bom", "boa", "por favor", "me", "te", "lhe", "sobre", "mais", "muito", "tudo", "todo", "toda", "segue", "chego", "fica", "ficou",
        "uns", "dois", "duas", "três", "quatro", "cinco", "seis", "sete", "oito", "nove", "dez", "onze", "doze", "meia", "vinte", "trinta")

    /**
     * Pedaço novo de um texto que já começou. O Gemini manda cada fala com maiúscula, como frase inteira: se o que estava escrito
     * ficou no ar ("vou chegar às" + "Oito"), segue em minúscula; se era uma frase sem ponto ("Isso é um teste" + "Está sendo…"), põe o ponto.
     */
    fun glue(before: String, piece: String): String {
        val b = before.trimEnd()
        val p = piece.trim()
        if (b.isEmpty() || p.isEmpty() || !p.first().isUpperCase() || b.last() in ".!?…:\n") return p
        val first = p.split(WS).first().trim(',', '.', ';', ':').lowercase()
        if (first !in STARTERS) return p
        val open = b.last() in ",;-" || OPEN.containsMatchIn(CommandParser.soft(b))
        if (open) return p.replaceFirstChar { it.lowercaseChar() }
        return if (p.split(WS).size >= 3) ". $p" else p.replaceFirstChar { it.lowercaseChar() }
    }

    // ------------------------------------------------------------------------------------------ resposta a "o que você quer que eu escreva?"

    private val ASKS_TEXT = Regex("""\b(?:o\s+que|(?:qual|que)\s+(?:e\s+)?(?:o\s+|a\s+)?(?:texto|frase|mensagem))\b.*\b(?:escrev(?:a|er|esse)|digit(?:e|ar|asse)|acrescent(?:e|ar|asse))\b(.*)$""")
    private val NEVER_MIND = Regex("""^(?:nada|deixa|esquece|cancela|nao|calma|espera|pera|perai|depois|ja\s+(?:falei|disse)|e\s+so\s+isso|so\s+isso|jarvis$)(?:\s|$)""")

    /** O Jarvis perguntou que texto escrever no campo? ("O que você quer que eu escreva?"; não vale "…que eu escreva para a Maria?") */
    fun asksText(said: String): Boolean {
        val m = ASKS_TEXT.find(CommandParser.norm(said)) ?: return false
        return !Regex("""\b(?:para|pra|pro|ao)\b""").containsMatchIn(m.groupValues[1])
    }

    /**
     * A resposta a [asksText], como pedido, para quando o modelo não chama a ferramenta (log de 22/12: "O que você quer que eu
     * escreva?" / "Está sendo digitado…" / "Estou aguardando seu próximo comando"). null = não é o texto ("nada", "deixa", "volta").
     */
    fun asText(heard: String): String? {
        val t = heard.trim()
        val n = CommandParser.norm(t)
        if (n.isEmpty() || NEVER_MIND.containsMatchIn(n) || CommandParser.isStop(t) || CommandParser.isEndSession(t) || CommandParser.answer(t) != null) return null
        if (TYPING.containsMatchIn(t)) return t
        val c = parse(t)
        if (c != null && c !is Cmd.Nop && c !is Cmd.Number && c !is Cmd.Calc) return null
        // "que eu chego às oito", "um texto sobre férias": quem monta é o Claude
        return if (parse("escreve $t") is Cmd.Type) "acrescenta: $t" else "escreve " + t.replaceFirstChar { it.lowercaseChar() }
    }

    // ------------------------------------------------------------------------------------------ fala que não é para o usuário

    private val EN = setOf("i", "i'm", "the", "to", "for", "is", "are", "am", "was", "has", "have", "been", "and", "of", "this", "that", "it", "you",
        "user", "user's", "users", "request", "need", "wait", "waiting", "will", "should", "already", "action", "further", "tool", "call", "calls",
        "command", "next", "done", "completed", "complete", "task", "now", "be", "in", "on", "at", "with", "their", "my", "not", "required",
        "response", "silent", "stage", "previous", "new", "make", "any", "there", "okay", "since", "result", "don't", "just", "stay", "remain", "nothing", "say")
    private val PT = setOf("o", "os", "de", "da", "que", "é", "para", "pra", "um", "uma", "com", "você", "não", "já", "está", "tá", "seu", "sua", "por",
        "em", "se", "mais", "foi", "são", "sim", "pronto", "feito", "qual", "quer", "eu", "isso", "na", "ao", "ou", "mas", "aqui", "tem", "vou", "abri",
        "quem", "como", "onde", "quando", "hoje", "agora", "claro", "certo", "deu", "ainda", "encontrei", "não,", "sou", "também")

    /** O modelo falando dele mesmo, em português: "aguardando o próximo comando", "o usuário", "a ferramenta". */
    private val META = Regex("""\b(?:o\s+usuario|a\s+ferramenta|usar\s+celular|chamada\s+de\s+(?:funcao|ferramenta))\b|\baguard\w+\s+(?:o\s+|um\s+|seu\s+|pelo\s+(?:seu\s+)?)?(?:proximo|novo)\s+(?:comando|pedido)\b""")

    private fun plain(t: String) = t.lowercase().split(Regex("""[^\p{L}'’]+""")).filter { it.isNotEmpty() }.map { it.replace('’', '\'') }

    /** Já dá para decidir com este começo de frase? */
    fun enough(text: String): Boolean = plain(text).size >= 4

    /**
     * Fala que apareceu depois de uma ação calada, sem o usuário ter dito nada: é para ele ("Em português, com conteúdo") ou é
     * o modelo pensando alto? Sem letra nenhuma ("---"), em inglês ou falando do próprio funcionamento = não é para ele.
     */
    fun stray(text: String): Boolean {
        val w = plain(text)
        if (w.isEmpty()) return true
        if (META.containsMatchIn(CommandParser.norm(text))) return true
        val en = w.count { it in EN }
        val pt = w.count { it in PT || it.any { c -> c in "ãõçáéíóúâêôà" } }
        return en >= 1 && en > pt
    }

    // ------------------------------------------------------------------------------------------ pedido repetido

    /** Mesma palavra em outra forma ("fecha"/"fechar"/"feche", "foto"/"fotos") ou verbo de mesmo sentido ("manda"/"envia"). */
    private fun stem(w: String): String { val s = if (w.length >= 4) w.replace(ENDING, "") else w; return SYNONYM[s] ?: s }
    private val ENDING = Regex("""(?:ando|endo|indo|ar|er|ir|as|es|os|a|e|o|s)$""")
    private val SYNONYM = HashMap<String, String>().apply {
        for (g in listOf("mand envi escrev digit acrescent complet diz fal avis", "pesquis procur busc ach", "mostr exib", "lig ativ", "aument sub", "abaix diminu reduz baix",
            "toc reproduz")) { val l = g.split(' '); l.forEach { put(it, l[0]) } }
    }

    private val FILLER = setOf("abra", "abre", "abrir", "abri", "meu", "minha", "o", "a", "os", "as", "de", "do", "da", "para", "pra",
        "ai", "agora", "por", "favor", "me", "mim", "um", "uma", "e", "no", "na", "em", "aplicativo", "app", "jarvis", "pode", "voce", "pro", "ao")

    /** Verbos que mudam o sentido do pedido: "fecha o WhatsApp" logo depois de "abre o WhatsApp" é outro pedido. */
    private val UNDOING = Regex("""^(?:fech|sai|sair|saia|encerr|apag|exclu|delet|cancel|deslig|desativ|tir|remov|paus|volt|minimiz|cop|compartilh|instal|desinstal|bloque)""")
    private val HALT = setOf("para", "pare", "parar")
    private fun undoes(ws: List<String>) = ws.first() in HALT || ws.any(UNDOING::containsMatchIn)

    /** Dois pedidos (já normalizados) que são o mesmo com outras palavras ("abra meu e mail" / "abrir e mail"). */
    fun sameAsk(a: String, b: String): Boolean {
        val wa = a.split(' ').filter { it.isNotBlank() }
        val wb = b.split(' ').filter { it.isNotBlank() }
        if (wa.isEmpty() || wb.isEmpty() || undoes(wa) != undoes(wb)) return false
        val x = wa.filter { it !in FILLER }.map(::stem).toSet()
        val y = wb.filter { it !in FILLER }.map(::stem).toSet()
        if (x.isEmpty() || y.isEmpty()) return false
        // cada um fala de uma coisa que o outro não tem ("leite"/"pão", "às sete"/"às oito"): são dois pedidos
        if ((x - y).isNotEmpty() && (y - x).isNotEmpty()) return false
        return x.intersect(y).size * 2 >= x.union(y).size
    }

    /** Fazer isto duas vezes por engano não faz mal (mandar a mesma mensagem duas vezes, sim). */
    fun harmless(c: Cmd?): Boolean = CommandParser.repeatable(c) || c is Cmd.Info || c is Cmd.Calc || c is Cmd.OpenApp || c is Cmd.Settings ||
            c is Cmd.Global || c is Cmd.Scroll || c is Cmd.Marks || c is Cmd.ShareLog || c is Cmd.Help || c is Cmd.History

    private val WS = Regex("""\s+""")
    private fun parse(t: String): Cmd? = try { CommandParser.parse(t) } catch (_: Exception) { null }
}

/**
 * Há alguém falando agora? Conta leve sobre o som do microfone (o volume de cada pedacinho contra o ruído de fundo), só para saber
 * se o usuário ainda está no meio da frase. Quem entende a fala continua sendo o Gemini.
 */
class VoiceMeter {
    private var noise = 100.0
    private var loud = 0
    /** Última vez que se ouviu voz (no relógio de quem chama). 0 = ainda não. */
    @Volatile var lastAt = 0L
        private set

    /** [buf] = PCM de 16 bits, mono, uns 40 ms. */
    fun feed(buf: ByteArray, n: Int, at: Long) {
        val samples = n / 2
        if (samples == 0) return
        var sum = 0.0
        var i = 0
        while (i + 1 < n) {
            val v = ((buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)).toDouble()
            sum += v * v
            i += 2
        }
        val rms = Math.sqrt(sum / samples)
        // o fundo desce na hora e sobe devagar (uns 20 s): as pausas entre palavras o mantêm baixo
        noise = if (rms < noise) maxOf(rms, 1.0) else noise + (rms - noise) * 0.002
        if (rms > maxOf(120.0, noise * 3)) { if (++loud >= 3) lastAt = at } else loud = 0
    }
}
