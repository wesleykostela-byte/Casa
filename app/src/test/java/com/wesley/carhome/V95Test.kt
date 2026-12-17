package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import org.robolectric.annotation.Config as RoboConfig

/**
 * v95: o botão Carro/Mapa da aba Estrada, as cores do trânsito, a curva e a chave do TomTom guardada só no aparelho.
 * v96 trocou a consulta trecho a trecho pelos pedaços de mapa e de trânsito ([MapaRuas]); os testes da consulta saíram e
 * os do mapa novo estão no V96Test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V95Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun limpa() {
        MapaRuas.resetForTest()
        Config(app).tomtomKey = ""
        Config(app).estradaMapa = false
    }

    @After
    fun depois() {
        MapaRuas.resetForTest()
        Config(app).tomtomKey = ""
        Config(app).estradaMapa = false
    }

    @Test
    fun asCoresDoTransito() {
        // verde com 75% ou mais da velocidade de via livre, laranja de 45% a 75%, vermelho abaixo
        assertEquals(Transito.Nivel.LIVRE, Transito.nivel(45, 60, false))
        assertEquals(Transito.Nivel.LENTO, Transito.nivel(44, 60, false))
        assertEquals(Transito.Nivel.LENTO, Transito.nivel(27, 60, false))
        assertEquals(Transito.Nivel.PARADO, Transito.nivel(26, 60, false))
        assertEquals(Transito.Nivel.FECHADO, Transito.nivel(50, 60, true))
        assertNull(Transito.nivel(null, 60, false))
        assertNull(Transito.nivel(30, 0, false))
    }

    /** Uma via para a frente por [reto] metros e depois 400 m para a direita (ou a esquerda), no referencial do carro. */
    private fun canto(reto: Double, direita: Boolean): Pair<DoubleArray, DoubleArray> {
        val lado = if (direita) 1.0 else -1.0
        val xs = doubleArrayOf(0.0, 0.0, 0.0) + DoubleArray(4) { lado * 100.0 * (it + 1) }
        val zs = doubleArrayOf(0.0, reto / 2, reto) + DoubleArray(4) { reto }
        return xs to zs
    }

    @Test
    fun aProximaCurva() {
        val (x1, z1) = canto(300.0, true)
        assertEquals(Transito.Curva(true, 300.0), Transito.curva(x1, z1))
        val (x2, z2) = canto(500.0, false)
        assertEquals(Transito.Curva(false, 500.0), Transito.curva(x2, z2))
        // uma curva suave (60 graus num raio de 150 m) a partir de 280 m: conta de onde ela começa a virar
        val (xs, zs) = curvaSuave()
        assertEquals(Transito.Curva(true, 300.0), Transito.curva(xs, zs))
        // reta: nenhuma
        assertNull(Transito.curva(DoubleArray(20) { 0.0 }, DoubleArray(20) { it * 50.0 }))
    }

    @Test
    fun oCartaoDoTransito() {
        val v = EstradaView(app)
        assertEquals("lento em 400 m", v.trafficText(listOf(Transito.Marca(0.0, 400.0, Transito.Nivel.LIVRE), Transito.Marca(400.0, 700.0, Transito.Nivel.LENTO)))?.first)
        assertEquals("parado por 300 m", v.trafficText(listOf(Transito.Marca(0.0, 300.0, Transito.Nivel.PARADO)))?.first)
        assertEquals("via fechada em 700 m", v.trafficText(listOf(Transito.Marca(0.0, 700.0, null), Transito.Marca(700.0, 900.0, Transito.Nivel.FECHADO)))?.first)
        // tudo livre (ou sem dado): nenhum cartão
        assertNull(v.trafficText(listOf(Transito.Marca(0.0, 900.0, Transito.Nivel.LIVRE), Transito.Marca(900.0, 1_200.0, null))))
    }

    @Test
    fun metrosEscritos() {
        assertEquals("400 m", Transito.metros(380.0))
        assertEquals("1,1 km", Transito.metros(1_100.0))
    }

    // ---------- a chave fica no aparelho ----------

    @Test
    fun aChaveNuncaVaiParaORegistro() {
        val fake = "AbCdEfGh12345678"
        val url = "https://api.tomtom.com/traffic/map/4/tile/flow/relative/15/1/2.pbf?key=$fake"
        assertFalse(Registro.redact(url).contains(fake))
        assertTrue(Registro.redact(url).contains("key=***"))
        assertFalse(Registro.redact("tomtom_chave=$fake").contains(fake))
        // colar "tomtom_chave=..." em Configurações preenche a chave
        val cfg = Config(app)
        assertTrue(cfg.importFields("tomtom_chave=$fake").isNotEmpty())
        assertEquals(fake, cfg.tomtomKey)
    }

    @Test
    fun avisosDoMapa() {
        val cfg = Config(app)
        assertEquals(MapaRuas.SEM_CHAVE, MapaRuas.vista(app).status)
        cfg.tomtomKey = "AbCdEfGh12345678"
        // com a chave e o carro parado (sem rumo ainda): pede para andar
        assertEquals(MapaRuas.PARADO, MapaRuas.vista(app).status)
        // o botão: o mapa fica guardado
        cfg.estradaMapa = true
        assertTrue(Config(app).estradaMapa)
    }

    // ---------- a tela ----------

    /** A curva suave: reto até 280 m, [graus] para a direita num raio de [raio] metros e reto de novo. */
    private fun curvaSuave(graus: Int = 60, raio: Double = 150.0): Pair<DoubleArray, DoubleArray> {
        val xs = mutableListOf<Double>()
        val zs = mutableListOf<Double>()
        for (z in 0..280 step 20) {
            xs += 0.0
            zs += z.toDouble()
        }
        for (g in 5..graus step 5) {
            val a = Math.toRadians(g.toDouble())
            xs += raio - raio * cos(a)
            zs += 280.0 + raio * sin(a)
        }
        val a = Math.toRadians(graus.toDouble())
        val x0 = xs.last()
        val z0 = zs.last()
        for (m in 100..900 step 100) {
            xs += x0 + m * sin(a)
            zs += z0 + m * cos(a)
        }
        return xs.toDoubleArray() to zs.toDoubleArray()
    }

    private fun dados(cena: Cena?, speed: Int, limit: Int?) = EstradaData(
        clock = "17:20", outside = 31, speed = speed, stale = false, gear = "D", engineOn = false, rpm = null, ev = true,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = List(4) { 240 }, tyreAlerts = List(4) { false },
        homeKm = 12, range = 644, limit = limit, limitSource = "mapa", scene = cena, modoMapa = false, mapa = null,
    )

    /** No carro, o botão Carro/Mapa embaixo na direita, sem cobrir os pneus. */
    @Test
    fun carroComOBotao() {
        val cena = Cena(speed = 104.0, accColor = 4, accSet = 115, accGap = 3, accLead = 5, leftLine = 1, rightLine = 1)
        val v = EstradaView(app)
        v.show(dados(cena, 104, 110))
        val w = 1280
        val h = 492
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.getColor(R.color.bg))
        v.draw(c)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "47-aba-estrada-carro-com-botao.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // "pelo mapa" é a plaquinha; o mapa das ruas não aparece no modo carro
        assertFalse(v.contentDescription.toString().contains(", mapa"))
    }
}
