package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v15: os avisos do portão: esquecido aberto e aberto de madrugada. */
class RegraPortaoTest {
    private val min = 60_000L
    private val t0 = 1_798_000_000_000L
    private val aj = RegraPortao.Ajuste()

    /** Passa o tempo de minuto em minuto com o portão aberto e devolve em que minuto cada aviso saiu. */
    private fun abertoPor(r: RegraPortao, minutos: Int, hora: Int = 15, a: RegraPortao.Ajuste = aj, de: Int = 0): List<Pair<Int, RegraPortao.Aviso>> =
        (de..minutos).flatMap { m -> r.passo(t0 + m * min, true, hora, a).map { m to it } }

    @Test
    fun avisaComDezMinutosDepoisMeiaHoraDepoisDeHoraEmHora() {
        val r = RegraPortao()
        assertEquals(emptyList<RegraPortao.Aviso>(), r.passo(t0 - min, false, 15, aj))
        val a = abertoPor(r, 200)
        assertEquals(listOf(10, 40, 100, 160), a.map { it.first })
        assertEquals(RegraPortao.Aviso.Esquecido(10), a[0].second)
        assertEquals(RegraPortao.Aviso.Esquecido(100), a[2].second)
        // fechou: um aviso só, com o tempo que ficou aberto; e a conta recomeça
        assertEquals(listOf(RegraPortao.Aviso.Fechou(201)), r.passo(t0 + 201 * min, false, 18, aj))
        assertEquals(0L, r.abertoDesde)
        assertEquals(emptyList<RegraPortao.Aviso>(), r.passo(t0 + 202 * min, false, 18, aj))
    }

    @Test
    fun abriuEFechouLogoNaoIncomoda() {
        val r = RegraPortao()
        r.passo(t0 - min, false, 15, aj)
        assertEquals(0, abertoPor(r, 9).size)
        assertEquals(emptyList<RegraPortao.Aviso>(), r.passo(t0 + 9 * min, false, 15, aj))
    }

    @Test
    fun vouDeixarAbertoCalaAteFechar() {
        val r = RegraPortao()
        r.passo(t0 - min, false, 15, aj)
        assertEquals(1, abertoPor(r, 12).size)
        r.calar()
        assertTrue(r.quieto)
        assertEquals(0, abertoPor(r, 600, de = 13).size)
        r.passo(t0 + 601 * min, false, 15, aj)
        assertFalse(r.quieto)
        // calar com ele fechado não vale para a próxima vez
        r.calar()
        assertFalse(r.quieto)
    }

    @Test
    fun deMadrugadaAvisaNaHoraQueAbre() {
        val r = RegraPortao()
        r.passo(t0 - min, false, 2, aj)
        assertEquals(listOf(RegraPortao.Aviso.Abriu), r.passo(t0, true, 2, aj))
        // uma vez só; o de esquecido continua valendo
        assertEquals(listOf(10), abertoPor(r, 20, hora = 2, de = 1).map { it.first })
        // de dia, ou desligado nos Ajustes, não
        val d = RegraPortao().apply { passo(t0 - min, false, 14, aj) }
        assertEquals(emptyList<RegraPortao.Aviso>(), d.passo(t0, true, 14, aj))
        val sem = RegraPortao().apply { passo(t0 - min, false, 2, aj) }
        assertEquals(emptyList<RegraPortao.Aviso>(), sem.passo(t0, true, 2, aj.copy(madrugada = false)))
        // o app começou com ele já aberto: não sei quando abriu, não alarma
        assertEquals(emptyList<RegraPortao.Aviso>(), RegraPortao().passo(t0, true, 2, aj))
    }

    @Test
    fun aJanelaDaMadrugada() {
        assertEquals(listOf(0, 1, 2, 3, 4, 23), (0..23).filter { aj.naJanela(it) })
        assertEquals(listOf(1, 2, 3), (0..23).filter { aj.copy(de = 1, ate = 4).naJanela(it) })
        assertEquals(24, (0..23).count { aj.copy(de = 6, ate = 6).naJanela(it) })
    }

    @Test
    fun oTempoNaoRecomecaComOApp() {
        val r = RegraPortao()
        r.passo(t0 - min, false, 15, aj)
        abertoPor(r, 7)
        val depois = RegraPortao(r.guardar())
        assertEquals(t0, depois.abertoDesde)
        assertEquals(listOf(10), abertoPor(depois, 15, de = 8).map { it.first })
        // o app parou com ele fechado e voltou com ele aberto, de madrugada: abriu nesse meio tempo
        val f = RegraPortao().apply { passo(t0, false, 1, aj) }
        assertEquals(listOf(RegraPortao.Aviso.Abriu), RegraPortao(f.guardar()).passo(t0 + 5 * min, true, 1, aj))
        for (lixo in listOf("", "x", "1|2", "a|b|c|d|e")) assertEquals(0L, RegraPortao(lixo).abertoDesde)
    }

    @Test
    fun semLeituraNadaMudaEORelogioPodeVoltar() {
        val r = RegraPortao()
        r.passo(t0 - min, false, 15, aj)
        r.passo(t0, true, 15, aj)
        assertEquals(emptyList<RegraPortao.Aviso>(), r.passo(t0 + 50 * min, null, 15, aj))
        assertEquals(t0, r.abertoDesde)
        r.passo(t0 - 60 * min, true, 15, aj)
        assertEquals(t0 - 60 * min, r.abertoDesde)
    }

    @Test
    fun asEscolhasDoSite() {
        assertEquals(RegraPortao.Ajuste(), RegraPortao.Ajuste.ler(null))
        assertEquals(RegraPortao.Ajuste(), RegraPortao.Ajuste.ler("null"))
        assertEquals(
            RegraPortao.Ajuste(false, 30, true, 22, 6),
            RegraPortao.Ajuste.ler("""{"esquecido":false,"minutos":30,"de":22,"ate":6}"""),
        )
        assertEquals(2, RegraPortao.Ajuste.ler("""{"minutos":0}""").minutos)
        assertEquals("10 min", RegraPortao.tempo(10))
        assertEquals("1 h", RegraPortao.tempo(60))
        assertEquals("1 h 40 min", RegraPortao.tempo(100))
    }
}
