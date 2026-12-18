package com.wesley.jarviscelular

import com.wesley.nuvem.EstadoCarro
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** As frases da tela do celular, a partir do estado que o carro mandou (separadas da tela para os testes). */
object Formato {
    enum class Tom { OK, NEUTRO, ATENCAO }

    class Linha(val texto: String, val tom: Tom)

    private val br = Locale("pt", "BR")
    private const val MIN = 60_000L
    private const val HORA = 60 * MIN
    private const val DIA = 24 * HORA

    fun num(n: Int): String = NumberFormat.getIntegerInstance(br).format(n)
    fun dec(d: Double): String = String.format(br, "%.1f", d)

    /** "R$ 69,86"; a partir de R$ 100, sem centavos ("R$ 310"). */
    fun dinheiro(v: Double): String {
        val a = abs(v)
        return if (a >= 100) "R$ " + num(a.roundToInt()) else "R$ " + String.format(br, "%.2f", a)
    }

    /** "agora", "há 40 s", "há 3 min", "há 2 h", "há 3 dias". */
    fun ha(ms: Long): String = when {
        ms < 10_000L -> "agora"
        ms < MIN -> "há ${ms / 1000} s"
        ms < HORA -> "há ${ms / MIN} min"
        ms < DIA -> "há ${ms / HORA} h"
        ms < 2 * DIA -> "há 1 dia"
        else -> "há ${ms / DIA} dias"
    }

    /** "18:32" (hoje), "ontem às 18:32" ou "14/12 às 18:32". */
    fun hora(at: Long, now: Long): String {
        val h = SimpleDateFormat("HH:mm", br).format(Date(at))
        val a = Calendar.getInstance().apply { timeInMillis = at }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        val sameDay = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        if (sameDay) return h
        b.add(Calendar.DAY_OF_YEAR, -1)
        val yesterday = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return if (yesterday) "ontem às $h" else SimpleDateFormat("dd/MM", br).format(Date(at)) + " às $h"
    }

    /** "às 18:32" (hoje), "ontem às 18:32" ou "14/12 às 18:32" (para "Desligado às 18:32" sem "às ontem às"). */
    fun quando(at: Long, now: Long): String = hora(at, now).let { if (it.contains("às")) it else "às $it" }

    /**
     * v106: "Desligado às 18:32", ou "Desligado antes das 18:32" quando a hora é aproximada (o app da central não viu o
     * momento de desligar; vale a primeira leitura com o carro já desligado).
     */
    fun desligado(e: EstadoCarro, now: Long): String = "Desligado" + (e.desligadoEm?.let { at ->
        val q = quando(at, now)
        " " + if (e.desligadoAprox == true) q.replace("às", "antes das") else q
    } ?: "")

    /** A linha de cima: ligado agora, desligado às tal hora, ou sem notícias. */
    fun status(e: EstadoCarro, now: Long): Linha {
        val age = (now - e.em).coerceAtLeast(0L)
        return when {
            e.ligado == true && age < 3 * MIN -> Linha("Ligado agora, atualizado ${ha(age)}", Tom.OK)
            // ligado na última leitura, mas sem notícias: a central fechou o app antes de avisar que desligou
            e.ligado == true -> Linha("Sem notícias do carro ${ha(age)} (estava ligado)", Tom.ATENCAO)
            e.ligado == false -> Linha(
                desligado(e, now) + (if (age >= 3 * MIN) ", lido ${ha(age)}" else ""),
                Tom.NEUTRO,
            )
            else -> Linha("Última leitura ${ha(age)}", Tom.NEUTRO)
        }
    }

    private fun joinPt(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + " e " + items.last()
    }

    /**
     * v104: uma leitura de pelo menos 1 minuto depois de desligar (a central ficou acordada, carregando): aí as travas e as
     * portas valem. Na leitura da hora de desligar você ainda está dentro do carro, sem ter travado.
     */
    fun depoisDeDesligar(e: EstadoCarro): Boolean = e.ligado == false && (e.desligadoEm?.let { e.em - it >= 60_000L } ?: false)

    private fun portasValem(e: EstadoCarro): Boolean = e.ligado == true || depoisDeDesligar(e)

    /** As travas: "Portas travadas" ou "Destravadas: do motorista e do passageiro". null = o carro não informou. */
    fun travas(e: EstadoCarro): Linha? {
        if (e.travas.all { it == null }) return null
        if (!portasValem(e)) return Linha("Travas: sem leitura depois de desligar", Tom.NEUTRO)
        val d = e.destravadas
        // v118 (auditoria CEL-01, que ficou pela metade): o que não veio não conta como travado
        val semLeitura = (0 until 4).filter { e.travas.getOrNull(it) == null }
        return when {
            d.isEmpty() && semLeitura.isEmpty() -> Linha("Portas travadas", Tom.OK)
            d.isEmpty() -> Linha("Travadas as lidas; sem leitura: " + joinPt(semLeitura.map { "a " + EstadoCarro.PORTA[it] }), Tom.NEUTRO)
            d.size == 4 -> Linha("Portas destravadas", Tom.ATENCAO)
            else -> Linha("Destravada: " + joinPt(d.map { "a " + EstadoCarro.PORTA[it] }), Tom.ATENCAO)
        }
    }

    /** As janelas: "Janelas fechadas" ou "Aberta: a do motorista (30%)". */
    fun janelas(e: EstadoCarro): Linha? {
        if (e.janelas.all { it == null }) return null
        val open = e.janelasAbertas
        // v118 (auditoria CEL-01): a janela sem leitura não conta como fechada
        val semLeitura = (0 until 4).filter { e.janelas.getOrNull(it) == null }
        if (open.isEmpty() && semLeitura.isNotEmpty()) {
            return Linha("Fechadas as lidas; sem leitura: " + joinPt(semLeitura.map { "a " + EstadoCarro.JANELA[it] }), Tom.NEUTRO)
        }
        if (open.isEmpty()) return Linha("Janelas fechadas", Tom.OK)
        val parts = open.map { "a " + EstadoCarro.JANELA[it] + " (${e.janelas[it]}%)" }
        return Linha((if (open.size > 1) "Abertas: " else "Aberta: ") + joinPt(parts), Tom.ATENCAO)
    }

    /** Portas, porta-malas e capô. */
    fun portas(e: EstadoCarro): Linha? {
        if (e.portas.all { it == null }) return null
        // desligado, só o porta-malas e o capô valem (a porta do motorista pode estar aberta na hora de sair)
        if (!portasValem(e)) {
            val o = listOfNotNull(if (e.portaMalasAberto) "porta-malas" else null, if (e.capoAberto) "capô" else null)
            return if (o.isEmpty()) Linha("Porta-malas e capô fechados", Tom.OK) else Linha("Aberto: " + joinPt(o), Tom.ATENCAO)
        }
        val open = e.portasAbertas.map { "porta " + EstadoCarro.PORTA[it] } +
            listOfNotNull(if (e.portaMalasAberto) "porta-malas" else null, if (e.capoAberto) "capô" else null)
        // v118 (auditoria CEL-01): a porta, o porta-malas ou o capô sem leitura não contam como fechados
        if (open.isEmpty() && (0 until 6).any { e.portas.getOrNull(it) == null }) {
            return Linha("Fechados os lidos (faltou a leitura de alguma porta)", Tom.NEUTRO)
        }
        return if (open.isEmpty()) Linha("Portas, porta-malas e capô fechados", Tom.OK)
        else Linha("Aberto: " + joinPt(open), Tom.ATENCAO)
    }

    /** "Autonomia de 644 km: 619 no tanque e 25 na bateria". */
    fun autonomia(e: EstadoCarro): String? {
        val total = e.autonomiaTotal ?: return null
        val parts = listOfNotNull(e.autonomiaTanque?.let { "${num(it)} no tanque" }, e.autonomiaEletrica?.let { "${num(it)} na bateria" })
        return "Autonomia de ${num(total)} km" + if (parts.isNotEmpty()) ": " + joinPt(parts) else ""
    }

    /** "112 km, 63% no elétrico, 1,9 L de gasolina". */
    fun viagem(e: EstadoCarro): String? {
        val km = e.viagemKm ?: return null
        return listOfNotNull(
            "${num(km)} km",
            e.viagemEvPct?.let { "$it% no elétrico" },
            e.viagemLitros?.let { "${dec(it)} L de gasolina" },
        ).joinToString(", ")
    }

    /** "R$ 69,86 em 7 dias e R$ 310 no mês". */
    fun placar(e: EstadoCarro): Linha? {
        val w = e.placarSemana
        val m = e.placarMes
        if (w == null && m == null) return null
        fun part(v: Double?, label: String) = v?.let { (if (it < -0.5) "${dinheiro(it)} a mais" else dinheiro(it)) + " $label" }
        val text = listOfNotNull(part(w, "em 7 dias"), part(m, "no mês")).let { joinPt(it) }
        return Linha(text, if ((w ?: m ?: 0.0) >= -0.5) Tom.OK else Tom.ATENCAO)
    }

    /** "Hodômetro 41.956 km, lá fora 31 °C, ar ligado em 22 °C". */
    fun extras(e: EstadoCarro): String? = listOfNotNull(
        e.hodometro?.let { "Hodômetro ${num(it)} km" },
        e.fora?.let { "lá fora $it °C" },
        when (e.arLigado) {
            true -> "ar ligado" + (e.arTemp?.let { " em $it °C" } ?: "")
            false -> "ar desligado"
            null -> null
        },
    ).joinToString(", ").ifBlank { null }

    /** O psi de cada pneu ("--" sem leitura). */
    fun psi(e: EstadoCarro, i: Int): String = e.pneusPsi.getOrNull(i)?.toString() ?: "--"

    // ---------- v104 ----------

    /**
     * A frase principal do carro parado ou andando: o que precisa de atenção primeiro (janela, porta, trava, pneu), ou
     * "Tudo certo". É a primeira coisa da tela e do widget.
     */
    fun resumo(e: EstadoCarro): Linha {
        val problemas = ArrayList<String>()
        val open = e.janelasAbertas
        if (open.isNotEmpty()) problemas += if (open.size == 1) "janela ${EstadoCarro.JANELA[open[0]]} aberta" else "${open.size} janelas abertas"
        val doors = if (portasValem(e)) e.portasAbertas.size else 0
        if (doors > 0) problemas += if (doors == 1) "porta aberta" else "$doors portas abertas"
        if (e.portaMalasAberto) problemas += "porta-malas aberto"
        if (e.capoAberto) problemas += "capô aberto"
        if (depoisDeDesligar(e) && e.destravadas.isNotEmpty()) problemas += "destravado"
        val pneus = e.pneusAlerta.indices.filter { e.pneusAlerta[it] }
        if (pneus.isNotEmpty()) problemas += if (pneus.size == 1) "pneu ${EstadoCarro.PNEU[pneus[0]]} baixo" else "${pneus.size} pneus baixos"
        if (problemas.isNotEmpty()) return Linha("Atenção: " + joinPt(problemas), Tom.ATENCAO)
        // v106 (auditoria CEL-01): "fechado" e "travado" só com o valor lido; o que não veio não conta como fechado
        val windowsRead = e.janelas.all { it != null }
        val trunkRead = e.portas.getOrNull(5) != null
        val locksRead = e.travas.all { it != null }
        return when {
            e.ligado == true -> {
                val v = e.velocidade
                if ((v == null || v == 0) && (e.marcha == "P" || v == 0)) Linha("Ligado, parado", Tom.OK)
                else Linha("Rodando" + (v?.takeIf { it > 0 }?.let { " a $it km/h" } ?: ""), Tom.OK)
            }
            windowsRead && trunkRead && depoisDeDesligar(e) && locksRead -> Linha("Tudo certo: travado e fechado", Tom.OK)
            windowsRead && trunkRead && depoisDeDesligar(e) -> Linha("Janelas e porta-malas fechados; travas sem leitura", Tom.NEUTRO)
            windowsRead && trunkRead -> Linha("Tudo certo: janelas e porta-malas fechados", Tom.OK)
            windowsRead -> Linha("Janelas fechadas; porta-malas sem leitura", Tom.NEUTRO)
            else -> Linha("Sem a leitura de todas as janelas", Tom.NEUTRO)
        }
    }

    /** "Em casa", "A 3,2 km de casa" ou "A 450 m de casa"; null = o carro não sabe a casa. */
    fun casa(e: EstadoCarro): String? {
        val m = e.casaM ?: return null
        return when {
            m <= 100 -> "Em casa"
            m < 1_000 -> "A ${(m / 10) * 10} m de casa"
            m < 100_000 -> "A ${dec(m / 1000.0)} km de casa"
            else -> "A ${num(m / 1000)} km de casa"
        }
    }

    /** "1.230 km no mês, 45% no elétrico" (e a semana). */
    fun kms(e: EstadoCarro): String? {
        val parts = listOfNotNull(
            e.kmSemana?.let { "${num(it)} km em 7 dias" },
            e.kmMes?.let { "${num(it)} km no mês" + (e.evPctMes?.let { p -> ", $p% no elétrico" } ?: "") },
        )
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }

    /** "15,8 km/l na gasolina". */
    fun consumo(e: EstadoCarro): String? = e.kmL?.let { "${dec(it)} km/l na gasolina" }

    /** Uma viagem da lista: o quando e o resto. */
    fun viagemQuando(v: EstadoCarro.Viagem, now: Long): String = hora(v.inicio, now).replaceFirstChar { it.uppercase() }

    fun viagemLinha(v: EstadoCarro.Viagem): String {
        val min = ((v.fim - v.inicio) / MIN).toInt().coerceAtLeast(1)
        val dur = if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
        return listOfNotNull(
            "${dec(v.km)} km",
            dur,
            v.evPct?.let { "$it% elétrico" },
            v.litros?.takeIf { it >= 0.05 }?.let { "${dec(it)} L" },
        ).joinToString(", ")
    }

    // ---------- v105: o widget ----------

    enum class Icone { CASA, LOCAL, LIGADO, PARADO, AUTONOMIA, PNEU, TEMPERATURA, ROTA, REVISAO }

    /** Uma linha do widget: o desenho, o texto e a cor. */
    class Item(val icone: Icone, val texto: String, val tom: Tom)

    /**
     * A frase principal do widget: a do app, mas o carro "ligado" sem notícias há 3 minutos ou mais (a central sem
     * internet ou fechada antes de avisar que desligou) não aparece como rodando.
     */
    fun widgetResumo(e: EstadoCarro, now: Long): Linha =
        if (e.ligado == true && now - e.em >= 3 * MIN) Linha("Sem notícias do carro desde ${hora(e.em, now)}", Tom.ATENCAO)
        else resumo(e)

    /**
     * As linhas do widget, da mais útil para a menos (o grande mostra 4, o alto 7): onde está, ligado ou desligado, a
     * autonomia, os pneus, a temperatura lá fora, os km da semana e a próxima revisão. Só o que o carro informou.
     */
    fun widgetItens(e: EstadoCarro, now: Long): List<Item> {
        val out = ArrayList<Item>()
        val longe = casa(e)
        when {
            e.casaM != null && e.emCasa -> out += Item(Icone.CASA, "Em casa", Tom.NEUTRO)
            longe != null -> out += Item(Icone.LOCAL, longe + (e.lugar?.let { ", $it" } ?: ""), Tom.NEUTRO)
            else -> e.lugar?.let { out += Item(Icone.LOCAL, it, Tom.NEUTRO) }
        }
        when (e.ligado) {
            // v106 (auditoria CEL-06): hora fixa, não "agora" (o widget fica até a próxima olhada sem mudar)
            true -> out += Item(Icone.LIGADO, "Ligado, leitura ${quando(e.em, now)}", if (now - e.em < 3 * MIN) Tom.OK else Tom.ATENCAO)
            false -> out += Item(Icone.PARADO, desligado(e, now), Tom.NEUTRO)
            null -> {}
        }
        e.autonomiaTotal?.let { out += Item(Icone.AUTONOMIA, "${num(it)} km de autonomia", Tom.NEUTRO) }
        pneusItem(e)?.let { out += it }
        // a temperatura de uma leitura de horas atrás não é a de agora
        e.fora?.takeIf { now - e.em < HORA }?.let { out += Item(Icone.TEMPERATURA, "$it °C lá fora", Tom.NEUTRO) }
        e.kmSemana?.let { km ->
            out += Item(Icone.ROTA, "${num(km)} km em 7 dias" + (e.evPctMes?.let { ", $it% elétrico no mês" } ?: ""), Tom.NEUTRO)
        }
        e.manutencao?.takeIf { it.isNotBlank() }?.let { out += Item(Icone.REVISAO, it, Tom.NEUTRO) }
        return out
    }

    /** "Pneus de 34 a 35 psi"; com alerta, o pneu e o psi ("Traseiro direito: 26 psi"). */
    fun pneusItem(e: EstadoCarro): Item? {
        val baixos = e.pneusAlerta.indices.filter { e.pneusAlerta[it] }
        if (baixos.isNotEmpty()) {
            val t = if (baixos.size == 1) {
                val i = baixos[0]
                EstadoCarro.PNEU[i].replaceFirstChar { it.uppercase() } + (e.pneusPsi.getOrNull(i)?.let { ": $it psi" } ?: " baixo")
            } else "${baixos.size} pneus baixos: " + baixos.joinToString(", ") { psi(e, it) } + " psi"
            return Item(Icone.PNEU, t, Tom.ATENCAO)
        }
        val known = e.pneusPsi.filterNotNull()
        if (known.isEmpty()) return null
        val lo = known.min()
        val hi = known.max()
        return Item(Icone.PNEU, if (lo == hi) "Pneus com $lo psi" else "Pneus de $lo a $hi psi", Tom.NEUTRO)
    }

    /** A linha do widget largo e baixo: "Autonomia 838 km, em casa" (v106: e a hora da leitura, se tiver mais de 1 hora). */
    fun widgetLargo(e: EstadoCarro, now: Long): String = listOfNotNull(
        e.autonomiaTotal?.let { "Autonomia ${num(it)} km" },
        casa(e)?.replaceFirstChar { if (e.autonomiaTotal != null) it.lowercase() else it.toString() },
        leituraVelha(e, now),
    ).joinToString(", ")

    /** A linha do widget pequeno: "Bateria 58%, tanque 100%" (v106: e a hora da leitura, se tiver mais de 1 hora). */
    fun widgetPequeno(e: EstadoCarro, now: Long): String = listOfNotNull(
        e.bateria?.let { "Bateria $it%" },
        e.tanque?.let { (if (e.bateria != null) "tanque" else "Tanque") + " $it%" },
        leituraVelha(e, now),
    ).joinToString(", ")

    /** "leitura das 18:32" quando a leitura do carro tem mais de 1 hora (com o carro desligado, é a do desligar). */
    fun leituraVelha(e: EstadoCarro, now: Long): String? {
        if (now - e.em <= HORA) return null
        val q = quando(e.em, now)
        return if (q.startsWith("às ")) "leitura das " + q.removePrefix("às ") else "leitura de $q"
    }
}
