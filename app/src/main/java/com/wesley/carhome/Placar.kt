package com.wesley.carhome

import android.content.Context
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * O placar da economia (v100, o Mark 100): quanto o King economizou em reais, hoje, nos últimos 7 dias e no mês, em
 * comparação com um sedã só a gasolina rodando os mesmos quilômetros.
 *
 * As contas, com as viagens guardadas ([Semana]):
 * - o sedã: km ÷ o consumo dele (Configurações; o padrão é o Corolla 2.0 com gasolina no Inmetro, 13 km/l) × o litro;
 * - o King: os litros gastos (medidos pelo tanque) × o litro, mais a energia da tomada × o kWh, se o preço do kWh
 *   estiver em Configurações. A energia da tomada é a bateria gasta com o carro ligado (o que o motor carregou já sai da
 *   conta) × 18,3 kWh × 1,1 (as perdas do carregador).
 * Sem o preço do litro não há placar (a tela e a voz pedem para preencher).
 */
object Placar {
    /** A bateria do King DM-i (a mesma conta da [Viagem]). */
    const val BATTERY_KWH = 18.3
    /** A tomada põe uns 10% a mais do que a bateria guarda (perdas do carregador). */
    const val CHARGE_LOSS = 1.1

    /** As contas de um período. [kwh] = null quando a energia da tomada não entrou (sem o preço do kWh). */
    class Conta(val km: Double, val evKm: Double, val liters: Double, val kwh: Double?, val sedanCost: Double, val realCost: Double) {
        val saved: Double get() = sedanCost - realCost
    }

    /** O placar inteiro: hoje, 7 dias e o mês, com os preços usados. */
    class Resumo(val today: Conta, val week: Conta, val month: Conta, val price: Double, val sedanKmL: Double, val kwhPrice: Double?)

    internal fun conta(recs: List<Semana.Rec>, price: Double, sedanKmL: Double, kwhPrice: Double?): Conta {
        val km = recs.sumOf { it.km }
        val ev = recs.sumOf { it.evKm }
        val liters = recs.sumOf { it.liters }
        // a bateria do período: o que o motor carregou numa viagem desconta o gasto de outra (nunca abaixo de zero)
        val batPct = recs.sumOf { it.batPct ?: 0.0 }.coerceAtLeast(0.0)
        val kwh = kwhPrice?.let { batPct / 100.0 * BATTERY_KWH * CHARGE_LOSS }
        val real = liters * price + (kwh ?: 0.0) * (kwhPrice ?: 0.0)
        val sedan = if (sedanKmL > 0.5) km / sedanKmL * price else 0.0
        return Conta(km, ev, liters, kwh, sedan, real)
    }

    /** Meia-noite de hoje e o dia 1º do mês, no relógio da central. */
    internal fun startOfDay(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    internal fun startOfMonth(now: Long): Long = Calendar.getInstance().apply {
        timeInMillis = startOfDay(now)
        set(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    /** O consumo do sedã de Configurações (entre 5 e 30 km/l; fora disso, o padrão). */
    fun sedanOf(cfg: Config): Double = Viagem.price(cfg.sedanKmL)?.takeIf { it in 5.0..30.0 } ?: DEFAULT_SEDAN_KML
    const val DEFAULT_SEDAN_KML = 13.0

    /** O placar de agora; null = sem o preço do litro em Configurações. */
    fun resumo(ctx: Context, now: Long = System.currentTimeMillis()): Resumo? {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val price = Viagem.price(cfg.fuelPrice) ?: return null
        val sedan = sedanOf(cfg)
        val kwh = kwhOf(cfg.kwhPrice)
        // uma leitura só, do mais antigo dos começos (o dia 1º ou 7 dias atrás)
        val all = Semana.recsSince(app, minOf(startOfMonth(now), now - 7 * 24 * 60 * 60_000L), now)
        return resumoOf(all, now, price, sedan, kwh)
    }

    /** O preço do kWh escrito em Configurações ("0,95"), de R$ 0,10 a R$ 5; null = vazio ou fora disso. */
    internal fun kwhOf(text: String): Double? =
        text.trim().replace("R$", "").trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.1..5.0 }

    internal fun resumoOf(all: List<Semana.Rec>, now: Long, price: Double, sedan: Double, kwh: Double?): Resumo {
        val dayStart = startOfDay(now)
        val monthStart = startOfMonth(now)
        val weekStart = now - 7 * 24 * 60 * 60_000L
        return Resumo(
            conta(all.filter { it.endedAt >= dayStart }, price, sedan, kwh),
            conta(all.filter { it.endedAt >= weekStart }, price, sedan, kwh),
            conta(all.filter { it.endedAt >= monthStart }, price, sedan, kwh),
            price, sedan, kwh,
        )
    }

    /** "R$ 85" economizados, ou "R$ 12 a mais" (o King gastou mais que o sedã). */
    fun money(v: Double): String = Viagem.money(abs(v))

    /** A frase de um período para a voz: "hoje, R$ 12" / "hoje, nada ainda" / "hoje, R$ 3 a mais que o sedã". */
    private fun part(label: String, c: Conta): String = when {
        c.km < 0.5 -> "$label, o carro ainda não rodou"
        c.saved >= 0.5 -> "$label, ${money(c.saved)}"
        c.saved <= -0.5 -> "$label, ${money(c.saved)} a mais que o sedã"
        else -> "$label, empatado com o sedã"
    }

    /** Para a voz (a ferramenta placar_da_economia e o protocolo): o placar em duas ou três frases. */
    fun spoken(r: Resumo?): String {
        if (r == null) return "Para o placar da economia eu preciso do preço do litro da gasolina: coloque em Configurações, na parte do Carro."
        val head = "Comparando com um sedã a gasolina de ${CarState.dec(r.sedanKmL)} km por litro, você economizou " +
            listOf(part("hoje", r.today), part("nos últimos 7 dias", r.week), part("no mês", r.month)).joinToString("; ") + "."
        val m = r.month
        val ev = if (m.km >= 1.0) " No mês foram ${CarState.num(m.km.roundToInt())} km, ${(m.evKm / m.km * 100).roundToInt().coerceIn(0, 100)}% no elétrico." else ""
        val light = if (r.kwhPrice == null) " A energia da tomada não entrou na conta: coloque o preço do kWh em Configurações." else ""
        return head + ev + light
    }

    /** Uma linha para o resumo da semana no WhatsApp. */
    fun weekLine(r: Resumo?): String? {
        val w = r?.week ?: return null
        if (w.km < 1.0) return null
        return if (w.saved >= 0.5) "Placar da economia: ${money(w.saved)} a menos que um sedã a gasolina de ${CarState.dec(r.sedanKmL)} km/l"
        else "Placar da economia: ${money(w.saved)} a mais que um sedã a gasolina de ${CarState.dec(r.sedanKmL)} km/l"
    }

    /** Pela voz. */
    fun byVoice(ctx: Context): String = try { spoken(resumo(ctx)) } catch (e: Exception) { "Não consegui fazer a conta do placar agora." }
}
