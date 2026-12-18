package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/** v114: os jeitos de pedir um recado para o Jarvis do trabalho. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V114Test {
    @Test
    fun recadoParaOJarvisDoTrabalho() {
        // como já era
        assertEquals("Eu chego às 8.", Brain.workMessage("manda pro Jarvis que eu chego às 8."))
        assertEquals("Eu chego às 8.", Brain.workMessage("manda pro Jarvis dizendo que eu chego às 8."))
        assertEquals("Eu chego às 8.", Brain.workMessage("Jarvis, manda pro Jarvis do trabalho que eu chego às 8."))
        // v114: "meu Jarvis", "da empresa", "do serviço", e o infinitivo
        assertEquals("Eu chego às 8.", Brain.workMessage("manda uma mensagem para o meu Jarvis da empresa que eu chego às 8."))
        assertEquals("Eu chego às 8.", Brain.workMessage("Jarvis, mandar mensagem pro meu Jarvis do serviço dizendo que eu chego às 8."))
        assertEquals("A obra da rua nova terminou?", Brain.workMessage("pergunta pro meu Jarvis da empresa se a obra da rua nova terminou"))
        // pedido sem o recado: o app pergunta o que mandar
        assertEquals("", Brain.workMessage("manda uma mensagem para o meu Jarvis da empresa"))
        // o que não é para o Jarvis do trabalho
        assertNull(Brain.workMessage("Jarvis, abre o portão"))
        assertNull(Brain.workMessage("manda mensagem pra Maria"))
    }
}
