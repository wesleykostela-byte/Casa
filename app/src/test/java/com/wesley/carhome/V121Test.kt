package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v121 (pedido do Wesley em 19/12): os dois sinais de luz prontos logo que o sistema liga. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V121Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** Sem posição guardada, ou com a marca de que o carro andou, não lê o carro à toa e não libera nada. */
    @Test
    fun posicaoGuardadaSoComHodometro() {
        Config(app).savedFix = ""
        assertNull(CarLocation.stillHereNow(app, timeoutMs = 500))
        // guardada, mas sem o carro para ler o hodômetro (no teste não há ajudante): não confia
        Config(app).savedFix = CarLocation.formatSaved(CarLocation.Saved(1.5, 2.5, 5f, System.currentTimeMillis(), 1000))
        assertNull(CarLocation.stillHereNow(app, timeoutMs = 500))
    }
}
