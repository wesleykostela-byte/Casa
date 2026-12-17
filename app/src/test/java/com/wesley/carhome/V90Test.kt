package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import com.wesley.carhome.fakecar.FakeCar
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * v90, a aba Estrada na opção B (escolhida pelo Wesley em 14/12): a visão do carro com o ACC, a faixa e as luzes, lidos
 * no painel só com a aba aberta, e a velocidade sempre branca (acima da máxima só a plaquinha muda).
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V90Test {
    private val fake = "com.wesley.carhome.fakecar."
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        FakeCar.reset()
    }

    @After
    fun tearDown() {
        KeepAlive.screenVisible = false
        Abas.current = Abas.JARVIS
    }

    private fun bus() = CarBus(CarContext(app), fake)

    /** "painel cena" traz o ACC, a faixa e as luzes; o "painel" de sempre continua sem eles. */
    @Test
    fun painelComCena() {
        FakeCar.speed = 104.0
        FakeCar.accColor = 4
        FakeCar.accSetSpeed = 115
        FakeCar.accGap = 3
        FakeCar.accDistance = 4
        FakeCar.lanePos = 2
        FakeCar.turnState = 4
        FakeCar.brake = 20
        val r = bus().handle(listOf("painel", "cena"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        val c = r.getJSONObject("cena")
        assertEquals(4, c.getInt("acc_cor"))
        assertEquals(115, c.getInt("acc_vel"))
        assertEquals(3, c.getInt("acc_dist"))
        assertEquals(4, c.getInt("frente"))
        assertEquals(2, c.getInt("faixa"))
        assertEquals(4, c.getInt("seta"))
        assertEquals(1, c.getInt("pisca"))
        assertEquals(1, c.getInt("freio"))
        assertEquals(2, c.getInt("re"))

        val s = CarState(r).scene!!
        assertEquals(104.0, s.speed!!, 0.01)
        assertTrue(s.accActive)
        assertEquals(3, s.gap)
        assertEquals(4, s.lead)
        assertTrue(s.departLeft)
        assertFalse(s.departRight)
        assertTrue(s.right)
        assertFalse(s.left)
        assertTrue(s.braking)
        assertFalse(s.reversing)

        val plain = bus().handle(listOf("painel"))
        assertFalse(plain.toString(), plain.has("cena"))
        assertNull(CarState(plain).scene)
    }

    /**
     * Os números da central em palavras e luzes: o ACC esperando não acende as barras. v91: o carro da frente nas cores do
     * painel (5 verde, 4 laranja, 3 vermelha). v92: o 6 também é carro com a faixa verde e o 1 é carro sem faixa; só o 2
     * é nenhum carro.
     */
    @Test
    fun oQueCadaNumeroQuerDizer() {
        val standby = Cena(accColor = 1, accGap = 2, accLead = 2)
        assertTrue(standby.accStandby)
        assertFalse(standby.accActive)
        assertNull("sem o ACC ativo, sem barras", standby.gap)
        assertNull("2 = nenhum carro", standby.lead)
        assertNull(standby.leadText)

        assertEquals("carro à frente: muito perto", Cena(accLead = 3).leadText)
        assertEquals("carro à frente: distância segura", Cena(accLead = 5).leadText)
        assertEquals("v92: o 6 é carro na faixa verde", "carro à frente: distância segura", Cena(accLead = 6).leadText)
        assertEquals("v92: o 1 é carro sem faixa", "carro à frente", Cena(accLead = 1).leadText)
        assertNull("o carro fantasma da v90", Cena(accLead = 2).leadText)
        assertNull(Cena().leadText)
        assertNull("fora da escala", Cena(accLead = 9).leadText)

        // a seta: 2/3 esquerda, 4/5 direita; o pisca-alerta (6) acende as duas
        assertTrue(Cena(turn = 3).left)
        assertFalse(Cena(turn = 1).left || Cena(turn = 1).right)
        assertTrue(Cena(turn = 5).right)
        val hazard = Cena(turn = 1, flash = 6)
        assertTrue(hazard.left && hazard.right)
        assertTrue(Cena(reverse = 1).reversing)
        assertFalse(Cena(brake = 3).braking)
        assertTrue(Cena(lanePos = 3).departRight)
    }

    /** A central só pergunta a cena com a aba Estrada aberta na tela (o pop-up e as outras abas não precisam). */
    @Test
    fun painelPedeACenaSoComAAbaEstradaNaTela() {
        KeepAlive.screenVisible = true
        Abas.current = Abas.ESTRADA
        assertEquals("painel cena", CarLive.panelCommand())
        Abas.current = Abas.VIAGEM
        assertEquals("painel", CarLive.panelCommand())
        Abas.current = Abas.ESTRADA
        KeepAlive.screenVisible = false
        assertEquals("painel", CarLive.panelCommand())
    }

    private fun data(speed: Int?, limit: Int?, stale: Boolean = false, scene: Cena? = null) = EstradaData(
        clock = "21:40", outside = 30, speed = speed, stale = stale, gear = "D", engineOn = true, rpm = 1850, ev = false,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = listOf(241, 234, 241, 241),
        tyreAlerts = List(4) { false }, homeKm = 712, range = 644, limit = limit, limitSource = "mapa", scene = scene,
    )

    /** Acima da máxima a velocidade continua branca (pedido do Wesley): só a plaquinha muda. Parada, fica apagada. */
    @Test
    fun velocidadeSempreBranca() {
        val v = EstradaView(app)
        val white = app.getColor(R.color.text)
        assertEquals(white, v.speedColor(data(104, 80)))
        assertEquals(white, v.speedColor(data(70, 80)))
        assertEquals(TelaArt.DIM, v.speedColor(data(104, 80, stale = true)))
        assertEquals(TelaArt.DIM, v.speedColor(data(null, 80)))
        assertTrue(v.describe(data(104, 80)).contains("acima da máxima"))
        assertFalse(v.describe(data(80, 80)).contains("acima da máxima"))
    }

    /** O leitor de tela fala o ACC, o carro da frente e a saída de faixa. */
    @Test
    fun descricaoComOAcc() {
        val v = EstradaView(app)
        val text = v.describe(data(104, 110, scene = Cena(accColor = 4, accSet = 115, accGap = 3, accLead = 4, lanePos = 2)))
        assertTrue(text, text.contains("ACC ativo em 115"))
        assertTrue(text, text.contains("carro à frente: atenção à distância"))
        assertTrue(text, text.contains("saindo da faixa pela esquerda"))
        assertTrue(v.describe(data(90, null, scene = Cena(accColor = 1))).contains("ACC em espera"))
    }

    /** As faixas andam só com o carro andando e a leitura valendo; a seta pisca mesmo parado. */
    @Test
    fun quadrosSoQuandoAlgoSeMexe() {
        val art = CenaArt(TelaArt(app))
        val c = Canvas(Bitmap.createBitmap(812, 409, Bitmap.Config.ARGB_8888))
        val r = RectF(0f, 0f, 812f, 409f)
        art.draw(c, r, Cena(speed = 100.0), 1_000L, moving = true)
        assertEquals(CenaArt.FRAME_MS, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 100.0), 1_033L, moving = false)
        assertEquals("leitura parada: as faixas param", 0L, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0), 1_066L, moving = true)
        assertEquals(0L, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, turn = 2), 1_100L, moving = true)
        assertEquals(CenaArt.BLINK_FRAME_MS, art.nextFrameMs)
        // o sedã fica embaixo, no meio, com três quartos da faixa (282 de 812 deitada, como no desenho aprovado)
        assertTrue(art.carBox.toString(), art.carBox.bottom <= r.bottom && art.carBox.top > r.height() * 0.5f)
        assertEquals(r.centerX(), art.carBox.centerX(), 2f)
        assertEquals(409f * 0.69f * 0.75f, art.carBox.width(), 1f)
        // em pé a visão é mais alta: a faixa e o carro ficam mais largos que pela regra de deitada
        val tall = RectF(0f, 0f, 680f, 485f)
        art.draw(c, tall, Cena(speed = 0.0), 1_200L, moving = true)
        assertEquals(680f * 0.42f * 0.75f, art.carBox.width(), 1f)
    }

    /** O carro da frente muda de nível aos poucos (pede quadros até chegar no lugar). */
    @Test
    fun carroDaFrenteChegaAosPoucos() {
        val art = CenaArt(TelaArt(app))
        val c = Canvas(Bitmap.createBitmap(812, 409, Bitmap.Config.ARGB_8888))
        val r = RectF(0f, 0f, 812f, 409f)
        art.draw(c, r, Cena(speed = 0.0, accLead = 5), 1_000L, moving = true)
        assertEquals(0L, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, accLead = 3), 1_033L, moving = true)
        assertEquals("ainda chegando", CenaArt.FRAME_MS, art.nextFrameMs)
        var t = 1_033L
        repeat(120) {
            t += 33L
            art.draw(c, r, Cena(speed = 0.0, accLead = 3), t, moving = true)
        }
        assertEquals("chegou", 0L, art.nextFrameMs)
    }

    /** O desenho do sedã vem de caminhos no formato do SVG (M, L, Q, Z). */
    @Test
    fun caminhoDoSvg() {
        val p = svgPath("M10 20 L110 20 Q120 70 110 120 L10 120 Z")
        val b = RectF()
        @Suppress("DEPRECATION") p.computeBounds(b, true)
        assertEquals(10f, b.left, 0.5f)
        assertEquals(20f, b.top, 0.5f)
        assertEquals(120f, b.bottom, 0.5f)
        assertTrue(b.toString(), b.right > 110f && b.right < 121f)
    }

    /** A cena só vale com a leitura de agora: sem ela (ou com a aba fechada), a aba mostra a estrada sem o ACC. */
    @Test
    fun cenaDaLeituraDoPainel() {
        val r = JSONObject().put("ok", true).put("velocidade", 90.0).put("marcha", "D")
            .put("cena", JSONObject().put("acc_cor", 4).put("acc_vel", 100).put("acc_dist", 4).put("frente", 3))
        val s = CarState(r).scene!!
        assertEquals(4, s.gap)
        assertEquals("carro à frente: muito perto", s.leadText)
        assertNull("sem a luz na leitura", s.turn)
        assertFalse(s.left || s.right || s.braking || s.reversing || s.departLeft || s.departRight)
    }
}
