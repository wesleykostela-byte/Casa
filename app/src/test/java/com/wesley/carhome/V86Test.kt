package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 86 (registro de 14/12, 10h23, na volta para casa): "para casa" vai para a casa salva, o consumo não pula no
 * começo da viagem, o CamSam não volta para a câmera da BYD, o motor vira um resumo e o registro não pula de hora.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V86Test {

    /** "casa" e jeitos de dizer ir para casa são a casa salva; outros lugares com "casa" no nome não são. */
    @Test
    fun destinoCasa() {
        for (t in listOf("casa", "Casa", "minha casa", "para casa", "pra casa", "me leva pra casa", "voltar para casa", "home")) {
            assertTrue(t, Brain.isHome(t))
        }
        for (t in listOf("casa da minha mãe", "Casa Bahia", "casa do João", "shopping", "trabalho", "")) {
            assertFalse(t, Brain.isHome(t))
        }
    }

    /** As telas de câmera da BYD não são "a tela de antes" do CamSam. */
    @Test
    fun cameraNaoEhTelaDeAntes() {
        assertTrue(AutoApp.transientScreen("com.byd.avc"))
        assertTrue(AutoApp.transientScreen("com.byd.cameramanager"))
        assertFalse(AutoApp.transientScreen("com.waze"))
        assertFalse(AutoApp.transientScreen("com.wesley.carhome"))
        assertFalse(AutoApp.transientScreen("com.spotify.music"))
    }

    /** O liga e desliga do motor vira um resumo a cada 10 minutos (nada antes disso). */
    @Test
    fun motorEmResumo() {
        EngineLog.forget()
        var t = 1_000_000L
        assertNull(EngineLog.summary(false, t))
        // 10 ciclos de 1 minuto: 30 s ligado, 30 s desligado
        var text: String? = null
        repeat(10) {
            t += 30_000L
            text = EngineLog.summary(true, t) ?: text
            t += 30_000L
            text = EngineLog.summary(false, t) ?: text
        }
        assertNotNull(text)
        assertTrue(text!!, text!!.contains("ligou 10 vez(es)"))
        assertTrue(text!!, text!!.contains("ligado 50% do tempo"))
        // motor parado o tempo todo: sem linha
        var quiet: String? = null
        repeat(25) {
            t += 30_000L
            quiet = EngineLog.summary(false, t) ?: quiet
        }
        assertNull(quiet)
        EngineLog.forget()
    }

    /** A linha do motor só sai quando o modo muda (o liga e desliga vai para o resumo). */
    @Test
    fun motorSoNaMudancaDeModo() {
        fun reading(rpm: Int, mode: Int = 3) = CarState(org.json.JSONObject().put("modo_energia", mode).put("motor_rpm", rpm))
        EngineLog.forget()
        assertNotNull(EngineLog.line(reading(0), full = false))
        assertNull(EngineLog.line(reading(1500), full = false))
        assertNull(EngineLog.line(reading(0), full = false))
        assertNotNull(EngineLog.line(reading(0, mode = 1), full = false))
        EngineLog.forget()
    }

    /** O registro diz em que fuso estão as horas dele. */
    @Test
    fun fusoDoRegistro() {
        assertTrue(Registro.zoneName(), Registro.zoneName().startsWith("UTC"))
    }
}
