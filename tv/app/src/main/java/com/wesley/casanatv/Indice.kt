package com.wesley.casanatv

import java.io.File
import java.util.TreeMap

/**
 * v6: a lista dos eventos guardados no Firebase, também no Fire Stick (sem as fotos): para o Claude responder as perguntas
 * e fazer o resumo sem baixar tudo de novo, e para saber quanto espaço as fotos ocupam (o plano grátis tem 1 GB).
 * Uma linha por evento: id, bytes, etiquetas, título e descrição, separados por tabulação.
 */
class Indice(private val arquivo: File) {
    class Item(val id: Long, val bytes: Long, val etiquetas: List<String>, val titulo: String, val descricao: String)

    private val itens = TreeMap<Long, Item>()

    init {
        try {
            if (arquivo.exists()) arquivo.forEachLine { l -> ler(l)?.let { itens[it.id] = it } }
        } catch (e: Exception) { }
    }

    @Synchronized
    fun adicionar(i: Item) {
        itens[i.id] = i
        try {
            arquivo.appendText(linha(i) + "\n")
        } catch (e: Exception) { }
    }

    @Synchronized fun todos(): List<Item> = itens.values.toList()

    @Synchronized fun quantos(): Int = itens.size

    @Synchronized fun total(): Long = itens.values.sumOf { it.bytes }

    /** Os eventos entre [de] e [ate] (inclusive), do mais velho para o mais novo. */
    @Synchronized fun entre(de: Long, ate: Long): List<Item> = itens.subMap(de, true, ate, true).values.toList()

    /**
     * O que apagar: tudo de antes de [antesDe] e, se ainda passar de [limiteBytes], os mais velhos até ficar em
     * [alvoBytes].
     */
    @Synchronized
    fun paraApagar(antesDe: Long, limiteBytes: Long, alvoBytes: Long): List<Long> {
        val fora = itens.keys.filter { it < antesDe }.toMutableList()
        var resta = total() - fora.sumOf { itens[it]?.bytes ?: 0L }
        if (resta > limiteBytes) {
            for ((k, v) in itens) {
                if (resta <= alvoBytes) break
                if (k < antesDe) continue
                fora += k
                resta -= v.bytes
            }
        }
        return fora
    }

    @Synchronized
    fun remover(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        ids.forEach { itens.remove(it) }
        regravar()
    }

    /** Tira os que não existem mais no Firebase (apagados pelo site). */
    @Synchronized
    fun manterSo(ids: Set<Long>) {
        val fora = itens.keys.filter { it !in ids }
        if (fora.isNotEmpty()) remover(fora)
    }

    private fun regravar() {
        try {
            val tmp = File(arquivo.path + ".tmp")
            tmp.writeText(itens.values.joinToString("") { linha(it) + "\n" })
            if (!tmp.renameTo(arquivo)) {
                arquivo.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) { }
    }

    companion object {
        private fun limpo(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

        fun linha(i: Item): String =
            listOf(i.id.toString(), i.bytes.toString(), i.etiquetas.joinToString(","), limpo(i.titulo), limpo(i.descricao)).joinToString("\t")

        fun ler(l: String): Item? {
            val p = l.split('\t')
            if (p.size < 5) return null
            val id = p[0].toLongOrNull() ?: return null
            return Item(id, p[1].toLongOrNull() ?: 0L, p[2].split(',').filter { it.isNotBlank() }, p[3], p[4])
        }
    }
}

/** v6: as regras dos avisos no celular (sem Android, para testar). */
object Regras {
    /** O que vem ligado antes de o Wesley mexer nos Ajustes do site (igual à tela aprovada). */
    val AVISOS_PADRAO = mapOf("pessoa" to true, "entrega" to true, "carro" to true, "animal" to false, "madrugada" to false)

    /**
     * Avisa no celular? [etiquetas] do Claude, [prefs] dos Ajustes do site e a [hora] do dia (0 a 23). "madrugada" ligado
     * = só das 22h às 6h. O BYD e a moto da casa sozinhos não avisam.
     */
    fun deveAvisar(etiquetas: Collection<String>, prefs: Map<String, Boolean>, hora: Int): Boolean {
        fun p(k: String) = prefs[k] ?: AVISOS_PADRAO[k] ?: false
        if (p("madrugada") && hora in 6..21) return false
        return ("entrega" in etiquetas && p("entrega")) ||
            ("pessoa" in etiquetas && p("pessoa")) ||
            ("carro" in etiquetas && p("carro")) ||
            ("animal" in etiquetas && p("animal"))
    }

    /** v15: o título do aviso quando um veículo da casa sai de madrugada; null = nenhum saiu. */
    fun saida(saiu: Collection<String>, certeza: String): String? {
        val byd = "byd" in saiu
        val moto = "moto_casa" in saiu
        val talvez = certeza == "baixa"
        return when {
            byd && moto -> if (talvez) "O BYD e a moto podem ter saído" else "O BYD e a moto saíram da garagem"
            byd -> if (talvez) "O BYD King pode ter saído" else "O BYD King saiu da garagem"
            moto -> if (talvez) "A moto pode ter saído" else "A moto saiu da garagem"
            else -> null
        }
    }

    /**
     * v11: vale uma segunda olhada com o Sonnet? Quando o Haiku disse que as fotos não deixam claro o que houve, ou quando há
     * gente, carro ou moto de fora de madrugada (das 22h às 6h). O BYD e a moto da casa sozinhos não pedem.
     */
    fun duvida(certeza: String, relevante: Boolean, etiquetas: Collection<String>, hora: Int): Boolean =
        certeza == "baixa" || (hora !in 6..21 && relevante && etiquetas.any { it == "pessoa" || it == "carro" || it == "moto" })

    /** v11: os últimos 7 dias inteiros de movimentos ("12,30,25"), com o de ontem no fim. */
    fun guardarDia(historico: String, movimentos: Int): String =
        (historico.split(',').filter { it.isNotBlank() } + movimentos.toString()).takeLast(7).joinToString(",")

    /** v11: a média de movimentos por dia; null = ainda não houve um dia inteiro. */
    fun ritmo(historico: String): Double? {
        val n = historico.split(',').mapNotNull { it.trim().toIntOrNull() }
        return if (n.isEmpty()) null else n.average()
    }
}
