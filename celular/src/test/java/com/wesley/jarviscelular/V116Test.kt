package com.wesley.jarviscelular

import android.app.Application
import com.wesley.nuvem.EstadoCarro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/**
 * v116 (segunda auditoria, CEL2-01): com o relógio da central fora, o acerto das horas muda alguns milissegundos a cada
 * estado; as chaves dos avisos não podem mudar junto (o "ficou aberto" tocava de novo a noite toda).
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [34], application = Application::class)
class V116Test {
    @Test
    fun avisosNaoRepetemComORelogioDaCentralFora() {
        val now = System.currentTimeMillis()
        // a central uma hora atrasada; o carro desligou há 30 minutos com uma janela aberta, e a casa do portão mudou antes
        val offRaw = now - 3_600_000L - 1_800_000L
        val mudouRaw = offRaw - 60_000L
        fun estado(emRaw: Long, desvio: Long) = EstadoCarro(
            em = emRaw, ligado = false, desligadoEm = offRaw, janelas = listOf(30, 0, 0, 0),
            servidorEm = emRaw + desvio, portaoMudouEm = mudouRaw, portaoMudou = "a casa",
        ).corrigido()
        val a = estado(offRaw + 600_000L, 3_600_123L)
        val b = estado(offRaw + 1_200_000L, 3_600_456L)
        assertEquals(3_600_123L, a.acertoMs)
        val k1 = Avisos.check(a, now, emptySet()).map { it.key }
        assertTrue(k1.toString(), k1.any { it.startsWith("aberto-") })
        assertTrue(k1.toString(), k1.any { it.startsWith("portao-") })
        // o estado seguinte, com o acerto um pouco diferente: nada de novo para avisar
        assertTrue(Avisos.check(b, now, k1.toSet()).isEmpty())
        // corrigir de novo não soma outra vez
        assertEquals(a, a.corrigido())
    }
}
