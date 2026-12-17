package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 84 (13/12, 22h): as atualizações das 20h18 e das 22h12 foram instaladas com o carro andando, e a chave da
 * inicialização automática da BYD ficou ligada: a conferência de cada minuto só tentava nos 10 minutos seguintes.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V84Test {
    @Test
    fun conferenciaTentaAteOCarroParar() {
        // nos primeiros 25 s quem tenta é a própria atualização
        assertFalse(InicioAutomatico.checkAllowed(10_000L))
        assertTrue(InicioAutomatico.checkAllowed(30_000L))
        // antes da v84, depois de 10 minutos não tentava mais
        assertTrue(InicioAutomatico.checkAllowed(11 * 60_000L))
        assertTrue(InicioAutomatico.checkAllowed(5 * 60 * 60_000L))
    }
}
