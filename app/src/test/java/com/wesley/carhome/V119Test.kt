package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v119 (pedido do Wesley em 18/12): o portão é só pelos dois sinais de luz a até 200 m de casa, sem pergunta de abrir. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V119Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** A única regra de lugar: até 200 m de casa, com posição boa de até 2 minutos. */
    @Test
    fun doisSinaisAteDuzentosMetros() {
        assertTrue(GateFlash.near(true, 20f, 1_000L))
        assertTrue(GateFlash.near(true, 199f, 60_000L))
        assertFalse(GateFlash.near(true, 250f, 1_000L))
        assertFalse(GateFlash.near(true, 50f, 3 * 60_000L))   // posição velha
        assertFalse(GateFlash.near(false, 50f, 1_000L))       // desligado em Configurações
    }

    /** As perguntas de abrir por voz saem uma vez; religadas em Configurações, continuam ligadas. */
    @Test
    fun perguntasDeAbrirSaemUmaVez() {
        val cfg = Config(app)
        assertTrue(cfg.gateFlash)
        assertTrue(cfg.gateAskOnArrival)
        cfg.migrateGateFlash()
        assertFalse(cfg.gateAskOnArrival)
        assertFalse(cfg.gateAskReverse)
        assertTrue(cfg.gateWarnOnLeave)   // o aviso de portão aberto ao sair continua
        cfg.gateAskOnArrival = true
        cfg.migrateGateFlash()
        assertTrue(cfg.gateAskOnArrival)
    }
}
