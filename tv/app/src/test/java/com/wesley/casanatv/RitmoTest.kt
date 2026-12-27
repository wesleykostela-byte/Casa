package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v18: o vídeo do vigia em dia com a câmera: quanto acelerar para cada atraso, e quando não resta senão reabrir. */
class RitmoTest {
    @Test
    fun emDiaNaoMexe() {
        assertEquals(1f, Ritmo.velocidade(0, 1f), 0f)
        assertEquals(1f, Ritmo.velocidade(800, 1f), 0f)
        assertEquals(1f, Ritmo.velocidade(1_199, 2f), 0f)
    }

    @Test
    fun entreOsDoisLimitesFicaComoEsta() {
        assertEquals(1f, Ritmo.velocidade(1_400, 1f), 0f)
        assertEquals(1.5f, Ritmo.velocidade(1_400, 1.5f), 0f)
    }

    @Test
    fun aceleraMaisQuantoMaiorOAtrasoAteOTeto() {
        assertEquals(1.2f, Ritmo.velocidade(1_600, 1f), 0.001f)
        assertEquals(2f, Ritmo.velocidade(4_000, 1f), 0.001f)
        assertEquals(3f, Ritmo.velocidade(7_000, 1f), 0.001f)
        assertEquals(3f, Ritmo.velocidade(25 * 60_000L, 1f), 0.001f)
        var antes = 1f
        for (ms in 1_600L..9_000L step 100L) {
            val v = Ritmo.velocidade(ms, 1f)
            assertTrue("não pode diminuir com o atraso maior ($ms ms)", v >= antes)
            antes = v
        }
    }

    /** A câmera 10% adiantada, 5 minutos: o atraso fica preso perto de 1,5 s em vez de passar de 30 s. */
    @Test
    fun aCameraAdiantadaNaoAcumulaAtraso() {
        var atraso = 500.0
        var v = 1f
        var pior = 0.0
        var trocas = 0
        val passo = 300.0
        for (i in 0 until 1_000) {
            val nova = Ritmo.velocidade(atraso.toLong(), v)
            if (nova != v) trocas++
            v = nova
            // em cada passo chegam 330 ms de vídeo e saem 300 ms vezes a velocidade
            atraso = (atraso + passo * 1.10 - passo * v).coerceAtLeast(0.0)
            pior = maxOf(pior, atraso)
        }
        assertTrue("o atraso chegou a $pior ms", pior < 2_000.0)
        assertTrue("trocou de velocidade $trocas vezes em 5 min", trocas < 200)
    }

    /** O que aconteceu em 27/12/2026: 25 minutos na fila. Gasta tudo acelerando, sem reabrir? Não: aí reabre. E 90 s? Acelera. */
    @Test
    fun reabrirSoComoUltimoRecurso() {
        assertFalse(Ritmo.reabrir(30_000, emMovimento = false))
        assertFalse(Ritmo.reabrir(90_000, emMovimento = false))
        assertTrue(Ritmo.reabrir(25 * 60_000L, emMovimento = false))
        assertFalse(Ritmo.reabrir(5 * 60_000L, emMovimento = true))
        assertTrue(Ritmo.reabrir(9 * 60_000L, emMovimento = true))
        // 90 s na fila, a 3 vezes a velocidade, com a câmera em dia: em menos de um minuto está em dia de novo, sem perder nada
        var atraso = 90_000.0
        var v = 1f
        var passos = 0
        while (atraso > Ritmo.EM_DIA_MS && passos < 1_000) {
            v = Ritmo.velocidade(atraso.toLong(), v)
            atraso += 300.0 - 300.0 * v
            passos++
        }
        assertTrue("levou ${passos * 0.3} s", passos * 0.3 < 60.0)
    }
}
