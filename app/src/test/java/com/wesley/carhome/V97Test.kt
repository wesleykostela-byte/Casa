package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.cos
import org.robolectric.annotation.Config as RoboConfig

/**
 * v97, pelo teste do Wesley em 15/12 com a v96: os pneus no mapa (num cartão em cima na direita) e o mapa desenhado numa
 * imagem só quando a vista muda (a memória do app subiu de 145 para 320 MB em 5 minutos com o mapa na tela).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V97Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun limpa() {
        MapaRuas.resetForTest()
    }

    @After
    fun depois() {
        MapaRuas.resetForTest()
    }

    private val lat0 = 1.5
    private val lon0 = 2.5
    private val k = cos(Math.toRadians(lat0))
    private fun linha(vararg en: Pair<Double, Double>): DoubleArray {
        val out = DoubleArray(en.size * 2)
        for ((i, p) in en.withIndex()) {
            out[2 * i] = MapaRuas.mercX(lon0) + p.first / k
            out[2 * i + 1] = MapaRuas.mercY(lat0) + p.second / k
        }
        return out
    }

    /** Uma avenida reta para o norte com ruas a cada 100 m e um pouco de trânsito. */
    private fun vista(): MapaRuas.Vista {
        val vias = ArrayList<MapaRuas.Via>()
        vias += MapaRuas.Via(linha(0.0 to -300.0, 0.0 to 1_200.0), 1, "Av. Central", 0)
        val nomes = listOf("R. Um", "R. Dois", "R. Três", "R. Quatro", "R. Cinco", "R. Seis")
        for ((i, n) in (0..500 step 100).withIndex()) vias += MapaRuas.Via(linha(-700.0 to n.toDouble(), 700.0 to n.toDouble()), 4, nomes[i], 0)
        for (e in listOf(-200.0, -100.0, 100.0, 200.0)) vias += MapaRuas.Via(linha(e to -300.0, e to 900.0), 4, null, 0)
        val fluxos = listOf(
            MapaRuas.Fluxo(linha(3.0 to -300.0, 3.0 to 500.0), Transito.Nivel.LIVRE, 1),
            MapaRuas.Fluxo(linha(3.0 to 500.0, 3.0 to 900.0), Transito.Nivel.LENTO, 1),
            MapaRuas.Fluxo(linha(150.0 to 300.0, 600.0 to 300.0), Transito.Nivel.PARADO, 4),
        )
        return MapaRuas.montarVista(lat0, lon0, 0.0, vias, fluxos)
    }

    private fun dados(v: MapaRuas.Vista?, alerta: Int = -1, pneus: Boolean = true) = EstradaData(
        clock = "17:20", outside = 31, speed = 52, stale = false, gear = "D", engineOn = false, rpm = null, ev = true,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25,
        tyres = if (pneus) listOf(241, 241, 234, 179) else List(4) { null },
        tyreAlerts = List(4) { it == alerta },
        homeKm = 12, range = 644, limit = 60, limitSource = "mapa", scene = Cena(speed = 52.0), modoMapa = true, mapa = v,
    )

    private fun desenhar(v: EstradaView, w: Int, h: Int, name: String? = null) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.getColor(R.color.bg))
        v.draw(c)
        if (name != null) {
            val dir = File("build/telas").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            println("tela $name: ${w}x$h")
        }
    }

    @Test
    fun oMapaSoEDesenhadoQuandoAVistaMuda() {
        val v = EstradaView(app)
        val vista = vista()
        v.show(dados(vista))
        desenhar(v, 1280, 492)
        desenhar(v, 1280, 492)
        // a mesma vista (o carro piscando, o relógio): só a imagem e o carro por cima
        assertEquals(1, v.cenaParaTeste.mapasDesenhados)
        v.show(dados(vista()))
        desenhar(v, 1280, 492)
        assertEquals(2, v.cenaParaTeste.mapasDesenhados)
        // outro tamanho de tela: desenha de novo
        desenhar(v, 720, 1052)
        assertEquals(3, v.cenaParaTeste.mapasDesenhados)
    }

    /** Os pneus no mapa, com o traseiro direito baixo (26 psi). */
    @Test
    fun osPneusNoMapa() {
        val v = EstradaView(app)
        v.show(dados(vista(), alerta = 3))
        desenhar(v, 1280, 492, "53-aba-estrada-mapa3d-pneus")
    }

    @Test
    fun osPneusNoMapaEmPe() {
        val v = EstradaView(app)
        v.show(dados(vista()))
        desenhar(v, 720, 1052, "54-aba-estrada-mapa3d-pneus-em-pe")
    }

    /** Sem a leitura dos pneus (o carro sem conexão), sem o cartão. */
    @Test
    fun semPneusSemCartao() {
        val v = EstradaView(app)
        v.show(dados(vista(), pneus = false))
        desenhar(v, 1280, 492, "55-aba-estrada-mapa3d-sem-pneus")
    }
}
