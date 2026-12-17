package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v103: o portão no sinal de luz (dois sinais a até 200 m de casa), no lugar das perguntas da ré e do D. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V103Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun soPertoDeCasa() {
        assertTrue(GateFlash.near(true, 150f, 5_000L))
        assertTrue(GateFlash.near(true, 200f, 5_000L))
        // longe: travado como o botão (os sinais seguem abrindo o Jarvis)
        assertFalse(GateFlash.near(true, 230f, 5_000L))
        // sem posição, posição velha ou a opção desligada: nada
        assertFalse(GateFlash.near(true, null, null))
        assertFalse(GateFlash.near(true, 50f, 10 * 60_000L))
        assertFalse(GateFlash.near(false, 50f, 5_000L))
    }

    @Test
    fun osDoisSinaisContam() {
        // dois sinais curtos, o segundo começando logo depois do primeiro apagar: conta uma vez
        val d = DoubleFlash()
        var t = 0L
        fun feed(v: Int, ms: Long): Boolean { t += ms; return d.feed(v, t) }
        assertFalse(feed(0, 0))
        assertFalse(feed(1, 120))
        assertFalse(feed(0, 360))
        assertFalse(feed(1, 480))
        assertTrue(feed(0, 360))
        // um sinal só (piscar para alguém na esquina) não conta
        val um = DoubleFlash()
        assertFalse(um.feed(0, 0))
        assertFalse(um.feed(1, 100))
        assertFalse(um.feed(0, 500))
        assertFalse(um.feed(0, 5_000))
    }

    @Test
    fun asPerguntasDaReEDoDSaemUmaVez() {
        val cfg = Config(app)
        assertTrue(cfg.gateFlash)
        assertTrue(cfg.gateAskReverse)
        assertTrue(cfg.gateAskDrive)
        cfg.migrateGateFlash()
        assertFalse(cfg.gateAskReverse)
        assertFalse(cfg.gateAskDrive)
        // religou em Configurações: a migração não desliga de novo
        cfg.gateAskReverse = true
        cfg.migrateGateFlash()
        assertTrue(cfg.gateAskReverse)
    }
}
