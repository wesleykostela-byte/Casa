package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import org.robolectric.annotation.Config as RoboConfig

/**
 * v94, pelo teste do Wesley em 15/12: o botão do Electro levou o Jarvis para o painel de instrumentos (8,8 polegadas),
 * mas com o desenho da central. A tela própria do painel se ajusta ao tamanho que a central der; o registro anota as
 * telas; e o próprio Jarvis tenta mandar a tela para o painel.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V94Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun telasNoRegistroEAEscolhaDoPainel() {
        val central = Painel.Tela(0, "Built-in Screen", 1920, 1080, 240, false)
        val painel = Painel.Tela(2, "Cluster", 1920, 720, 160, true)
        val outra = Painel.Tela(3, "Virtual", 800, 600, 160, false)
        assertEquals(
            "0 \"Built-in Screen\" 1920x1080 240 dpi (a central); 2 \"Cluster\" 1920x720 160 dpi (apresentação)",
            Painel.describe(listOf(central, painel)),
        )
        assertEquals("nenhuma", Painel.describe(emptyList()))
        // a de apresentação que não é a central
        assertEquals(2, Painel.pick(listOf(central, outra, painel))?.id)
        // sem a de apresentação: a outra mais larga
        assertEquals(3, Painel.pick(listOf(central, outra))?.id)
        // só a central: nenhuma
        assertNull(Painel.pick(listOf(central)))
    }

    @Test
    fun comATelaDoPainelALeituraTrazACena() {
        val before = Abas.current
        try {
            Abas.current = Abas.JARVIS
            KeepAlive.screenVisible = false
            assertEquals("painel", CarLive.panelCommand())
            Painel.shown(true)
            assertTrue(Painel.visible)
            assertEquals("painel cena", CarLive.panelCommand())
        } finally {
            Painel.shown(false)
            Abas.current = before
        }
    }

    private fun dados(cena: Cena?, speed: Int? = 104, limit: Int? = 110, gear: String? = "D") = EstradaData(
        clock = "12:40", outside = 31, speed = speed, stale = false, gear = gear, engineOn = false, rpm = null, ev = true,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = List(4) { 240 }, tyreAlerts = List(4) { false },
        homeKm = null, range = null, limit = limit, limitSource = "mapa", scene = cena,
    )

    private fun render(name: String, w: Int, h: Int, d: EstradaData): PainelView {
        val v = PainelView(app).apply { live = false }
        v.show(d)
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${w}x$h")
        return v
    }

    @Test
    fun painelLargo1920x720() {
        val cena = Cena(speed = 104.0, accColor = 4, accSet = 115, accGap = 3, accLead = 5, leftLine = 1, rightLine = 1)
        val v = render("40-painel-1920x720", 1920, 720, dados(cena))
        assertEquals("Painel: 104 km/h, máxima 110, ACC 115, carro à frente: distância segura, marcha D", v.contentDescription)
    }

    @Test
    fun painelLargo1280x480() {
        val cena = Cena(speed = 96.0, accColor = 1, accGap = 2, accLead = 6, leftLine = 1, rightLine = 0, flash = 4)
        val v = render("41-painel-1280x480", 1280, 480, dados(cena, speed = 96, limit = 80))
        assertEquals("Painel: 96 km/h, máxima 80, ACC em espera, carro à frente: distância segura, marcha D", v.contentDescription)
    }

    @Test
    fun painelEstreito() {
        val cena = Cena(speed = 52.0, accColor = 4, accSet = 60, accGap = 1, accLead = 4, leftLine = 1, rightLine = 1)
        render("42-painel-estreito-800x480", 800, 480, dados(cena, speed = 52, limit = 60))
    }

    @Test
    fun painelSemLeitura() {
        val v = render("43-painel-sem-leitura", 1920, 720, dados(null, speed = null, limit = null, gear = null))
        assertEquals("Painel: sem velocidade", v.contentDescription)
    }
}
