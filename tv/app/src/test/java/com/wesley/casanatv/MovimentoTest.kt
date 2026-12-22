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

    /** v9: a câmera de duas lentes: 128x144, a lente de baixo (linhas 72 a 143) gira e mostra outra cena. */
    @Test
    fun aLenteQueGirouNaoPrendeOMovimento() {
        val alt = Movimento.alturaPara(640f / 720f)
        assertEquals(144, alt)
        val m = Movimento(altura = alt)
        fun dupla(virada: Int, extra: (ByteArray) -> Unit = {}): ByteArray {
            val q = ByteArray(w * alt) { i ->
                val x = i % w
                val y = i / w
                val v = if (y < 72) 60 + x / 2 + y else 70 + ((x * 3 + virada * 47) % 120)
                (v + rnd.nextInt(7) - 3).coerceIn(0, 255).toByte()
            }
            extra(q)
            return q
        }
        repeat(40) { assertFalse(m.analisar(dupla(0)).movimento) }
        // a lente gira em umas 5 imagens e para em outro lugar
        var viu = false
        for (v in 1..5) if (m.analisar(dupla(v), emEvento = viu).movimento) viu = true
        assertTrue(viu)
        // parada na cena nova: diferente do fundo, mas nada se mexendo agora
        repeat(6) { i ->
            val r = m.analisar(dupla(5), emEvento = true)
            if (i > 0) assertEquals("quadro $i", 0, r.agora)
            assertTrue(r.blocos > 20)
        }
        // o movimento termina: a cena nova vira o fundo e não dispara de novo
        m.assentar()
        repeat(60) { assertFalse("quadro $it", m.analisar(dupla(5)).movimento) }
        // e uma pessoa na lente de baixo continua sendo vista, com movimento "agora"
        var pessoas = 0
        for (passo in 0 until 10) {
            val r = m.analisar(dupla(5) { q -> for (y in 90 until 130) for (x in 10 + passo * 5 until 20 + passo * 5) q[y * w + x] = 5 })
            if (r.movimento && r.agora > 0) pessoas++
        }
        assertTrue("viu $pessoas vezes", pessoas >= 6)
    }

    @Test
    fun quemEstaNoEventoNaoViraMascara() {
        val m = aquecido()
        // 2 minutos de alguém mexendo no mesmo lugar, dentro de um evento
        repeat(400) { i -> m.analisar(quadro { retangulo(it, 40, 30, 16, 24, if (i % 2 == 0) 240 else 20) }, emEvento = true) }
        m.assentar()
        repeat(20) { m.analisar(quadro()) }
        var viu = 0
        repeat(6) { i -> if (m.analisar(quadro { retangulo(it, 40, 30, 16, 24, if (i % 2 == 0) 240 else 20) }).movimento) viu++ }
        assertTrue("viu $viu vezes", viu >= 3)
    }

    @Test
    fun aNotaPrefereAFotoParadaComAlguem() {
        // com alguém e quase nada mudando (nítida) ganha de "a imagem toda mudando" (a lente girando, borrada)
        val nitida = Movimento.Resultado(true, 120, 0.4f, false, 6)
        val girando = Movimento.Resultado(true, 140, 0.5f, false, 130)
        assertTrue(nitida.nota > girando.nota)
    }

    @Test
    fun aAlturaSegueACamera() {
        assertEquals(72, Movimento.alturaPara(16f / 9f))
        assertEquals(144, Movimento.alturaPara(8f / 9f))
        assertEquals(128, Movimento.alturaPara(1f))
        assertEquals(72, Movimento.alturaPara(0f))
    }

    @Test
    fun fotosEspalhadasQuandoDaTempo() {
        val c = (0..12).map { it * 800L to (if (it == 4 || it == 5) 50 else 10 + it) }
        val e = Movimento.escolherEspalhadas(c)
        assertEquals(3, e.size)
        assertTrue(e.zipWithNext().all { (a, b) -> c[b].first - c[a].first >= 2500L })
        assertTrue(4 in e)
        // um movimento curto: as fotos ficam mais juntas, mas não faltam
        assertEquals(3, Movimento.escolherEspalhadas((0..3).map { it * 1000L to it }).size)
    }

    @Test
    fun movimentoLongoTemFotosDoComecoAoFim() {
        // 12 s de fotos a cada 0,8 s (o portão abrindo) e depois a cada 2,5 s até 60 s; o carro sai perto dos 25 s
        val tempos = (0..15).map { it * 800L } + (1..19).map { 12_000L + it * 2_500L }
        val c = tempos.map { t -> t to (if (t in 24_000L..28_000L) 90 else if (t < 12_000L) 40 else 10) }
        val e = Movimento.escolherLongo(c)
        assertEquals(5, e.size)
        assertEquals(0, e.first())
        assertEquals(c.size - 1, e.last())
        assertTrue(e.any { c[it].first in 24_000L..28_000L })
        assertTrue(e.zipWithNext().all { (a, b) -> c[b].first - c[a].first >= 1_500L })
        assertEquals(listOf(0, 1), Movimento.escolherLongo(listOf(0L to 1, 20_000L to 2)))
        assertEquals(emptyList<Int>(), Movimento.escolherLongo(emptyList()))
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
