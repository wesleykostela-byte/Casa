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

/**
 * v112 (auditoria COD-14): os testes da trava do portão juntos, por assunto (antes espalhados por arquivos de versão).
 * A decisão caso a caso ([Portao.gateDecision]) e o liberar de longe com PIN ([Portao.unlockRemoteGate]).
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class PortaoTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** Casa de mentira (coordenadas fictícias, como nos outros testes). */
    private val home = 1.5 to 2.5
    private fun fix(lat: Double, lon: Double, accuracy: Float = 8f) = CarLocation.Fix(lat, lon, accuracy, 2_000L, "gps")

    @Test
    fun portaoSoComACasaSalvaEPerto() {
        // sem a casa salva: travado (antes ficava liberado de qualquer distância)
        Portao.gateDecision(close = false, home = null, fix = fix(1.5, 2.5), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.startsWith("Não abri o portão: a casa não está salva"))
            assertTrue(it.warn)
        }
        // sem a casa salva, mas liberado de longe com o PIN: vale, e gasta um comando de longe
        Portao.gateDecision(close = false, home = null, fix = null, radius = 150, left = 2).let {
            assertTrue(it.allowed)
            assertTrue(it.remote)
        }
        // em casa, com GPS bom: vale, sem gastar comando de longe
        Portao.gateDecision(close = false, home = home, fix = fix(1.5002, 2.5), radius = 150, left = 0).let {
            assertTrue(it.log, it.allowed)
            assertFalse(it.remote)
            assertTrue(it.log, it.log.startsWith("distância de casa: 22 m (limite 150 m"))
        }
        // em casa e liberado de longe: vale pela distância (o comando de longe fica guardado)
        Portao.gateDecision(close = false, home = home, fix = fix(1.5002, 2.5), radius = 150, left = 1).let {
            assertTrue(it.allowed)
            assertFalse(it.remote)
        }
        // longe (uns 1,1 km): não vale
        Portao.gateDecision(close = true, home = home, fix = fix(1.51, 2.5), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.startsWith("Não fechei o portão: você está a "))
            assertTrue(it.log, it.log.endsWith(": não aciono"))
        }
        // longe, mas liberado de longe: vale
        Portao.gateDecision(close = true, home = home, fix = fix(1.51, 2.5), radius = 150, left = 1, until = " até 10:00").let {
            assertTrue(it.allowed)
            assertTrue(it.remote)
            assertEquals("longe de casa, mas liberado de longe: fechar (1 comando(s) até 10:00)", it.log)
        }
        // sem GPS: travado, a não ser liberado de longe
        Portao.gateDecision(close = false, home = home, fix = null, radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.contains("sem sinal de GPS"))
        }
        assertTrue(Portao.gateDecision(close = false, home = home, fix = null, radius = 150, left = 1).allowed)
        // posição imprecisa (rede de celular): não vale, mesmo com o centro dela em casa
        Portao.gateDecision(close = false, home = home, fix = fix(1.5, 2.5, accuracy = 400f), radius = 150, left = 0).let {
            assertFalse(it.allowed)
            assertTrue(it.say!!, it.say!!.contains("imprecisa"))
            assertTrue(it.log, it.log.endsWith(": posição imprecisa, não aciono"))
        }
        // na borda do raio: vale até o limite, não depois
        assertTrue(Portao.gateDecision(close = false, home = home, fix = fix(1.5013, 2.5), radius = 150, left = 0).allowed)
        assertFalse(Portao.gateDecision(close = false, home = home, fix = fix(1.5014, 2.5), radius = 150, left = 0).allowed)
    }

    @Test
    fun liberarDeLongeComPin() {
        val cfg = Config(app)
        assertTrue(Portao.unlockRemoteGate(cfg, "1234").startsWith("Cadastre um PIN"))
        cfg.setGatePin("4321")
        assertEquals(0, Portao.remoteLeft(cfg))
        assertEquals("PIN errado.", Portao.unlockRemoteGate(cfg, "0000"))
        assertTrue(Portao.unlockRemoteGate(cfg, "4321").startsWith("Portão liberado de longe até"))
        assertEquals(Portao.REMOTE_COMMANDS, Portao.remoteLeft(cfg))
        // três erros seguidos bloqueiam por 5 minutos (mesmo com o PIN certo depois)
        cfg.gateRemoteUntil = 0L
        repeat(2) { Portao.unlockRemoteGate(cfg, "0000") }
        assertTrue(Portao.unlockRemoteGate(cfg, "0000").contains("bloqueado por 5 minutos"))
        assertTrue(Portao.unlockRemoteGate(cfg, "4321").startsWith("O liberar de longe está bloqueado"))
        assertFalse(cfg.gatePinLockUntil <= System.currentTimeMillis())
    }
}
