package com.wesley.carhome

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v131: depois de abrir o app de radar ao começar a andar, o Jarvis não "volta" para a tela da BYD de inicialização
 * automática (registro de 29/12: 15 vezes desde 21/12, sem ninguém ter aberto essa tela) nem para o descanso de tela.
 */
class V131Test {
    @Test
    fun naoVoltaParaATelaDeInicializacaoAutomatica() {
        assertTrue(AutoApp.transientScreen("com.byd.appstartmanagement"))
        assertTrue(AutoApp.transientScreen(InicioAutomatico.BYD_PKG))
        assertTrue(AutoApp.transientScreen("com.byd.screensaver"))
    }

    @Test
    fun continuaVoltandoParaOsAppsDeVerdade() {
        // os que apareceram no registro como "a tela de antes" e estavam certos
        for (p in listOf("com.waze", "com.brave.browser", "com.android.launcher3", "com.wesley.carhome", "com.spotify.music", "br.com.rory.electro"))
            assertFalse(p, AutoApp.transientScreen(p))
        // outras telas da BYD continuam valendo (só as duas ficam de fora, além das de câmera)
        assertFalse(AutoApp.transientScreen("com.byd.airconditioning"))
        assertFalse(AutoApp.transientScreen("com.byd.vrassistant"))
    }

    @Test
    fun asDeCameraContinuamDeFora() {
        assertTrue(AutoApp.transientScreen("com.byd.avc"))
        assertTrue(AutoApp.transientScreen("com.byd.cameramanager"))
    }
}
