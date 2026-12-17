package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 80 (registro de 13/12): a janelinha perguntou "qual você quer?" e fechou sem ouvir (com o modo live
 * desligado); e, sem GPS num estacionamento coberto, o Jarvis não sabia nem a cidade.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V80Test {
    @Test
    fun respostaComPerguntaVoltaAOuvir() {
        assertTrue(Brain.asksBack("Achei três: Shopping Estação, Pantanal e Goiabeiras. Qual você quer?"))
        assertTrue(Brain.asksBack("Qual você quer? "))
        assertTrue(Brain.asksBack("Quer que eu abra a rota?\""))
        assertTrue(Brain.asksBack("Qual deles (o primeiro ou o segundo?)"))
        assertFalse(Brain.asksBack("Pronto, rota aberta no Waze."))
        assertFalse(Brain.asksBack("Você quer saber? Está a 3 km."))
        assertFalse(Brain.asksBack(""))
    }

    @Test
    fun semGpsUsaAUltimaPosicaoConhecida() {
        Brain.reload(RuntimeEnvironment.getApplication())
        // um lugar de mentira, de 40 minutos atrás
        val before = CarLocation.Here(1.5, 2.5, "Cidade de Teste", "Estado de Teste", null) to System.currentTimeMillis() - 40 * 60_000L
        val p = Brain.systemPrompt(null, before)
        assertTrue(p.live, p.live.contains("Sem sinal de GPS agora"))
        assertTrue(p.live, p.live.contains("40 minutos atrás, era em Cidade de Teste, Estado de Teste"))
        assertTrue(p.live, p.live.contains("procure primeiro nessa cidade"))
        assertFalse(p.live.contains("A localização do carro não está disponível"))
        // a parte fixa não muda (o cache continua valendo)
        assertTrue(p.fixed == Brain.systemPrompt(null).fixed)
        // sem nenhuma posição, como antes
        assertTrue(Brain.systemPrompt(null, null).live.contains("A localização do carro não está disponível"))
    }
}
