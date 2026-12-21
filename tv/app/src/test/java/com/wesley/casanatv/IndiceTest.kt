package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v6: a lista local dos eventos e as regras dos avisos. */
class IndiceTest {
    private fun novo(): File = File.createTempFile("indice", ".txt").also { it.delete() }

    @Test
    fun guardaLeDeNovoEApagaOsVelhos() {
        val f = novo()
        val i = Indice(f)
        i.adicionar(Indice.Item(1000, 300, listOf("pessoa"), "Pessoa\tno portão", "Ficou\nparada"))
        i.adicionar(Indice.Item(2000, 500, listOf("entrega", "pessoa"), "Entregador", "Deixou uma caixa"))
        i.adicionar(Indice.Item(3000, 400, listOf("byd"), "BYD King chegou", ""))
        val de = Indice(f)
        assertEquals(3, de.quantos())
        assertEquals(1200L, de.total())
        assertEquals("Pessoa no portão", de.todos()[0].titulo)
        assertEquals(listOf("entrega", "pessoa"), de.todos()[1].etiquetas)
        assertEquals(listOf(2000L, 3000L), de.entre(1500, 3000).map { it.id })

        // velhos por data
        assertEquals(listOf(1000L), de.paraApagar(1500, 10_000, 5_000))
        // e por espaço: passa de 800 -> apaga os mais velhos até 500
        assertEquals(listOf(1000L, 2000L), de.paraApagar(0, 800, 500))
        de.remover(listOf(1000L))
        assertEquals(2, Indice(f).quantos())
        de.manterSo(setOf(3000L))
        assertEquals(listOf(3000L), Indice(f).todos().map { it.id })
        f.delete()
    }

    @Test
    fun avisos() {
        val padrao = emptyMap<String, Boolean>()
        assertTrue(Regras.deveAvisar(listOf("pessoa"), padrao, 14))
        assertTrue(Regras.deveAvisar(listOf("entrega", "pessoa"), padrao, 14))
        assertTrue(Regras.deveAvisar(listOf("carro"), padrao, 3))
        assertFalse(Regras.deveAvisar(listOf("byd"), padrao, 14))
        assertFalse(Regras.deveAvisar(listOf("animal"), padrao, 14))
        assertTrue(Regras.deveAvisar(listOf("animal"), mapOf("animal" to true), 14))
        assertFalse(Regras.deveAvisar(listOf("pessoa"), mapOf("pessoa" to false), 14))
        // só de madrugada (22h às 6h)
        val madrugada = mapOf("madrugada" to true)
        assertFalse(Regras.deveAvisar(listOf("pessoa"), madrugada, 14))
        assertTrue(Regras.deveAvisar(listOf("pessoa"), madrugada, 23))
        assertTrue(Regras.deveAvisar(listOf("pessoa"), madrugada, 5))
        assertFalse(Regras.deveAvisar(listOf("pessoa"), madrugada, 6))
    }
}
