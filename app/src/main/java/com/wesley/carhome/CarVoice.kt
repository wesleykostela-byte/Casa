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
        // v81: o consumo só da gasolina medido pelo Jarvis, quanto o tanque dá com ele e se chega em casa (pela rota de
        // verdade): a autonomia da BYD diverge muito
        val real = try {
            val r2 = Consumo.real(Viagem.current(ctx))
            val auto = Autonomia.calc(ctx, s.fuel, s.evRange, r2)
            val tank = auto.tank
            " " + Consumo.describe(r2).replaceFirstChar { it.uppercase() } + "." +
                (tank?.let {
                    " Por esse consumo" + (if (it.measured) "" else " (ainda sem medição, estimativa de estrada de ${CarState.dec(it.kmL)} km/l)") +
                        ", o tanque dá uns ${CarState.num(it.km)} km; com a bateria, ${CarState.num(auto.range ?: it.km)} km. Use estes números, não os da BYD."
                } ?: "") +
                (Autonomia.spoken(auto)?.let { " $it" } ?: "")
        } catch (e: Exception) {
            ""
        }
        return s.summary() + real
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

    /**
     * A frase do comando das janelas. Depois de o carro aceitar, o Jarvis não fica acompanhando a
     * janela andar: diz o que mandou e pronto (pedido do Wesley em 11/12, depois do teste no carro).
     */
    fun windowsResult(which: List<Int>, act: String, pct: Int?, r: JSONObject): String {
        val name = CarState.windowsName(which)
        val plural = which.size > 1
        if (!r.optBoolean("ok")) {
            return when (r.optString("erro")) {
                "recusado" -> "O carro recusou o comando de $name." + problem(r)
                else -> "Não consegui mexer em $name." + problem(r)
            }
        }
        val p = pct ?: r.optInt("pedido_pct", -1)
        if (r.optBoolean("ja_estava")) {
            return when {
                act == "fechar" || (act == "pct" && p == 0) -> if (plural) "${name.cap()} já estavam fechadas." else "${name.cap()} já estava fechada."
                act == "abrir" || (act == "pct" && p == 100) -> if (plural) "${name.cap()} já estavam todas abertas." else "${name.cap()} já estava toda aberta."
                act == "pct" -> "${name.cap()} já ${if (plural) "estavam" else "estava"} em $p%."
                else -> "${name.cap()} já ${if (plural) "estavam" else "estava"} assim."
            }
        }
        if (act == "pct") {
            val before = ints(r.optJSONArray("antes"))
            val asked = ints(r.optJSONArray("pedidas")).filterNotNull().ifEmpty { which }
            val closing = asked.all { i -> (before.getOrNull(i) ?: 0) > p }
            val approx = r.optInt("aproximado", 0)
            if (approx != 0) {
                // o carro não tem o ponto exato: foi o comando mais perto
                val what = when (approx) {
                    CarBus.WIN_CLOSE -> "Fechando $name"
                    CarBus.WIN_VENT -> "Deixando uma fresta " + inName(name)
                    CarBus.WIN_HALF -> "Deixando $name na metade"
                    else -> "Abrindo $name"
                }
                return "$what, o mais perto de $p% que este carro deixa escolher pela central."
            }
            return when {
                p <= 0 -> "Fechando $name."
                p >= 100 -> "Abrindo $name por completo."
                closing -> "Fechando $name até $p%."
                else -> "Abrindo $name até $p%."
            }
        }
        return when (act) {
            "fechar" -> "Fechando $name."
            "parar" -> "Parei $name."
            "meio" -> "Abrindo $name até a metade."
            "fresta" -> "Deixando uma fresta " + inName(name) + "."
            else -> "Abrindo $name."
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
        if (r.optBoolean("ja_estava")) return if (open) "O porta-malas já estava aberto." else "O porta-malas já estava fechado."
        return if (open) "Abrindo o porta-malas." else "Fechando o porta-malas."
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
