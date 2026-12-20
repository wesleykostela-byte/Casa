package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/** v123: a câmera só pelo ExoPlayer, que tenta de novo e reconecta sozinho. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V123Test {
    /** Sem imagem ainda: tenta mais uma vez e desiste; com a imagem já vindo: reconecta até 3 vezes. */
    @Test
    fun tentaDeNovoEReconecta() {
        val c = CameraJanela
        assertEquals(CameraJanela.Next.RETRY, c.next(false, 1, 0))
        assertEquals(CameraJanela.Next.GIVE_UP, c.next(false, CameraJanela.MAX_TRIES, 0))
        assertEquals(CameraJanela.Next.RECONNECT, c.next(true, 1, 0))
        assertEquals(CameraJanela.Next.RECONNECT, c.next(true, 2, CameraJanela.MAX_RECONNECTS - 1))
        assertEquals(CameraJanela.Next.LOST, c.next(true, 2, CameraJanela.MAX_RECONNECTS))
    }
}
