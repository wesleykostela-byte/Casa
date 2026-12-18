package com.wesley.jarviscelular

import android.app.Application
import android.app.NotificationManager
import com.wesley.nuvem.EstadoCarro
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config as RoboConfig

/** v118: o que ficou pela metade da primeira auditoria, no celular. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [34], application = Application::class)
class V118Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** CEL-01: o que não veio não conta como travado ou fechado. */
    @Test
    fun semLeituraNaoEFechado() {
        val now = System.currentTimeMillis()
        val e = EstadoCarro(em = now, ligado = true, janelas = listOf(0, null, 0, 0), travas = listOf(0, 0, null, 0))
        assertEquals("Fechadas as lidas; sem leitura: a do passageiro", Formato.janelas(e)?.texto)
        assertEquals(Formato.Tom.NEUTRO, Formato.janelas(e)?.tom)
        assertEquals("Travadas as lidas; sem leitura: a traseira esquerda", Formato.travas(e)?.texto)
        // tudo lido: como antes
        val tudo = e.copy(janelas = listOf(0, 0, 0, 0), travas = listOf(0, 0, 0, 0))
        assertEquals("Janelas fechadas", Formato.janelas(tudo)?.texto)
        assertEquals("Portas travadas", Formato.travas(tudo)?.texto)
    }

    /** CEL-09: o mesmo aviso não toca de novo na olhada seguinte. */
    @Test
    fun avisoNaoRepete() {
        val now = System.currentTimeMillis()
        val e = EstadoCarro(em = now - 60_000L, ligado = false, desligadoEm = now - 60_000L, janelas = listOf(30, 0, 0, 0))
        Avisos.notify(app, e, now)
        val nm = app.getSystemService(NotificationManager::class.java)
        val n1 = shadowOf(nm).allNotifications.size
        assertTrue(n1 >= 1)
        Avisos.notify(app, e, now + 20_000L)
        assertEquals(n1, shadowOf(nm).allNotifications.size)
    }
}
