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

    /** A linha de cima: ligado agora, desligado às tal hora, ou sem notícias. */
    fun status(e: EstadoCarro, now: Long): Linha {
        val age = (now - e.em).coerceAtLeast(0L)
        return when {
            e.ligado == true && age < 3 * MIN -> Linha("Ligado agora, atualizado ${ha(age)}", Tom.OK)
            // ligado na última leitura, mas sem notícias: a central fechou o app antes de avisar que desligou
            e.ligado == true -> Linha("Sem notícias do carro ${ha(age)} (estava ligado)", Tom.ATENCAO)
            e.ligado == false -> Linha(
                "Desligado" + (e.desligadoEm?.let { " às ${hora(it, now)}" } ?: "") + (if (age >= 3 * MIN) ", leitura de ${ha(age)}" else ""),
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

    /** As travas: "Portas travadas" ou "Destravadas: do motorista e do passageiro". null = o carro não informou. */
    fun travas(e: EstadoCarro): Linha? {
        if (e.travas.all { it == null }) return null
        val d = e.destravadas
        return when {
            d.isEmpty() -> Linha("Portas travadas", Tom.OK)
            d.size == 4 -> Linha("Portas destravadas", Tom.ATENCAO)
            else -> Linha("Destravada: " + joinPt(d.map { "a " + EstadoCarro.PORTA[it] }), Tom.ATENCAO)
        }
    }

    /** As janelas: "Janelas fechadas" ou "Aberta: a do motorista (30%)". */
    fun janelas(e: EstadoCarro): Linha? {
        if (e.janelas.all { it == null }) return null
        val open = e.janelasAbertas
        if (open.isEmpty()) return Linha("Janelas fechadas", Tom.OK)
        val parts = open.map { "a " + EstadoCarro.JANELA[it] + " (${e.janelas[it]}%)" }
        return Linha((if (open.size > 1) "Abertas: " else "Aberta: ") + joinPt(parts), Tom.ATENCAO)
    }

    /** Portas, porta-malas e capô. */
    fun portas(e: EstadoCarro): Linha? {
        if (e.portas.all { it == null }) return null
        val open = e.portasAbertas.map { "porta " + EstadoCarro.PORTA[it] } +
            listOfNotNull(if (e.portaMalasAberto) "porta-malas" else null, if (e.capoAberto) "capô" else null)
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
}
