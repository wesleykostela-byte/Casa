package com.wesley.jarvisagente

/**
 * Começar a agir enquanto o usuário ainda fala, e reconhecer teclas de teclado numérico.
 *
 * Ideias tiradas do Stardive (github.com/DanielOu1208/stardive, Apache-2.0): o agente começa pelo texto parcial e só
 * segura o que depende do resto da frase; teclas de uma grade (calculadora, discador) não mudam a tela. A implementação
 * aqui é própria e adaptada ao Android e ao jeito do Jarvis (ver AgentService e ClaudeAgent).
 *
 * Tudo neste arquivo é Kotlin puro (sem Android): roda nos testes do JVM (tests/EarlyStartTest.kt).
 */
object EarlyStart {

    /** Depois do nome do app vem mais frase: "abre o WhatsApp e …", "abre o YouTube pra …". */
    private val CONNECTOR = Regex("""\s(?:e depois|e ja|e ai|e entao|e|depois|pra|para|pro)\s""")

    /** Palavras que não contam como "mais frase" depois do conectivo. */
    private val FILLER = setOf("e", "o", "a", "os", "as", "um", "uma", "de", "do", "da", "pra", "para", "pro", "ai", "ja", "entao", "depois", "jarvis")

    /** Frase que termina nessas palavras ainda vai continuar ("manda pro…", "abre o…", "liga e…"). */
    private val DANGLING = setOf("a", "o", "as", "os", "pra", "para", "pro", "de", "do", "da", "dos", "das", "no", "na", "nos", "nas",
        "em", "um", "uma", "e", "ate", "com", "que", "pela", "pelo", "ao", "mais", "se", "me", "te", "por", "sobre", "entre", "dizendo", "falando")

    /**
     * App que dá para abrir JÁ, com a frase ainda no meio: "abre o WhatsApp e manda…" → "whatsapp".
     * Só quando a 1ª parte é exatamente "abrir app" e depois do nome já veio um conectivo e mais alguma palavra
     * (o nome está completo: "abre o Google" ainda pode virar "abre o Google Fotos"). Outra 1ª parte → null.
     */
    fun appHead(partial: String): String? {
        val n = CommandParser.norm(partial)
        if (n.split(' ').size < 4) return null
        for (m in CONNECTOR.findAll(n)) {
            val head = n.substring(0, m.range.first).trim()
            val tail = n.substring(m.range.last + 1).trim()
            if (head.isEmpty() || head.substringAfterLast(' ') in DANGLING) continue   // "abre o app de | e-mail"
            if (tail.split(' ').none { it.length >= 2 && it !in FILLER }) continue
            val c = try { CommandParser.parse(head) } catch (_: Exception) { null }
            if (c is Cmd.OpenApp && c.name.isNotBlank()) return c.name
            if (c != null) return null          // a 1ª parte é outro comando: não arrisca
        }
        return null
    }

    /**
     * Frase parcial (parada há um instante) que vale começar no Claude antes do fim: 2+ palavras, sem terminar em
     * palavra que pede continuação, e não é sim/não, "para", "tchau" nem pedido de repetir.
     */
    fun speculable(text: String): Boolean {
        val n = CommandParser.norm(text).removePrefix("jarvis ").trim()
        val words = n.split(' ').filter { it.isNotEmpty() }
        if (words.size < 2) return false
        if (words.last() in DANGLING) return false
        if (CommandParser.answer(n) != null) return false
        if (CommandParser.isStop(n) || CommandParser.isEndSession(n)) return false
        return true
    }

    /** As duas frases são a mesma (o final confirmou o parcial)? Ignora maiúsculas, acentos, pontuação e o "Jarvis" inicial. */
    fun same(a: String, b: String): Boolean = key(a) == key(b) && key(a).isNotEmpty()

    private fun key(s: String) = CommandParser.norm(s).removePrefix("jarvis ").trim()

    /**
     * O reconhecedor manda a leitura mais provável e, às vezes, outras. Quando a primeira não deu em nada ("abre o relóijo") e
     * outra quase igual é um comando que existe mesmo neste aparelho ([surely]: app instalado com esse nome, item na tela),
     * vale a outra. Só leituras parecidas (até 1/4 das letras diferentes): nada de trocar um pedido por outro.
     */
    fun otherReading(first: String, others: List<String>, surely: (Cmd) -> Boolean): String? {
        val a = key(first)
        if (a.length < 3) return null
        for (o in others.take(4)) {
            val b = key(o)
            if (b.isEmpty() || b == a || distance(a, b) > maxOf(2, maxOf(a.length, b.length) / 4)) continue
            val c = try { CommandParser.parse(o) } catch (_: Exception) { null } ?: continue
            if (surely(c)) return o
        }
        return null
    }

    /** Quantas letras é preciso trocar, pôr ou tirar para ir de uma à outra. */
    fun distance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length)
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1))
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    /**
     * O alvo é a palavra em que a frase termina? ("abre o Google" com o alvo "Google": pode virar "Google Fotos").
     * Nesse caso a ação espera o fim da frase, mesmo sendo segura.
     */
    fun endsWithName(heard: String, target: String): Boolean {
        val last = key(heard).split(' ').lastOrNull()?.takeIf { it.length >= 2 } ?: return false
        val words = CommandParser.norm(target).split(' ').filter { it.length >= 2 }
        return words.any { it == last || it.startsWith(last) || last.startsWith(it) }
    }
}

/**
 * Grade de teclas (calculadora, discador, teclado de PIN do app): elementos clicáveis do mesmo tamanho, com rótulo de
 * tecla ("7", "+", "AC", "dividir"), em 2+ linhas e 2+ colunas, sem muitos buracos. Tocar numa tecla não troca a
 * tela, então o agente não precisa esperar a tela assentar entre uma tecla e outra (as conferências de segurança
 * continuam: o elemento precisa existir, estar no mesmo lugar e com o mesmo rótulo).
 */
object KeyGrid {
    class Item(val label: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val w get() = right - left
        val h get() = bottom - top
    }

    private const val TOL = 6

    /** Nomes que leitores de tela dão às teclas (Samsung e Google). */
    private val WORDS = setOf(
        "zero", "um", "dois", "tres", "quatro", "cinco", "seis", "sete", "oito", "nove",
        "mais", "menos", "vezes", "multiplicar", "multiplicacao", "dividir", "dividido", "dividido por", "divisao", "igual", "igual a",
        "ponto", "virgula", "decimal", "apagar", "backspace", "excluir", "limpar", "porcentagem", "por cento", "parenteses",
        "abre parenteses", "fecha parenteses", "mais ou menos", "mais menos", "raiz", "raiz quadrada", "potencia", "inverter",
        "asterisco", "estrela", "cerquilha", "jogo da velha", "sustenido", "espaco", "plus", "minus", "times", "divide", "equals",
        "clear", "delete", "point", "percent", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"
    )

    fun keyLabel(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 24) return false
        if (t.length <= 3) return true
        return CommandParser.norm(t) in WORDS
    }

    /** Índices (na lista dada) dos elementos que formam uma grade de teclas. null na lista = não clicável/ignorar. */
    fun keys(items: List<Item?>): Set<Int> {
        val groups = ArrayList<MutableList<Int>>()
        for ((i, it) in items.withIndex()) {
            if (it == null || it.w < 16 || it.h < 16 || !keyLabel(it.label)) continue
            val g = groups.firstOrNull { gr -> val r = items[gr[0]]!!; Math.abs(r.w - it.w) <= TOL && Math.abs(r.h - it.h) <= TOL }
            if (g != null) g.add(i) else groups.add(mutableListOf(i))
        }
        val out = HashSet<Int>()
        for (g in groups) {
            if (g.size < 5) continue
            val cols = clusters(g.map { items[it]!!.left })
            val rows = clusters(g.map { items[it]!!.top })
            if (cols < 2 || rows < 2 || cols > 10 || rows > 10) continue
            val cells = cols * rows
            if (cells - g.size > maxOf(2, cells / 4)) continue     // grade com muitos buracos: não é teclado
            out.addAll(g)
        }
        return out
    }

    /** Quantos valores distintos, juntando os que diferem até TOL px. */
    private fun clusters(values: List<Int>): Int {
        var n = 0
        var last = Int.MIN_VALUE / 2
        for (v in values.sorted()) { if (v - last > TOL) n++; last = v }
        return n
    }
}
