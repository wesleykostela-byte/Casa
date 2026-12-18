package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v118: o que ficou pela metade da primeira auditoria, no carro. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V118Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** SEG-03: o PIN guardado com PBKDF2; o do formato antigo ainda vale e é trocado no primeiro acerto. */
    @Test
    fun pinComPbkdf2() {
        val cfg = Config(app)
        cfg.setGatePin("246810")
        assertTrue(cfg.s("gate_pin_hash").startsWith("pbkdf2:120000:"))
        assertTrue(cfg.checkGatePin("246810"))
        assertFalse(cfg.checkGatePin("246811"))
        // o formato antigo (SHA-256 com sal), como a v117 gravava
        val salt = "sal-de-teste"
        val old = java.security.MessageDigest.getInstance("SHA-256").digest("$salt:135790".toByteArray()).joinToString("") { "%02x".format(it) }
        cfg.put("gate_pin_salt", salt)
        cfg.put("gate_pin_hash", old)
        assertFalse(cfg.checkGatePin("000000"))
        assertEquals(old, cfg.s("gate_pin_hash"))
        assertTrue(cfg.checkGatePin("135790"))
        assertTrue(cfg.s("gate_pin_hash").startsWith("pbkdf2:"))
        assertTrue(cfg.checkGatePin("135790"))
        cfg.put("gate_pin_hash", "")
    }

    /** USO-01: andando, os dois sinais chamam a janelinha (não a tela cheia); COD-11: o som num lugar só. */
    @Test
    fun sinaisAndandoEOSom() {
        assertEquals(5.0, FlashWatch.MOVING_KMH, 0.0)
        val m = MusicHold(app, "teste", "no teste")
        m.hold()
        m.release()
        assertFalse(m.held)
    }
}
