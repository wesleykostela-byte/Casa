package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v14: a conta das consultas à Tuya e o ritmo da leitura do portão. */
class CotaTest {
    @Test fun contaPorMes() {
        var g = ""
        repeat(3) { g = Cota.somar(g, "2026-12") }
        assertEquals("2026-12|3", g)
        assertEquals(3, Cota.usadas(g, "2026-12"))
        // virou o mês: recomeça do zero
        assertEquals(0, Cota.usadas(g, "2027-01"))
        assertEquals("2027-01|1", Cota.somar(g, "2027-01"))
    }

    @Test fun guardadoEstragadoValeZero() {
        assertEquals(0, Cota.usadas("", "2026-12"))
        assertEquals(0, Cota.usadas("2026-12", "2026-12"))
        assertEquals(0, Cota.usadas("2026-12|abc", "2026-12"))
        assertEquals("2026-12|1", Cota.somar("lixo", "2026-12"))
    }

    @Test fun ritmoDaLeitura() {
        assertEquals(15_000L, Cota.intervalo(0L, 0))
        assertEquals(15_000L, Cota.intervalo(179_000L, 100))
        assertEquals(600_000L, Cota.intervalo(180_000L, 100))
        assertEquals(60_000L, Cota.intervalo(10_000L, Cota.ECONOMIA))
        assertNull(Cota.intervalo(200_000L, Cota.ECONOMIA))
    }

    /** O dia inteiro com a tela aberta e 40 vezes alguém mexendo no controle: o mês cabe com folga no plano grátis. */
    @Test fun oMesCabeNoPlanoGratis() {
        val dia = 24 * 3_600_000L
        val mexidas = (0 until 40).map { it * dia / 40 }
        var usadas = 0
        repeat(31) {
            var ultima = -dia
            var t = 0L
            while (t < dia) {
                val tecla = mexidas.last { it <= t }
                val cada = Cota.intervalo(t - tecla, usadas)
                if (cada != null && t - ultima >= cada - 1_000L) {
                    usadas++
                    ultima = t
                }
                t += 15_000L
            }
        }
        assertTrue("usou $usadas", usadas < Cota.LIMITE)
        // e o jeito antigo (a cada 15 s, sempre) passava do limite em menos de 5 dias
        assertTrue(5 * dia / 15_000L > Cota.LIMITE)
    }
}
