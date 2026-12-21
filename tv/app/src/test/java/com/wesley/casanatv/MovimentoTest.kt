package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** v6: o detector de movimento com imagens sintéticas (uma cena com ruído, uma "pessoa" andando, luz, relógio). */
class MovimentoTest {
    private val w = 128
    private val h = 72
    private val rnd = Random(7)

    /** Uma cena fixa com textura, mais ruído de câmera. */
    private val cena = ByteArray(w * h) { i -> (60 + (i % w) / 2 + (i / w)).toByte() }

    private fun quadro(ruido: Int = 3, brilho: Int = 0, desenhar: (ByteArray) -> Unit = {}): ByteArray {
        val q = ByteArray(w * h) { i ->
            val v = (cena[i].toInt() and 0xFF) + brilho + rnd.nextInt(ruido * 2 + 1) - ruido
            v.coerceIn(0, 255).toByte()
        }
        desenhar(q)
        return q
    }

    private fun retangulo(q: ByteArray, x0: Int, y0: Int, lw: Int, lh: Int, cor: Int) {
        for (y in y0 until minOf(h, y0 + lh)) for (x in x0 until minOf(w, x0 + lw)) q[y * w + x] = cor.toByte()
    }

    private fun aquecido(): Movimento {
        val m = Movimento()
        repeat(40) { assertFalse(m.analisar(quadro()).movimento) }
        return m
    }

    @Test
    fun cenaParadaComRuidoNaoEMovimento() {
        val m = aquecido()
        repeat(300) { assertFalse("quadro $it", m.analisar(quadro(ruido = 6)).movimento) }
    }

    @Test
    fun pessoaAndandoEMovimento() {
        val m = aquecido()
        var viu = 0
        for (passo in 0 until 12) {
            val r = m.analisar(quadro { retangulo(it, 20 + passo * 6, 30, 10, 26, 230) })
            if (r.movimento) viu++
        }
        assertTrue("viu $viu vezes", viu >= 8)
    }

    @Test
    fun umaImagemSoNaoBasta() {
        val m = aquecido()
        assertFalse(m.analisar(quadro { retangulo(it, 40, 30, 16, 20, 250) }).movimento)
        assertFalse(m.analisar(quadro()).movimento)
    }

    @Test
    fun mudancaDeLuzNaoEMovimento() {
        val m = aquecido()
        val r = m.analisar(quadro(brilho = 70))
        assertTrue(r.luz)
        assertFalse(r.movimento)
        // depois de se ajustar à luz nova, volta a ficar quieto
        var movimentos = 0
        repeat(40) { if (m.analisar(quadro(brilho = 70)).movimento) movimentos++ }
        assertEquals(0, movimentos)
    }

    @Test
    fun relogioDaCameraNaFaixaDeCimaNaoConta() {
        val m = aquecido()
        repeat(200) { i ->
            val r = m.analisar(quadro { retangulo(it, 4 + (i % 3) * 10, 1, 30, 5, if (i % 2 == 0) 255 else 0) })
            assertFalse("quadro $i", r.movimento)
        }
    }

    @Test
    fun algoPiscandoSempreFicaMascarado() {
        val m = aquecido()
        var depois = 0
        repeat(600) { i ->
            val r = m.analisar(quadro { retangulo(it, 100, 50, 16, 16, if (i % 2 == 0) 250 else 10) })
            if (i > 300 && r.movimento) depois++
        }
        assertEquals(0, depois)
        // e uma pessoa em outro lugar continua sendo vista
        var viu = 0
        for (passo in 0 until 8) {
            if (m.analisar(quadro { q ->
                    retangulo(q, 100, 50, 16, 16, if (passo % 2 == 0) 250 else 10)
                    retangulo(q, 10 + passo * 5, 25, 10, 24, 235)
                }).movimento
            ) viu++
        }
        assertTrue("viu $viu vezes", viu >= 4)
    }

    @Test
    fun quemParaViraFundo() {
        val m = aquecido()
        var ultimos = 0
        repeat(240) { i ->
            val r = m.analisar(quadro { retangulo(it, 50, 30, 14, 24, 240) })
            if (i >= 200 && r.movimento) ultimos++
        }
        assertEquals(0, ultimos)
    }

    @Test
    fun escolheAPrimeiraEAsDeNotaMaisAlta() {
        val c = listOf(0L to 2, 700L to 5, 1400L to 9, 2100L to 8, 2800L to 3, 3500L to 7)
        assertEquals(listOf(0, 2, 5), Movimento.escolherFotos(c))
        assertEquals(listOf(0), Movimento.escolherFotos(listOf(0L to 1)))
        assertEquals(emptyList<Int>(), Movimento.escolherFotos(emptyList()))
        // perto demais da primeira não entra
        assertEquals(listOf(0, 3), Movimento.escolherFotos(listOf(0L to 1, 300L to 9, 600L to 9, 1500L to 2)))
    }

    @Test
    fun cinzaReduzPelaMetade() {
        val rgba = ByteArray(4 * 4 * 4) { i -> if (i % 4 == 3) -1 else 200.toByte() }
        val saida = ByteArray(4)
        Movimento.cinzaMetade(rgba, 4, 4, saida)
        for (b in saida) assertEquals(200, b.toInt() and 0xFF)
    }
}
