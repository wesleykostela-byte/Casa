package com.wesley.carhome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * As ferramentas do carro para o Claude (e para o vigia de "desligou com janela aberta"):
 * fazem o pedido ao carro e devolvem, em frases, o que aconteceu de verdade (lido de volta).
 * Bloqueiam: chame fora da thread da tela.
 */
object CarVoice {

    /** Posições pelo nome que o Claude manda. */
    val WHICH = linkedMapOf(
        "todas" to listOf(0, 1, 2, 3),
        "motorista" to listOf(0),
        "passageiro" to listOf(1),
        "traseira_esquerda" to listOf(2),
        "traseira_direita" to listOf(3),
        "dianteiras" to listOf(0, 1),
        "traseiras" to listOf(2, 3),
    )

    val ACTIONS = listOf("abrir", "fechar", "meio", "fresta", "parar")

    private fun ask(ctx: Context, cmd: String): JSONObject = CarLink.request(ctx, cmd)

    private fun disabled(ctx: Context): String? =
        if (!Config(ctx.applicationContext).carEnabled) "As funções do carro estão desligadas nas Configurações do Jarvis." else null

    // ---------- dados ----------

    fun data(ctx: Context): String {
        disabled(ctx)?.let { return it }
        val r = try { ask(ctx, "ler") } catch (e: CarException) { return "Não consegui ler o carro: ${e.message}" }
        val s = CarState(r)
        if (!s.hasData) {
            val why = r.optString("sem_ajudante").ifBlank { null } ?: s.problemsShort() ?: "o carro não respondeu"
            return "Não consegui ler o carro: $why"
        }
        return s.summary()
    }

    // ---------- janelas ----------

    /** `qual` = chave de [WHICH]; `acao` = abrir, fechar, meio, fresta ou parar; `pct` = ponto exato (0 fechada, 100 aberta). */
    fun windows(ctx: Context, qual: String, acao: String, pct: Int?): String {
        disabled(ctx)?.let { return it }
        val which = WHICH[qual] ?: return "Não entendi quais janelas: $qual."
        val act = if (pct != null) "pct" else acao.ifBlank { "abrir" }
        if (pct == null && act !in ACTIONS) return "Não entendi o que fazer com as janelas: $acao."
        val cmd = "janelas ${which.joinToString(",")} " + if (pct != null) "pct ${pct.coerceIn(0, 100)}" else act
        val r = try { ask(ctx, cmd) } catch (e: CarException) { return "Não consegui falar com o carro: ${e.message}" }
        return windowsResult(which, act, pct, r)
    }

    fun windowsResult(which: List<Int>, act: String, pct: Int?, r: JSONObject): String {
        val name = CarState.windowsName(which)
        val plural = which.size > 1
        if (!r.optBoolean("ok")) {
            return when (r.optString("erro")) {
                "recusado" -> "O carro recusou o comando de $name." + problem(r)
                else -> "Não consegui mexer em $name." + problem(r)
            }
        }
        val before = ints(r.optJSONArray("antes"))
        val after = ints(r.optJSONArray("depois"))
        if (r.optBoolean("ja_estava")) {
            return when (act) {
                "fechar" -> if (plural) "${name.cap()} já estavam fechadas." else "${name.cap()} já estava fechada."
                "abrir" -> if (plural) "${name.cap()} já estavam todas abertas." else "${name.cap()} já estava toda aberta."
                else -> "${name.cap()} já estava assim."
            }
        }
        val asked = ints(r.optJSONArray("pedidas")).filterNotNull().ifEmpty { which }
        val moved = asked.any { i -> before.getOrNull(i) != null && after.getOrNull(i) != null && before[i] != after[i] }
        val known = asked.any { i -> after.getOrNull(i) != null }
        val done = when (act) {
            "fechar" -> "Fechando $name"
            "meio" -> "Abrindo $name até a metade"
            "fresta" -> "Deixando uma fresta " + inName(name)
            "pct" -> {
                val p = pct ?: r.optInt("pedido_pct")
                val target = when {
                    p <= 0 -> if (plural) "fechadas" else "fechada"
                    p >= 100 -> if (plural) "todas abertas" else "toda aberta"
                    else -> "$p% " + if (plural) "abertas" else "aberta"
                }
                "Deixando $name $target"
            }
            else -> "Abrindo $name"
        }
        val approx = if (r.optBoolean("aproximado") && act == "pct") {
            " Este carro não deixa escolher o ponto exato pela central; usei o mais perto (fechada, fresta, metade ou toda aberta)."
        } else ""
        val now = if (known) {
            " Agora: " + asked.joinToString(", ") { i -> "${CarState.WINDOW[i].removePrefix("do ")} ${after.getOrNull(i) ?: "?"}% aberta" } + "."
        } else ""
        return when {
            act == "parar" -> "Parei $name.$now"
            moved || !known -> "$done.$approx$now"
            else -> "Mandei, e o carro aceitou, mas $name não se mexeu ainda. Pode ser que ele só deixe com o carro ligado.$now"
        }
    }

    // ---------- ar ----------

    /**
     * Ar-condicionado: qualquer combinação. `lado` = "motorista", "passageiro" ou vazio (os dois, se o
     * ar estiver com temperaturas separadas).
     */
    fun ac(ctx: Context, ligar: Boolean?, temperatura: Int?, ventilacao: Int?, automatico: Boolean?, recircular: Boolean?, lado: String?): String {
        disabled(ctx)?.let { return it }
        if (ligar == null && temperatura == null && ventilacao == null && automatico == null && recircular == null) {
            return "Diga o que fazer no ar: ligar, desligar, temperatura, ventilação, automático ou recirculação."
        }
        val out = mutableListOf<String>()
        try {
            if (ligar == false) {
                val r = ask(ctx, "ar desliga")
                return when {
                    r.optBoolean("ja_estava") -> "O ar já estava desligado."
                    r.optBoolean("ok") -> "Desliguei o ar."
                    else -> "Não consegui desligar o ar." + problem(r)
                }
            }
            if (ligar == true) {
                val r = ask(ctx, "ar liga")
                out += when {
                    r.optBoolean("ja_estava") -> "O ar já estava ligado."
                    r.optBoolean("ok") -> "Liguei o ar."
                    else -> "Não consegui ligar o ar." + problem(r)
                }
            }
            if (temperatura != null) {
                val zones = when (lado) {
                    "motorista" -> "1"
                    "passageiro" -> "2"
                    else -> ""
                }
                val r = ask(ctx, "ar temp $temperatura $zones".trim())
                val t = r.optInt("temperatura", temperatura)
                out += when {
                    r.optString("erro") == "fahrenheit" -> "O ar está em Fahrenheit; não mudei a temperatura."
                    r.optBoolean("ok") -> (if (t != temperatura) "O ar vai de ${r.optInt("min", 17)} a ${r.optInt("max", 33)} graus: coloquei em $t." else "Temperatura em $t graus.") +
                        when (lado) { "motorista" -> " (lado do motorista)"; "passageiro" -> " (lado do passageiro)"; else -> "" }
                    else -> "Não consegui mudar a temperatura" + (if (r.has("depois")) "; ficou em ${r.optInt("depois")} graus." else ".") + problem(r)
                }
            }
            if (ventilacao != null) {
                val r = ask(ctx, "ar vento $ventilacao")
                val l = r.optInt("nivel", ventilacao)
                out += when {
                    r.optBoolean("ok") -> "Ventilação no $l" + (if (l != ventilacao) " (vai de 1 a 7)." else ".")
                    else -> "Não consegui mudar a ventilação." + problem(r)
                }
            }
            if (automatico == true) {
                val r = ask(ctx, "ar auto")
                out += if (r.optBoolean("ok")) (if (r.optBoolean("ja_estava")) "Já estava no automático." else "Ar no automático.") else "Não consegui pôr no automático." + problem(r)
            }
            if (recircular != null) {
                val r = ask(ctx, "ar recircula ${if (recircular) "sim" else "nao"}")
                out += if (r.optBoolean("ok")) {
                    if (recircular) "Recirculando o ar de dentro." else "Puxando ar de fora."
                } else "Não consegui mudar a recirculação." + problem(r)
            }
        } catch (e: CarException) {
            out += "Não consegui falar com o carro: ${e.message}"
        }
        return out.joinToString(" ")
    }

    // ---------- porta-malas ----------

    fun trunk(ctx: Context, open: Boolean): String {
        disabled(ctx)?.let { return it }
        val r = try { ask(ctx, if (open) "portamalas abre" else "portamalas fecha") } catch (e: CarException) {
            return "Não consegui falar com o carro: ${e.message}"
        }
        val what = if (open) "abrir" else "fechar"
        if (!r.optBoolean("ok")) {
            return when (r.optString("erro")) {
                "andando" -> "Não mexo no porta-malas com o carro andando."
                "fora_do_p" -> "Coloque no P para eu $what o porta-malas."
                "sem_velocidade" -> "Não mexi no porta-malas: não consegui confirmar que o carro está parado."
                "sem_funcao" -> "O porta-malas deste carro não abre pela central; só pelo botão ou pela chave."
                "recusado" -> "O carro recusou $what o porta-malas." + problem(r)
                else -> "Não consegui $what o porta-malas." + problem(r)
            }
        }
        val after = if (r.has("depois") && !r.isNull("depois")) r.optInt("depois") else null
        return when {
            open && after == 1 -> "Abri o porta-malas."
            !open && after == 0 -> "Fechei o porta-malas."
            else -> "Mandei $what o porta-malas e o carro aceitou, mas ainda não vi ele ${if (open) "abrir" else "fechar"}."
        }
    }

    // ---------- apoio ----------

    private fun problem(r: JSONObject): String {
        val p = r.optString("problema").ifBlank { r.optString("sem_ajudante") }
        return if (p.isBlank()) "" else " (Motivo técnico: ${p.take(140)})"
    }

    private fun ints(a: JSONArray?): List<Int?> {
        if (a == null) return emptyList()
        return List(a.length()) { i -> if (a.isNull(i)) null else a.optInt(i) }
    }

    /** "na janela do motorista", "nas janelas da frente", "em todas as janelas". */
    private fun inName(name: String): String = when {
        name.startsWith("todas") -> "em $name"
        name.startsWith("as ") || name.startsWith("a ") -> "n$name"
        else -> "em $name"
    }

    private fun String.cap(): String = replaceFirstChar { it.uppercase() }
}
