package com.wesley.carhome

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v116 (segunda auditoria): o portão pelo sinal de luz, a ré que segura as janelas e a importação com PIN. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V116Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** USO2-01: passando a 30 km/h pela rua de casa (a casa a 10 m da rua), com o GPS a cada segundo. */
    @Test
    fun passarEmFrenteDeCasaNaoEChegar() {
        val t0 = 1_000_000L
        val pts = (0..40).map { i -> (t0 + i * 1_000L) to Math.hypot(-200.0 + i * 8.33, 10.0).toFloat() }
        // antes de passar: chegando
        val before = pts.take(16)
        assertTrue(HomeWatch.approachingIn(before, before.last().first))
        // depois de passar: em nenhuma posição continua "chegando" (antes continuava em todo o raio de 200 m)
        for (k in 26..40) {
            val l = pts.take(k + 1)
            assertFalse("posição $k", HomeWatch.approachingIn(l, l.last().first))
        }
    }

    @Test
    fun portaoPeloSinalNaHoraCerta() {
        // chegando devagar, ainda longe do portão: vale
        assertNull(GateFlash.context(25.0, "D", 150f, approaching = true, stillAtHome = false))
        // "chegando" bem na frente do portão a 25 km/h é passar em frente de casa
        assertEquals("passando em frente de casa a 25 km/h", GateFlash.context(25.0, "D", 40f, approaching = true, stillAtHome = false))
        // chegando bem na frente, devagar: vale
        assertNull(GateFlash.context(12.0, "D", 40f, approaching = true, stillAtHome = false))
        // parado esperando o portão, ou saindo de casa há pouco: vale
        assertNull(GateFlash.context(0.0, "D", 30f, approaching = false, stillAtHome = true))
        assertNull(GateFlash.context(25.0, "D", 180f, approaching = false, stillAtHome = true))
        // de ré, mesmo sem a velocidade: vale
        assertNull(GateFlash.context(null, "R", 20f, approaching = false, stillAtHome = false))
        // passando em frente sem ter parado em casa: não vale (o "ligado há 5 minutos" saiu)
        assertNotNull(GateFlash.context(20.0, "D", 50f, approaching = false, stillAtHome = false))
        // sem a velocidade, em D: não vale
        assertEquals("sem a velocidade do carro", GateFlash.context(null, "D", 30f, approaching = true, stillAtHome = true))
    }

    /** USO2-02: um comando do portão por outro caminho há menos de 30 s conta como portão andando. */
    @Test
    fun outroParLogoDepoisDeUmComando() {
        assertFalse(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = 5_000L))
        assertTrue(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = 40_000L))
        assertTrue(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = null))
        // o relógio voltou (o comando "no futuro"): não trava para sempre
        assertTrue(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = -60_000L))
    }

    @Test
    fun paradoEmCasa() {
        assertTrue(HomeWatch.stillNow("P", null))
        assertTrue(HomeWatch.stillNow("D", 2.0))
        assertFalse(HomeWatch.stillNow("D", 12.0))
        assertFalse(HomeWatch.stillNow(null, null))
    }

    /** USO2-04: a ré lida segura as janelas até outra marcha ser lida (antes, a leitura passando de 3 s as soltava). */
    @Test
    fun reSeguraAteOutraMarcha() {
        CarLink.full = null
        CarLink.quick = null
        CarLink.live = CarState(JSONObject().put("ok", true).put("marcha", "R"))
        val at = CarLink.live!!.gotAt
        assertTrue(CarNow.reversing(at + 10_000L))
        assertFalse(CarNow.reversing(at + 3 * 60_000L))
        // uma leitura sem a marcha não solta a ré; uma com outra marcha, sim (o relógio do teste só anda com o sleep)
        android.os.SystemClock.sleep(1_000L)
        CarLink.quick = CarState(JSONObject().put("ok", true).put("velocidade", 3))
        assertTrue(CarNow.reversing(at + 10_000L))
        android.os.SystemClock.sleep(1_000L)
        CarLink.quick = CarState(JSONObject().put("ok", true).put("marcha", "D"))
        assertFalse(CarNow.reversing(CarLink.quick!!.gotAt + 1_000L))
        CarLink.live = null
        CarLink.quick = null
    }

    /** SEG2-01: a importação por arquivo também respeita o PIN (antes só o texto colado). */
    @Test
    fun arquivoComPinNaoMudaACasa() {
        val cfg = Config(app)
        cfg.setHome(1.5, 2.5)
        cfg.homeRadius = 300
        cfg.setGatePin("4321")
        val n = cfg.importText("casa_coordenadas=1.6, 2.6\nportao_raio=900\nmodelo=claude-haiku-5-5")
        assertEquals(1, n)
        assertEquals(listOf("casa_coordenadas", "portao_raio"), cfg.gateAreaSkipped.toList())
        assertEquals("1.500000, 2.500000", cfg.homeText)
        assertEquals(300, cfg.homeRadius)
        // outra Config (outra tela) nasce protegida também
        assertEquals(0, Config(app).importText("portao_raio=800"))
        assertEquals(300, Config(app).homeRadius)
        // a tela confirmou o PIN: muda
        cfg.gatePinOk = true
        cfg.importText("portao_raio=500")
        assertEquals(500, cfg.homeRadius)
        cfg.put("gate_pin_hash", "")
        cfg.clearHome()
    }
}
