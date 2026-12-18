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

/** v117 (segunda auditoria): os problemas baixos. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V117Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** USO2-05: depois de "Quer que eu feche?", "pode fechar" é resposta (vai para o Claude), não despedida. */
    @Test
    fun podeFecharDepoisDeUmaPergunta() {
        assertFalse(Conversa.goodbye("pode fechar", askedBack = true))
        assertFalse(Conversa.goodbye("fecha", askedBack = true))
        assertFalse(Conversa.goodbye("deixa", askedBack = true))
        assertTrue(Conversa.goodbye("tchau", askedBack = true))
        assertTrue(Conversa.goodbye("valeu, Jarvis", askedBack = true))
        assertTrue(Conversa.goodbye("é só isso", askedBack = true))
        // sem pergunta no ar, como antes
        assertTrue(Conversa.goodbye("pode fechar", askedBack = false))
    }

    /** COD2-01: a tela segue a mesma trava da voz (sem casa salva, travado e com o Liberar de longe). */
    @Test
    fun linhaDaTravaNaTela() {
        val home = 1.5 to 2.5
        fun fix(lat: Double, acc: Float = 8f) = CarLocation.Fix(lat, 2.5, acc, 2_000L, "gps")
        assertEquals(true, Portao.screenLine(null, fix(1.5), 150).second)
        assertTrue(Portao.screenLine(null, fix(1.5), 150).first.startsWith("Sem a casa salva"))
        assertEquals(true, Portao.screenLine(home, null, 150).second)
        assertEquals(false, Portao.screenLine(home, fix(1.5), 150).second)
        assertEquals(true, Portao.screenLine(home, fix(1.52), 150).second)   // uns 2 km
        assertEquals(true, Portao.screenLine(home, fix(1.5, acc = 400f), 150).second)
        assertEquals(CarLocation.GATE_ACCURACY_M, Portao.MAX_GATE_ACCURACY_M)
    }

    /** SEG2-03: o bloqueio cresce, não zera e não encurta com o relógio do carro. */
    @Test
    fun bloqueioDoPinCresce() {
        assertEquals(0L, Portao.pinLockFor(1))
        assertEquals(0L, Portao.pinLockFor(2))
        assertEquals(5 * 60_000L, Portao.pinLockFor(3))
        assertEquals(15 * 60_000L, Portao.pinLockFor(6))
        assertEquals(60 * 60_000L, Portao.pinLockFor(9))
        assertEquals(24 * 60 * 60_000L, Portao.pinLockFor(12))
        assertEquals(24 * 60 * 60_000L, Portao.pinLockFor(30))
        // a central reiniciou (o relógio voltou): o tempo desligada não conta
        assertEquals(300_000L, Portao.lockLeft(300_000L, at = 1_000_000L, nowMono = 50_000L))
        assertEquals(200_000L, Portao.lockLeft(300_000L, at = 1_000_000L, nowMono = 1_100_000L))
        assertEquals(0L, Portao.lockLeft(300_000L, at = 1_000_000L, nowMono = 2_000_000L))
        assertEquals("5 minutos", Portao.waitText(5 * 60_000L))
        assertEquals("1 minuto", Portao.waitText(20_000L))
        assertEquals("24 horas", Portao.waitText(24 * 60 * 60_000L))

        val cfg = Config(app)
        cfg.setGatePin("135790")
        val t0 = 10_000_000L
        assertEquals("PIN errado.", Portao.checkPin(cfg, "000000", "teste", t0).say)
        Portao.checkPin(cfg, "000000", "teste", t0)
        assertTrue(Portao.checkPin(cfg, "000000", "teste", t0).say!!.contains("bloqueado por 5 minutos"))
        assertTrue(cfg.securityNote.contains("errado 3 vezes"))
        // bloqueado: nem o certo passa
        assertFalse(Portao.checkPin(cfg, "135790", "teste", t0 + 60_000L).ok)
        // passou o bloqueio: mais 3 erros bloqueiam por 15 minutos (a conta não zerou)
        val t1 = t0 + 6 * 60_000L
        repeat(2) { Portao.checkPin(cfg, "000000", "teste", t1) }
        assertTrue(Portao.checkPin(cfg, "000000", "teste", t1).say!!.contains("15 minutos"))
        // depois, o certo libera e zera a conta
        val t2 = t1 + 16 * 60_000L
        assertTrue(Portao.checkPin(cfg, "135790", "teste", t2).ok)
        assertEquals(0, cfg.gatePinFails)
        cfg.put("gate_pin_hash", "")
    }

    /** SEG2-05: com PIN, os números que recebem mensagens só mudam com ele; sem PIN, mudam e o celular é avisado. */
    @Test
    fun numerosProtegidos() {
        val cfg = Config(app)
        cfg.jarvisNumber = "5500900000001"
        cfg.setGatePin("135790")
        cfg.importText("jarvis_numero=5500900000002\nregistro_whatsapp=5500900000003")
        assertEquals("5500900000001", cfg.jarvisNumber)
        assertTrue("jarvis_numero" in cfg.gateAreaSkipped)
        cfg.put("gate_pin_hash", "")
        cfg.importText("jarvis_numero=5500900000002")
        assertEquals("5500900000002", cfg.jarvisNumber)
        assertTrue(cfg.gateAreaChangedText.contains("o número do Jarvis do trabalho"))
    }

    /** CEL2-06: a distância de casa que vai para a nuvem é arredondada. */
    @Test
    fun distanciaDeCasaArredondada() {
        assertEquals(0, Celular.roundHomeM(60))
        assertEquals(200, Celular.roundHomeM(101))
        assertEquals(1_000, Celular.roundHomeM(950))
        assertEquals(1_000, Celular.roundHomeM(1_400))
        assertEquals(2_000, Celular.roundHomeM(1_600))
    }

    /** EST2-01 e COD2-04: o ar espera o pior caso; a voz que não confere espera cada vez mais. */
    @Test
    fun esperas() {
        assertEquals(30_000, CarLink.defaultTimeout("ar temp 22"))
        assertEquals(20_000, CarLink.defaultTimeout("janelas 0 fechar"))
        assertEquals(2 * 60_000L, VozBaixar.waitAfter(0))
        assertEquals(2 * 60_000L, VozBaixar.waitAfter(1))
        assertEquals(30 * 60_000L, VozBaixar.waitAfter(2))
        assertEquals(6 * 60 * 60_000L, VozBaixar.waitAfter(3))
        assertEquals(6 * 60 * 60_000L, VozBaixar.waitAfter(9))
    }

    /** SEG2-03/04: o aviso de segurança fica guardado para ir ao celular. */
    @Test
    fun avisoDeSeguranca() {
        val cfg = Config(app)
        cfg.noteSecurity("teste de aviso", send = false)
        assertEquals("teste de aviso", cfg.securityNote)
        assertTrue(cfg.securityNoteAt > 0L)
        val e = Celular.build(app, emptyList(), null, light = false)
        assertEquals("teste de aviso", e.seguranca)
    }
}
