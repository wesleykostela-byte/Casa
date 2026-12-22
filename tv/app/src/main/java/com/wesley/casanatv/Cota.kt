package com.wesley.casanatv

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v14: o plano grátis da Tuya dá 26.000 consultas por mês, divididas entre a TV e o carro. A tela lia o portão a cada 15 s:
 * aberta o dia inteiro (o Fire Stick agora fica ligado 24 h), gastava o mês em menos de 5 dias, e o portão deixava de
 * obedecer aos apps até o dia 1º. Aqui ficam a conta do mês e de quanto em quanto tempo a tela lê o portão.
 */
object Cota {
    const val LIMITE = 26_000

    /** Passando disto no mês, a tela só lê o portão quando alguém mexe no controle: o resto fica para o carro. */
    const val ECONOMIA = 13_000

    /** Até aqui depois da última tecla, conta como alguém na frente da TV. */
    const val MEXENDO_MS = 3 * 60_000L
    const val RAPIDO_MS = 15_000L
    const val POUPANDO_MS = 60_000L
    const val PARADO_MS = 10 * 60_000L

    fun mes(agora: Long): String = SimpleDateFormat("yyyy-MM", Locale.US).format(Date(agora))

    /** Quantas consultas já foram no [mes] ([guardado] = "2026-12|1234"). */
    fun usadas(guardado: String, mes: String): Int =
        if (guardado.substringBefore('|') == mes) guardado.substringAfter('|', "").toIntOrNull() ?: 0 else 0

    fun somar(guardado: String, mes: String): String = "$mes|${usadas(guardado, mes) + 1}"

    /** De quanto em quanto tempo a tela lê o portão, [semMexer] ms depois da última tecla; null = só quando mexerem. */
    fun intervalo(semMexer: Long, usadas: Int): Long? = when {
        semMexer < MEXENDO_MS -> if (usadas < ECONOMIA) RAPIDO_MS else POUPANDO_MS
        usadas < ECONOMIA -> PARADO_MS
        else -> null
    }
}
