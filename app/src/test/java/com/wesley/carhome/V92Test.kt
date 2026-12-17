package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * v92, pelo teste do Wesley em 15/12: o carro preto (o fantasma da v90) sumiu, mas o carro verde da v91 apareceu uma vez
 * só, rápido e fora da hora do painel. O 6 da central também é carro na faixa verde, e o 1 é carro sem faixa. E o
 * "fechar" + pausa + "portão" de 14/12, 19h45, que fechava a janelinha no meio.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V92Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun canvas() = Canvas(Bitmap.createBitmap(812, 409, Bitmap.Config.ARGB_8888))
    private val r = RectF(0f, 0f, 812f, 409f)

    /** Os números da central: 1, 3, 4, 5 e 6 são carro à frente; 2 é nenhum (as constantes da própria central). */
    @Test
    fun numerosDoCarroDaFrente() {
        assertEquals(setOf(1, 3, 4, 5, 6), (0..9).filter { Cena(accLead = it).lead != null }.toSet())
        assertNull("2 = NODISPLAY_FRONTCAR_DISTANCE", Cena(accLead = 2).lead)
        assertNull(Cena(accLead = null).lead)
        // o 6 e o 5 ficam no mesmo lugar e na mesma cor (o painel mostra os dois iguais)
        assertEquals(Cena.LEAD_AFTER_M.getValue(5), Cena.LEAD_AFTER_M.getValue(6), 0.0)
        assertEquals(CenaArt.BAND.getValue(5), CenaArt.BAND.getValue(6))
        // o 1 é sem faixa
        assertNull(CenaArt.BAND[1])
        // mais perto que na v91: verde a 8 m depois das barras (era 20), laranja a 4 (era 9), vermelho a 1,5 (era 3)
        assertTrue(Cena.LEAD_AFTER_M.getValue(5) <= 8.0)
        assertTrue(Cena.LEAD_AFTER_M.getValue(3) < Cena.LEAD_AFTER_M.getValue(4))
        assertTrue(Cena.LEAD_AFTER_M.getValue(4) < Cena.LEAD_AFTER_M.getValue(5))
    }

    /** Um 2 no meio de uma sequência de 6 (a leitura a cada meio segundo) não apaga o carro; dois seguidos apagam. */
    @Test
    fun carroDaFrenteSeguraUmInstante() {
        val art = CenaArt(TelaArt(app))
        val c = canvas()
        art.draw(c, r, Cena(speed = 0.0, accLead = 6), 1_000L, moving = true)
        assertEquals(6, art.shownLead)
        assertEquals(0L, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, accLead = 2), 1_500L, moving = true)
        assertEquals("ainda na tela meio segundo depois", 6, art.shownLead)
        assertEquals("um quadro quando acabar o tempo", 100L, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, accLead = 6), 2_000L, moving = true)
        assertEquals(6, art.shownLead)
        art.draw(c, r, Cena(speed = 0.0, accLead = 2), 2_500L, moving = true)
        art.draw(c, r, Cena(speed = 0.0, accLead = 2), 3_000L, moving = true)
        assertNull("sumiu depois de 0,6 s sem carro", art.shownLead)
        assertEquals(0L, art.nextFrameMs)
        // sem faixa (1): o carro aparece do mesmo jeito
        art.draw(c, r, Cena(speed = 0.0, accLead = 1), 4_000L, moving = true)
        assertEquals(1, art.shownLead)
    }

    /** O carro da frente na faixa verde ficou maior que na v91 (lá ficava com uns 38 px de largura com o ACC). */
    @Test
    fun carroDaFrenteMaior() {
        assertTrue(CenaArt.LEAD_SCALE > 1f)
        // a largura na tela no lugar do verde, com as barras do ACC: a mesma conta do desenho
        val laneBottom = minOf(812f * 0.42f, 409f * 0.69f)
        val s0 = laneBottom / CenaArt.LANE_M.toFloat()
        val carScale = laneBottom * 0.75f / (CenaArt.CAR_WIDTH_M.toFloat() * s0)
        fun width(d: Double) = CenaArt.LEAD_WIDTH_M.toFloat() * s0 * (CenaArt.D0 / (CenaArt.D0 + d)).toFloat() * carScale
        val barsTo = 7.0 + 3 * CenaArt.BAR_STEP_M + CenaArt.BAR_M
        val v91 = width(barsTo + 20.0)
        val v92 = width(barsTo + Cena.LEAD_AFTER_M.getValue(5)) * CenaArt.LEAD_SCALE
        assertTrue("v91 $v91 px, v92 $v92 px", v92 > v91 * 1.6f)
    }

    /** "fechar" sozinho espera o resto; as outras despedidas encerram na hora. */
    @Test
    fun fecharSozinhoEsperaOResto() {
        assertTrue(OverlayService.goodbye("fechar"))
        assertTrue(OverlayService.bareClose("fechar"))
        assertTrue(OverlayService.bareClose("Jarvis, fecha."))
        assertFalse("encerra na hora", OverlayService.bareClose("pode fechar"))
        assertFalse("encerra na hora", OverlayService.bareClose("fecha a janelinha"))
        assertFalse(OverlayService.bareClose("tchau"))
        assertFalse("é um pedido, não despedida", OverlayService.goodbye("fechar portão"))

        val joined = OverlayService.joinAfterClose("fechar", "portão")
        assertEquals("fechar portão", joined)
        assertFalse(OverlayService.goodbye(joined))
        assertEquals("fecha o portão", OverlayService.joinAfterClose("fecha.", " o portão "))
        // "fechar" e depois uma despedida de verdade: a janelinha fecha (o serviço olha o pedaço novo sozinho)
        assertTrue(OverlayService.goodbye("tchau"))
    }
}
