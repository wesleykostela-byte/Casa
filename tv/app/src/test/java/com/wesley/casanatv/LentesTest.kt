package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v12: as duas lentes na TV de 1920x1080, sem esticar e sem cobrir a barra de baixo. */
class LentesTest {
    private val l = 1920f
    private val a = 1080f
    private val rodape = 236f
    private fun arranjo(m: Lentes.Modo, p: Float = 640f / 720f) = Lentes.arranjo(m, p, l, a, 64f, 132f, rodape)

    /** A proporção do pedaço do vídeo que o quadro mostra tem que ser a do retângulo na tela (tolerância de 3%). */
    private fun semEsticar(q: Lentes.Quadro, p: Float) {
        val certa = p / (q.v1 - q.v0)
        assertEquals("esticado", 1.0, (q.l / q.a / certa).toDouble(), 0.03)
        assertTrue("fora da tela", q.x >= 0f && q.y >= 0f && q.x + q.l <= l + 1 && q.y + q.a <= a + 1)
    }

    @Test
    fun aGaragemGrandeEARuaNaJanelinha() {
        val (grande, pequena) = arranjo(Lentes.Modo.GARAGEM)
        assertEquals(1920.0, grande.l.toDouble(), 0.1)
        assertEquals(1080.0, grande.a.toDouble(), 0.1)
        assertEquals(0.0, grande.v0.toDouble(), 0.001)
        assertTrue(grande.v1 <= 0.5f && grande.v1 > 0.49f)
        assertFalse(grande.janelinha)
        assertTrue(pequena.janelinha && pequena.v0 >= 0.5f && pequena.v1 == 1f)
        // acima da barra
        assertTrue(pequena.y + pequena.a <= a - rodape + 1)
        for (q in listOf(grande, pequena)) semEsticar(q, 640f / 720f)
    }

    @Test
    fun aRuaGrandeTrocaAsLentes() {
        val (grande, pequena) = arranjo(Lentes.Modo.RUA)
        assertTrue(grande.v0 >= 0.5f && pequena.v1 <= 0.5f)
        for (q in listOf(grande, pequena)) semEsticar(q, 640f / 720f)
    }

    @Test
    fun asDuasLadoALado() {
        val (e, d) = arranjo(Lentes.Modo.LADO)
        assertEquals(e.l.toDouble(), d.l.toDouble(), 0.1)
        assertTrue("uma em cima da outra", e.x + e.l < d.x)
        assertTrue(e.y >= 132f && e.y + e.a <= a - rodape + 1)
        // no meio da tela
        assertEquals(e.x.toDouble(), (l - d.x - d.l).toDouble(), 1.0)
        for (q in listOf(e, d)) semEsticar(q, 640f / 720f)
    }

    @Test
    fun umaLenteSoApareceInteira() {
        for (p in listOf(16f / 9f, 4f / 3f, 2.4f)) {
            val q = arranjo(Lentes.Modo.GARAGEM, p).single()
            assertEquals(0f, q.v0)
            assertEquals(1f, q.v1)
            semEsticar(q, p)
        }
        assertTrue(Lentes.duas(2304f / 2592f))
        assertFalse(Lentes.duas(16f / 9f))
        assertFalse(Lentes.duas(0f))
        assertEquals(emptyList<Lentes.Quadro>(), Lentes.arranjo(Lentes.Modo.GARAGEM, 0.9f, 0f, 0f, 0f, 0f, 0f))
    }

    @Test
    fun asSetasDaoAVolta() {
        assertEquals(Lentes.Modo.RUA, Lentes.Modo.GARAGEM.outro(1))
        assertEquals(Lentes.Modo.GARAGEM, Lentes.Modo.LADO.outro(1))
        assertEquals(Lentes.Modo.LADO, Lentes.Modo.GARAGEM.outro(-1))
        assertEquals(Lentes.Modo.GARAGEM, Lentes.Modo.de(""))
        for (m in Lentes.Modo.values()) assertEquals(m, Lentes.Modo.de(m.chave))
    }
}
