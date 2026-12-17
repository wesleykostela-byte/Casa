package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/**
 * v93, pelo relato do Wesley em 15/12: saindo de casa, o Jarvis perguntou "quer que eu feche o portão?", o bom dia
 * começou por cima e só deu para responder com o sinal de luz alta. A saída de casa agora é armada em casa e começa a
 * 200 m, com o portão para trás.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V93Test {
    private fun passo(armed: Boolean, d: Float?, radius: Int = 100) = SaidaDeCasa.passo(armed, d, radius)

    @Test
    fun saidaDeCasaComecaA200m() {
        assertEquals(200f, SaidaDeCasa.AFTER_HOME_M)
        // sem posição: espera
        assertEquals(SaidaDeCasa.Passo.ESPERA, passo(false, null))
        assertEquals(SaidaDeCasa.Passo.ESPERA, passo(true, null))
        // ligou em casa (até 300 m, ou o raio do portão se for maior): arma
        assertEquals(SaidaDeCasa.Passo.ARMA, passo(false, 20f))
        assertEquals(SaidaDeCasa.Passo.ARMA, passo(false, 280f))
        assertEquals(SaidaDeCasa.Passo.ARMA, passo(false, 450f, radius = 500))
        // ligou longe de casa: não é saída de casa
        assertEquals(SaidaDeCasa.Passo.LONGE, passo(false, 500f))
        // armada: espera enquanto o carro está perto de casa (a ré, o portão) e começa a 200 m
        assertEquals(SaidaDeCasa.Passo.ESPERA, passo(true, 0f))
        assertEquals(SaidaDeCasa.Passo.ESPERA, passo(true, 80f))
        assertEquals(SaidaDeCasa.Passo.ESPERA, passo(true, 199f))
        assertEquals(SaidaDeCasa.Passo.COMECA, passo(true, 200f))
        assertEquals(SaidaDeCasa.Passo.COMECA, passo(true, 1_500f))
    }

    /** A manhã de 15/12 com a v93: liga na garagem, ré, portão, D, e o bom dia só depois dos 200 m. */
    @Test
    fun manhaDe15DeDezembro() {
        var armed = false
        val seen = mutableListOf<SaidaDeCasa.Passo>()
        for (d in listOf(5f, 5f, 12f, 40f, 90f, 150f, 230f)) {
            val p = passo(armed, d)
            if (p == SaidaDeCasa.Passo.ARMA) armed = true
            seen += p
        }
        assertEquals(SaidaDeCasa.Passo.ARMA, seen.first())
        assertEquals("nada perto de casa", 5, seen.subList(1, 6).count { it == SaidaDeCasa.Passo.ESPERA })
        assertEquals(SaidaDeCasa.Passo.COMECA, seen.last())
    }
}
