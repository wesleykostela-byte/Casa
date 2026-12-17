package com.wesley.carhome

/**
 * v112 (auditoria COD-11): as regras da conversa por voz, num lugar só, usadas pela janelinha ([OverlayService]) e pela tela
 * principal ([MainActivity]): o que é despedida, o "fechar" sozinho (talvez o começo de "fechar portão") e como juntar o
 * resto que veio depois. Antes ficavam só na janelinha, e a tela principal não as tinha.
 */
object Conversa {
    private val GOODBYE = Regex(
        "^(?:(?:ok|tá|ta|beleza|certo)\\s+)?(?:tchau(?:\\s+tchau)?|at[eé]\\s+(?:mais|logo)|valeu|" +
            "(?:muito\\s+)?obrigad[oa]|brigad[oa]|pode\\s+fechar|fecha(?:r)?(?:\\s+a\\s+janelinha)?|" +
            "encerra(?:r)?(?:\\s+a\\s+conversa)?|s[oó]\\s+isso|[eé]\\s+s[oó]\\s+isso|por\\s+enquanto\\s+[eé]\\s+s[oó]|" +
            "nada(?:\\s+n[aã]o)?|deixa(?:\\s+pra\\s+l[aá])?|cancela(?:r)?|para|pare|chega)$"
    )

    /** v92: o verbo sozinho, que pode ser o começo de "fechar portão" (ou só a despedida). */
    private val BARE_CLOSE = Regex("^(?:fecha|fechar)$")

    /** A frase sem pontuação, sem o "Jarvis" e com um espaço só entre as palavras, em minúsculas. */
    fun normalized(text: String): String = text.lowercase()
        .replace(Regex("[.,!?;:]"), " ")
        .replace(Regex("\\bj[aá]rvis\\b"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** A frase inteira é uma despedida? */
    fun goodbye(text: String): Boolean = GOODBYE.matches(normalized(text))

    /** v92: a frase é só "fechar" ou "fecha" (talvez o começo de "fechar portão")? */
    fun bareClose(text: String): Boolean = BARE_CLOSE.matches(normalized(text))

    /** v92: o "fechar" que esperou e o resto que veio depois, numa frase só ("fechar" + "portão" = "fechar portão"). */
    fun joinAfterClose(start: String, rest: String): String = "${start.trim().trimEnd('.', ',', '!')} ${rest.trim()}"
}
