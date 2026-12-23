package com.wesley.carhome

import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * v130: as frases da rota. A voz sai em pedaços: a distância ("Em 300 metros,") é sempre uma das mesmas e fica gravada; a
 * ação ("vire à direita na Rua Tal.") é gerada antes de chegar a hora. Assim a frase sai na hora, sem os 1 a 2 s que a voz
 * leva para gerar uma frase nova na central.
 */
internal object FalaRota {
    /** A distância que a voz diz: de 50 em 50 m até 500, de 100 em 100 até 1 km e depois de meio em meio quilômetro. */
    fun arredonda(m: Double): Int = when {
        m < 500 -> ((m / 50.0).roundToInt() * 50).coerceAtLeast(50)
        m < 950 -> (m / 100.0).roundToInt() * 100
        m < 3_250 -> (m / 500.0).roundToInt().coerceAtLeast(2) * 500
        else -> (m / 1000.0).roundToInt() * 1000
    }

    /** "300 metros", "1 quilômetro", "1 quilômetro e meio", "12 quilômetros". */
    fun distancia(m: Double): String {
        val a = arredonda(m)
        if (a < 1_000) return "$a metros"
        val km = a / 1_000
        val inteiro = if (km == 1) "1 quilômetro" else "$km quilômetros"
        return if (a % 1_000 == 500) "$inteiro e meio" else inteiro
    }

    /** O começo do aviso, sempre com uma destas distâncias: por isso dá para deixar gravado. */
    fun em(m: Double): String = "Em ${distancia(m)},"

    /** Todos os começos possíveis de um aviso (para gravar uma vez só). */
    val GRAVADAS: List<String> =
        (listOf(50, 100, 150, 200, 250, 300, 350, 400, 450, 500, 600, 700, 800, 900, 1_000, 1_500, 2_000, 2_500).map { em(it.toDouble()) }) +
            listOf(
                "vire à direita.", "vire à esquerda.", "Vire à direita.", "Vire à esquerda.",
                "Mantenha-se à direita.", "Mantenha-se à esquerda.", "Faça o retorno.",
                "Você chegou.", "Você chegou ao destino.", "O destino fica à direita.", "O destino fica à esquerda.",
                REFAZENDO, SEM_NET, "você chega ao destino.",
            )

    const val REFAZENDO = "Refazendo o caminho."
    const val SEM_NET = "Você saiu da rota e estou sem internet: refaço o caminho quando o sinal voltar."

    private val ORDINAL = listOf("primeira", "segunda", "terceira", "quarta", "quinta", "sexta", "sétima", "oitava")

    /** Nomes de via masculinos: "no Viaduto", "no Anel". */
    private val NO = setOf(
        "viaduto", "anel", "contorno", "beco", "largo", "acesso", "ramal", "elevado", "túnel", "tunel", "parque", "setor", "trevo",
        "complexo", "corredor", "caminho", "calçadão", "boulevard", "pátio", "jardim", "bairro", "condomínio", "loteamento",
    )

    private val ABREV = mapOf(
        "av" to "Avenida", "r" to "Rua", "rod" to "Rodovia", "est" to "Estrada", "tv" to "Travessa", "al" to "Alameda",
        "dr" to "Doutor", "dra" to "Doutora", "prof" to "Professor", "profa" to "Professora", "pres" to "Presidente",
        "gov" to "Governador", "sen" to "Senador", "dep" to "Deputado", "ver" to "Vereador", "pref" to "Prefeito",
        "cel" to "Coronel", "cap" to "Capitão", "ten" to "Tenente", "gen" to "General", "mal" to "Marechal", "sgt" to "Sargento",
        "eng" to "Engenheiro", "pe" to "Padre", "sta" to "Santa", "sto" to "Santo", "des" to "Desembargador", "min" to "Ministro",
    )

    /**
     * O nome como a voz lê: abreviações por extenso e "BR-364" como "BR 364" (com a sigla junta: "R O 205", separado, ela
     * lê "aérro 205").
     */
    fun lido(nome: String): String {
        val s = nome.replace(Regex("\\s*\\(.*?\\)"), "").replace(Regex("\\s+"), " ").trim()
        return s.split(' ').joinToString(" ") { w ->
            val rod = RODOVIA.matchEntire(w)
            val abrev = if (w.endsWith(".")) ABREV[w.dropLast(1).lowercase(Locale.ROOT)] else null
            when {
                rod != null -> rod.groupValues[1] + " " + rod.groupValues[2].trimStart('0').ifEmpty { "0" }
                abrev != null -> abrev
                else -> w
            }
        }
    }

    private val RODOVIA = Regex("^([A-Z]{2,3})-?(\\d{2,3})[A-Z]?$")

    private fun na(nome: String): String =
        if (nome.substringBefore(' ').lowercase(Locale("pt", "BR")) in NO) "no" else "na"

    /** "a" ou "o", para o nome da via ("a Rua Tal", "o Viaduto Tal"). */
    fun artigo(nome: String): String = if (na(nome) == "no") "o" else "a"

    /** " na Rua Tal", " para a BR 364", ", sentido Centro"; vazio sem nome. */
    private fun para(x: Manobra, entra: Boolean): String {
        val nome = (x.rua ?: x.ref)?.let(::lido)
        if (nome == null) return x.sentido?.let { ", sentido ${lido(it)}" } ?: ""
        if (x.mesmaRua) return ""
        val art = na(nome)
        return if (entra) " $art $nome" else " para ${if (art == "no") "o" else "a"} $nome"
    }

    /**
     * Para que lado se sai da rotatória, junto com o número da saída (o mapa às vezes conta uma saída a mais ou a menos).
     * Na mesma avenida é sempre "em frente", mesmo com ela virando um pouco; vazio quando o lado contradiz o número (a
     * primeira saída nunca é à esquerda).
     */
    private fun direcao(x: Manobra): String = when {
        abs(x.angulo) <= 45 || (x.mesmaRua && abs(x.angulo) <= 100) -> ", em frente"
        x.angulo in 46..150 -> ", à direita"
        x.angulo in -150..-46 -> if (x.saida == 1) "" else ", à esquerda"
        else -> ", para voltar"
    }

    /** O que fazer, em minúsculas e sem ponto ("vire à direita na Rua Tal"). [nome] = dizer a rua em que se entra. */
    fun acao(x: Manobra, nome: Boolean = true): String {
        fun p(entra: Boolean) = if (nome) para(x, entra) else ""
        return when (x.vira) {
            Vira.PARTIDA -> (x.rua ?: x.ref)?.let(::lido)?.let { "siga pel${if (na(it) == "no") "o" else "a"} $it" } ?: "siga em frente"
            Vira.FRENTE -> "siga em frente"
            Vira.DIREITA -> (if (x.fimDaRua) "no fim da rua, " else "") + "vire à direita" + p(true)
            Vira.ESQUERDA -> (if (x.fimDaRua) "no fim da rua, " else "") + "vire à esquerda" + p(true)
            Vira.LEVE_DIREITA, Vira.MANTER_DIREITA -> "mantenha-se à direita" + p(false)
            Vira.LEVE_ESQUERDA, Vira.MANTER_ESQUERDA -> "mantenha-se à esquerda" + p(false)
            Vira.FECHADA_DIREITA -> "faça a curva fechada à direita" + p(true)
            Vira.FECHADA_ESQUERDA -> "faça a curva fechada à esquerda" + p(true)
            Vira.RETORNO -> "faça o retorno"
            Vira.SAIDA_DIREITA -> "pegue a saída à direita" + p(false)
            Vira.SAIDA_ESQUERDA -> "pegue a saída à esquerda" + p(false)
            Vira.ACESSO_DIREITA -> "pegue o acesso à direita" + p(false)
            Vira.ACESSO_ESQUERDA -> "pegue o acesso à esquerda" + p(false)
            Vira.ROTATORIA -> {
                val s = x.saida
                if (s == null) "na rotatória, " + (if (abs(x.angulo) <= 35) "siga em frente" else if (x.angulo > 0) "vire à direita" else "vire à esquerda") + p(true)
                else {
                    val qual = ORDINAL.getOrNull(s - 1)?.let { "a $it saída" } ?: "a saída $s"
                    "na rotatória, pegue $qual${direcao(x)}" + (if (nome && !x.mesmaRua) para(x, false).let { if (it.isEmpty()) "" else ",$it" } else "")
                }
            }
            Vira.BALSA -> "siga para a balsa"
            Vira.CHEGADA -> "você chega ao destino"
        }
    }

    private fun lado(v: Vira): Int = when (v) {
        Vira.DIREITA, Vira.FECHADA_DIREITA, Vira.LEVE_DIREITA, Vira.MANTER_DIREITA, Vira.SAIDA_DIREITA, Vira.ACESSO_DIREITA -> 1
        Vira.ESQUERDA, Vira.FECHADA_ESQUERDA, Vira.LEVE_ESQUERDA, Vira.MANTER_ESQUERDA, Vira.SAIDA_ESQUERDA, Vira.ACESSO_ESQUERDA -> -1
        else -> 0
    }

    /** A ação curta, para juntar com a de [antes] ("vire à direita e, logo depois, vire à esquerda", "... de novo à direita"). */
    fun acaoCurta(x: Manobra, antes: Manobra? = null): String = when (x.vira) {
        Vira.DIREITA, Vira.FECHADA_DIREITA, Vira.ESQUERDA, Vira.FECHADA_ESQUERDA -> {
            val l = if (lado(x.vira) > 0) "à direita" else "à esquerda"
            if (antes != null && lado(antes.vira) == lado(x.vira)) "de novo $l" else "vire $l"
        }
        Vira.LEVE_DIREITA, Vira.MANTER_DIREITA, Vira.LEVE_ESQUERDA, Vira.MANTER_ESQUERDA -> {
            val l = if (lado(x.vira) > 0) "à direita" else "à esquerda"
            if (antes != null && lado(antes.vira) == lado(x.vira)) "de novo $l" else "mantenha-se $l"
        }
        Vira.ROTATORIA -> x.saida?.let { s -> "pegue " + (ORDINAL.getOrNull(s - 1)?.let { "a $it saída" } ?: "a saída $s") + " da rotatória" } ?: "entre na rotatória"
        else -> acao(x, nome = false)
    }

    fun frase(s: String): String = s.replaceFirstChar { it.uppercase() }.trimEnd('.') + "."

    /** "18 minutos", "1 hora e 5 minutos", "3 horas" (arredonda para 5 minutos acima de 2 horas). */
    fun tempo(s: Double): String {
        var min = (s / 60.0).roundToInt().coerceAtLeast(1)
        if (min >= 120) min = (min / 5.0).roundToInt() * 5
        return SaidaDeCasa.duration(min)
    }

    /** O tempo para a tela: "18 min", "1 h 05". */
    fun tempoCurto(s: Double): String {
        val min = (s / 60.0).roundToInt().coerceAtLeast(1)
        return if (min < 60) "$min min" else "${min / 60} h ${"%02d".format(Locale.US, min % 60)}"
    }

    /** A distância para a tela: "80 m", "350 m", "1,2 km", "24 km". */
    fun distanciaCurta(m: Double): String = when {
        m < 100 -> "${(m / 10.0).roundToInt().coerceAtLeast(1) * 10} m"
        m < 975 -> "${(m / 50.0).roundToInt() * 50} m"
        m < 9_950 -> String.format(Locale("pt", "BR"), "%.1f km", m / 1_000.0).replace(",0 km", " km")
        else -> "${CarState.num((m / 1_000.0).roundToInt())} km"
    }

    /** "19:42" daqui a [s] segundos (o relógio da central). */
    fun chegada(s: Double, agora: Long = System.currentTimeMillis()): String {
        val c = Calendar.getInstance().apply { timeInMillis = agora + (s * 1_000).toLong() }
        return "%02d:%02d".format(Locale.US, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    /** "19:42" como se fala: "19 e 42". Uma hora cheia: "19 horas"; "00:30": "meia-noite e 30". */
    fun horaFalada(hhmm: String): String {
        val h = hhmm.substringBefore(':').toIntOrNull() ?: return hhmm
        val m = hhmm.substringAfter(':').toIntOrNull() ?: return hhmm
        val hs = when (h) { 0 -> "meia-noite"; 12 -> "meio-dia"; else -> "$h" }
        return if (m > 0) "$hs e $m" else if (h == 0 || h == 12) hs else if (h == 1) "1 hora" else "$h horas"
    }

    /** "às 19 e 42", "à 1 hora", "ao meio-dia". */
    fun asHoras(hhmm: String): String {
        val t = horaFalada(hhmm)
        return when {
            t.startsWith("meia-noite") || t.startsWith("1 ") -> "à $t"
            t.startsWith("meio-dia") -> "ao $t"
            else -> "às $t"
        }
    }

    /** O nome do destino para falar: a primeira parte ("Shopping Tal, Avenida Tal, Bairro" → "Shopping Tal"). */
    fun destino(nome: String): String = lido(nome.substringBefore(',').trim()).ifBlank { "o destino" }

    /** O resumo de uma rota nova: "Rota para Shopping Tal: 12 quilômetros, cerca de 20 minutos, chegada às 19 e 42." */
    fun resumo(nome: String, m: Double, s: Double, agora: Long = System.currentTimeMillis()): String =
        "Rota para ${destino(nome)}: ${distancia(m)}, cerca de ${tempo(s)}, chegada ${asHoras(chegada(s, agora))}."

    /** "Faltam 8 quilômetros, cerca de 12 minutos. Você chega às 19 e 42." */
    fun falta(m: Double, s: Double, agora: Long = System.currentTimeMillis()): String {
        val d = distancia(m)
        return "${if (d.startsWith("1 ")) "Falta" else "Faltam"} $d, cerca de ${tempo(s)}. Você chega ${asHoras(chegada(s, agora))}."
    }
}
