package com.wesley.jarvisagente

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Regras puras da execução no aparelho (Kotlin puro, sem Android), para poderem ser testadas fora do aparelho:
 * casamento de botões liga/desliga, inserção de texto no cursor, curva de brilho e número de WhatsApp.
 * (auditoria a2b-executor; testes em /home/claude/audit/a2b-executor/testes/logica)
 */

/**
 * Casamento ESTRITO de rótulos de botões liga/desliga (painel rápido e chaves das Configurações).
 *
 * Por que não usar CommandParser.matchScore aqui: com nota 78 ("contém") o pedido "liga o wifi" casava com
 * "Roteador Wi‑Fi" (hotspot) e "Chamadas Wi‑Fi", e "desliga os dados" com "Economia de dados". Para ligar/desligar
 * coisas do sistema o rótulo tem de SER o nome, ou começar por ele quando o nome é específico
 * ("Wi‑Fi, MinhaRede, Ligado, Botão"); nomes curtos de uma palavra ("Local", "Dados", "NFC") só valem exatos.
 */
object ToggleMatch {

    private val STATE_OFF = setOf("desligado", "desligada", "desativado", "desativada", "off", "inativo", "inativa")
    private val STATE_ON = setOf("ligado", "ligada", "ativado", "ativada", "on", "ativo", "ativa")
    private val ROLE = setOf("botao", "button", "alternar", "switch", "interruptor", "chave", "bloco", "tile", "toggle")

    /**
     * true/false se o texto diz ligado/desligado; null se não diz. Vale a ÚLTIMA palavra de estado, porque o estado
     * vem depois do nome e da rede ("Always On Display, Desativado"; "Wi‑Fi, On The Road, Ativado").
     */
    fun stateFromText(raw: String?): Boolean? {
        if (raw.isNullOrBlank()) return null
        val toks = CommandParser.norm(raw).split(' ')
        for (i in toks.indices.reversed()) {
            if (toks[i] in STATE_OFF) return false
            if (toks[i] in STATE_ON) return true
        }
        return null
    }

    /** Rótulo sem as palavras de estado ("ativado") e de papel ("botão"). */
    fun core(raw: String): String =
        CommandParser.norm(raw).split(' ').filter { it.isNotEmpty() && it !in STATE_OFF && it !in STATE_ON && it !in ROLE }.joinToString(" ")

    /**
     * 100 = o rótulo é exatamente um dos nomes; 90 = começa por um nome específico (resto = rede conectada etc.);
     * 0 = não é. `names` vêm como o usuário os vê ("Wi‑Fi", "Dados móveis").
     */
    fun score(names: List<String>, vararg labels: String?): Int {
        var best = 0
        for (l in labels) {
            if (l.isNullOrBlank()) continue
            val c = core(l)
            if (c.isEmpty()) continue
            for (n in names) {
                val nn = CommandParser.norm(n)
                if (nn.isEmpty()) continue
                val specific = nn.contains(' ') || nn.length >= 6
                val s = when {
                    c == nn -> 100
                    specific && c.startsWith("$nn ") -> 90
                    else -> 0
                }
                if (s > best) best = s
            }
        }
        return best
    }
}

/** Inserção de texto como um teclado faria (no cursor, ou no lugar do trecho selecionado). */
object TextInsert {

    /**
     * Insere [add] no lugar da seleção [selStart, selEnd) de [cur] (cursor = seleção vazia).
     * Seleção inválida (-1 ou fora do texto) = fim do texto. Campo vazio/só espaços = o texto novo.
     * Põe um espaço entre palavras quando falta. Devolve (texto novo, posição do cursor logo depois do inserido).
     */
    fun insert(cur: String, selStart: Int, selEnd: Int, add: String): Pair<String, Int> {
        if (cur.isBlank()) return add to add.length
        val len = cur.length
        var a = if (selStart in 0..len) selStart else len
        var b = if (selEnd in 0..len) selEnd else a
        if (a > b) { val t = a; a = b; b = t }
        val before = cur.substring(0, a)
        val after = cur.substring(b)
        var lead = ""
        var trail = ""
        if (add.isNotEmpty()) {
            if (before.isNotEmpty() && !before.last().isWhitespace() && spaceBefore(add.first())) lead = " "
            if (after.isNotEmpty() && !after.first().isWhitespace() && add.last().isLetterOrDigit() && after.first().isLetterOrDigit()) trail = " "
        }
        val out = before + lead + add + trail + after
        return out to (before.length + lead.length + add.length)
    }

    /** Pontuação que gruda na palavra anterior não leva espaço antes. */
    private fun spaceBefore(c: Char): Boolean = c !in ",.;:!?)]}…%"
}

/**
 * Curva da barra de brilho do Android (SettingsLib, BrightnessUtils do AOSP: gama HLG, ARIB STD‑B67).
 * A barra NÃO é linear: o valor linear 128/255 aparece na barra em ~87 %. Para "brilho 50" deixar a barra
 * no meio, converte a porcentagem da barra para o valor linear gravado em SCREEN_BRIGHTNESS.
 * (Curva da Samsung não verificada; a do AOSP é a melhor aproximação disponível.)
 */
object BrightnessCurve {
    private const val R = 0.5
    private const val A = 0.17883277
    private const val B = 0.28466892
    private const val C = 0.55991073

    /** Posição da barra (0..100 %) → fração linear 0..1. */
    fun sliderToLinear(pct: Double): Double {
        val v = (pct / 100.0).coerceIn(0.0, 1.0)
        val ret = if (v <= R) (v / R) * (v / R) else exp((v - C) / A) + B
        return ret.coerceIn(0.0, 12.0) / 12.0
    }

    /** Fração linear 0..1 → posição da barra (0..100 %). */
    fun linearToSlider(lin: Double): Double {
        val v = lin.coerceIn(0.0, 1.0) * 12.0
        val ret = if (v <= 1.0) sqrt(v) * R else A * ln(v - B) + C
        return ret.coerceIn(0.0, 1.0) * 100.0
    }

    /** % da barra → valor de Settings.System.SCREEN_BRIGHTNESS em [min, max]. */
    fun toSetting(pct: Int, min: Int = 1, max: Int = 255): Int =
        (min + sliderToLinear(pct.toDouble()) * (max - min)).roundToInt().coerceIn(min, max)

    /** Valor de SCREEN_BRIGHTNESS → % da barra. */
    fun toPercent(setting: Int, min: Int = 1, max: Int = 255): Int =
        linearToSlider((setting - min).toDouble() / (max - min).coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
}

/** Números de telefone brasileiros. */
object PhoneBR {

    /** DDD + número, sem +55, sem zero e sem código de operadora; "" se for número estrangeiro (+ sem 55). */
    fun national(number: String): String {
        val raw = number.trim()
        var d = raw.filter(Char::isDigit)
        if (raw.startsWith("+")) return if (d.startsWith("55")) d.substring(2) else ""
        d = d.trimStart('0')
        // 12–13 dígitos: 55 + DDD + número, ou operadora (015, 021...) + DDD + número
        if (d.length == 12 || d.length == 13) d = d.substring(2)
        return d
    }

    /** DDD (2 dígitos) se o número tem DDD; null se não tem (salvo como 8–9 dígitos) ou é estrangeiro. */
    fun ddd(number: String): String? {
        val n = national(number)
        return if ((n.length == 10 || n.length == 11) && n[0] != '0') n.substring(0, 2) else null
    }

    /** Celular brasileiro (9 dígitos começando por 9, com DDD)? */
    fun isMobile(number: String): Boolean {
        val n = national(number)
        return (n.length == 11 && n[2] == '9') || (n.length == 9 && n[0] == '9')
    }

    /**
     * Número no formato do WhatsApp (55 + DDD + número). [defaultDdd] completa números salvos sem DDD
     * (8–9 dígitos), que no Brasil são da região do próprio usuário.
     */
    fun whatsapp(number: String, defaultDdd: String? = null): String {
        val raw = number.trim()
        if (raw.startsWith("+")) return raw.filter(Char::isDigit)
        var n = national(raw)
        if ((n.length == 8 || n.length == 9) && defaultDdd != null && defaultDdd.length == 2) n = defaultDdd + n
        return "55$n"
    }
}
