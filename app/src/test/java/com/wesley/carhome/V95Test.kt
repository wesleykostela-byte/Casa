package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.robolectric.annotation.Config as RoboConfig

/**
 * v95, o "mapa A" que o Wesley escolheu em 15/12 (ideia de um amigo dele): um botão Carro/Mapa na aba Estrada; no mapa,
 * a avenida à frente com as curvas e o trânsito do TomTom, sem rota. Os testes usam respostas falsas do TomTom em
 * coordenadas falsas (perto de 1,5 e 2,5) e nenhuma chave de verdade.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [34], application = Application::class)
class V95Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun limpa() {
        Transito.resetForTest()
        Config(app).tomtomKey = ""
        Config(app).estradaMapa = false
    }

    @After
    fun depois() {
        Transito.resetForTest()
        Config(app).tomtomKey = ""
        Config(app).estradaMapa = false
    }

    // ---------- a resposta do TomTom ----------

    @Test
    fun leARespostaDoTomTom() {
        val json = """{"flowSegmentData":{"frc":"FRC2","currentSpeed":24,"freeFlowSpeed":60,"currentTravelTime":90,""" +
            """"freeFlowTravelTime":36,"confidence":0.9,"roadClosure":false,"coordinates":{"coordinate":[""" +
            """{"latitude":1.5,"longitude":2.5},{"latitude":1.501,"longitude":2.5},{"latitude":1.502,"longitude":2.5}]}}}"""
        val t = Transito.ler(json)!!
        assertEquals(3, t.pontos.size)
        assertEquals(24, t.atual)
        assertEquals(60, t.livre)
        // 24 de 60 = 40%: parado
        assertEquals(Transito.Nivel.PARADO, t.nivel)
        // via fechada
        val fechada = Transito.ler(json.replace("\"roadClosure\":false", "\"roadClosure\":true"))!!
        assertEquals(Transito.Nivel.FECHADO, fechada.nivel)
        // a resposta de erro (nenhuma via perto do ponto) e sem pontos: nada
        assertNull(Transito.ler("""{"error":"Point too far from nearest existing segment.","httpStatusCode":400}"""))
        assertNull(Transito.ler("""{"flowSegmentData":{"currentSpeed":30,"freeFlowSpeed":60,"coordinates":{"coordinate":[{"latitude":1.5,"longitude":2.5}]}}}"""))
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

    // ---------- a via à frente ----------

    private val grau = 0.004

    /** Uma avenida reta para o norte, em trechos de 0,004 grau (uns 440 m), cada um com um trânsito. */
    private fun trechoFalso(k: Int): Transito.Trecho {
        val pts = (0..4).map { i -> Transito.P(1.5 + grau * k + 0.001 * i, 2.5) }
        val (atual, livre) = when (k % 4) {
            0 -> 55 to 60
            1 -> 30 to 60
            2 -> 10 to 60
            else -> 58 to 60
        }
        // o TomTom não diz o sentido: os trechos ímpares vêm ao contrário
        return Transito.Trecho(if (k % 2 == 1) pts.reversed() else pts, Transito.nivel(atual, livre, false), atual, livre)
    }

    private fun consultaFalsa(chamadas: MutableList<Transito.P>): (Transito.P) -> Transito.Trecho? = { p ->
        chamadas += p
        val k = ((p.lat - 1.5) / grau).toInt()
        if (k in 0..9) trechoFalso(k) else null
    }

    @Test
    fun oTrechoFicaNoSentidoDoCarro() {
        val t = trechoFalso(1)
        assertTrue(t.pontos.first().lat > t.pontos.last().lat)
        val virado = Transito.orientar(t, Transito.P(1.5045, 2.5), 0.0)
        assertTrue(virado.pontos.first().lat < virado.pontos.last().lat)
        // indo para o sul, fica como veio
        val sul = Transito.orientar(t, Transito.P(1.5045, 2.5), 180.0)
        assertEquals(t.pontos, sul.pontos)
    }

    @Test
    fun montaAViaATeUmQuilometroEMeio() {
        val chamadas = mutableListOf<Transito.P>()
        val f = Transito.montar(Transito.P(1.5005, 2.5), 0.0, Transito.ALCANCE_M, consultaFalsa(chamadas))!!
        // 4 consultas: o trecho do carro (cortado a partir dele) e mais três
        assertEquals(4, chamadas.size)
        assertEquals(4, f.trechos.size)
        for (t in f.trechos) assertTrue("todos para o norte", t.pontos.first().lat < t.pontos.last().lat)
        val total = f.trechos.sumOf { Transito.comprimento(it.pontos) }
        assertTrue("passa de 1,5 km: $total", total >= 1_500.0)
        // o primeiro começa no carro
        assertEquals(1.5005, f.trechos[0].pontos.first().lat, 1e-6)
        assertEquals(listOf(Transito.Nivel.LIVRE, Transito.Nivel.LENTO, Transito.Nivel.PARADO, Transito.Nivel.LIVRE), f.trechos.map { it.nivel })
        // na cidade (800 m): duas consultas
        val cidade = mutableListOf<Transito.P>()
        val fc = Transito.montar(Transito.P(1.5005, 2.5), 0.0, Transito.ALCANCE_CIDADE_M, consultaFalsa(cidade))!!
        assertEquals(2, cidade.size)
        assertEquals(2, fc.trechos.size)
    }

    @Test
    fun noCruzamentoARuaQueCruzaNaoEntra() {
        // o carro para o norte e o TomTom devolve uma rua de leste a oeste: nada
        val cruza = Transito.Trecho((0..4).map { Transito.P(1.5, 2.4995 + 0.0005 * it) }, Transito.Nivel.LIVRE, 40, 40)
        assertNull(Transito.montar(Transito.P(1.5, 2.5), 0.0, Transito.ALCANCE_M) { cruza })
    }

    @Test
    fun aVistaDoCarroEOTransitoAoLongo() {
        val f = Transito.montar(Transito.P(1.5005, 2.5), 0.0, Transito.ALCANCE_M, consultaFalsa(mutableListOf()))!!
        val v = Transito.vistaDe(f, Transito.P(1.5005, 2.5), 0.0)!!
        assertNull(v.status)
        // reta: tudo na frente, nada para os lados
        for (i in v.xs.indices) assertTrue(abs(v.xs[i]) < 1.0)
        assertTrue(v.zs.last() > 1_500.0)
        assertNull(v.curva)
        // o lento começa uns 387 m à frente (o fim do primeiro trecho)
        val lento = v.marcas.first { it.nivel == Transito.Nivel.LENTO }
        assertEquals(387.0, lento.de, 8.0)
        assertEquals(0.0, v.marcas.first().de, 1e-6)
        // o carro andou 200 m: tudo chega 200 m mais perto
        val depois = Transito.vistaDe(f, Transito.P(1.5005 + 200.0 / 110_540.0, 2.5), 0.0)!!
        assertEquals(187.0, depois.marcas.first { it.nivel == Transito.Nivel.LENTO }.de, 8.0)
        // longe da via (virou numa rua): nada até a próxima consulta
        assertNull(Transito.vistaDe(f, Transito.P(1.5005, 2.501), 0.0))
    }

    /** Uma via para o norte por [reto] metros e depois para leste (ou oeste), a partir de (1,5; 2,5). */
    private fun viaComCurva(reto: Double, direita: Boolean): Transito.Frente {
        val mLon = 111_320.0 * cos(Math.toRadians(1.5))
        val canto = Transito.P(1.5 + reto / 110_540.0, 2.5)
        val pts = listOf(Transito.P(1.5, 2.5), Transito.P(1.5 + reto / 2 / 110_540.0, 2.5), canto) +
            (1..4).map { Transito.P(canto.lat, 2.5 + (if (direita) 1 else -1) * 100.0 * it / mLon) }
        return Transito.Frente(listOf(Transito.Trecho(pts, Transito.Nivel.LIVRE, 50, 55)), 0L)
    }

    @Test
    fun aProximaCurva() {
        val d = Transito.vistaDe(viaComCurva(300.0, true), Transito.P(1.5, 2.5), 0.0)!!
        assertEquals(Transito.Curva(true, 300.0), d.curva)
        // virando para a direita, a via vai para a direita da tela
        assertTrue(d.xs.last() > 300.0)
        val e = Transito.vistaDe(viaComCurva(500.0, false), Transito.P(1.5, 2.5), 0.0)!!
        assertEquals(Transito.Curva(false, 500.0), e.curva)
        assertTrue(e.xs.last() < -300.0)
        // uma curva suave (60 graus num raio de 150 m) a partir de 280 m: conta de onde ela começa a virar
        val (xs, zs) = curvaSuave()
        assertEquals(Transito.Curva(true, 300.0), Transito.curva(xs, zs))
        // reta: nenhuma
        assertNull(Transito.curva(DoubleArray(20) { 0.0 }, DoubleArray(20) { it * 50.0 }))
    }

    @Test
    fun oCartaoDoTransito() {
        val v = EstradaView(app)
        val vazia = DoubleArray(0)
        fun vista(vararg m: Transito.Marca) = Transito.Vista(null, vazia, vazia, m.toList())
        assertEquals("lento em 400 m", v.trafficText(vista(Transito.Marca(0.0, 400.0, Transito.Nivel.LIVRE), Transito.Marca(400.0, 700.0, Transito.Nivel.LENTO)))?.first)
        assertEquals("parado por 300 m", v.trafficText(vista(Transito.Marca(0.0, 300.0, Transito.Nivel.PARADO)))?.first)
        assertEquals("via fechada em 700 m", v.trafficText(vista(Transito.Marca(0.0, 700.0, null), Transito.Marca(700.0, 900.0, Transito.Nivel.FECHADO)))?.first)
        // tudo livre (ou sem dado): nenhum cartão
        assertNull(v.trafficText(vista(Transito.Marca(0.0, 900.0, Transito.Nivel.LIVRE), Transito.Marca(900.0, 1_200.0, null))))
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
        val url = "https://api.tomtom.com/traffic/services/4/flowSegmentData/absolute/16/json?key=$fake&point=1.5,2.5&unit=kmph"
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
        assertEquals(Transito.SEM_CHAVE, Transito.vista(app).status)
        cfg.tomtomKey = "AbCdEfGh12345678"
        // com a chave e o carro parado (sem rumo ainda): pede para andar
        assertEquals(Transito.PARADO, Transito.vista(app).status)
        // o botão: o mapa fica guardado
        cfg.estradaMapa = true
        assertTrue(Config(app).estradaMapa)
    }

    // ---------- as telas ----------

    /** A curva suave: reto até 280 m, [graus] para a direita num raio de [raio] metros e reto de novo. */
    private fun curvaSuave(graus: Int = 60, raio: Double = 150.0): Pair<DoubleArray, DoubleArray> {
        val xs = mutableListOf<Double>()
        val zs = mutableListOf<Double>()
        for (z in 0..280 step 20) {
            xs += 0.0
            zs += z.toDouble()
        }
        val r = raio
        for (g in 5..graus step 5) {
            val a = Math.toRadians(g.toDouble())
            xs += r - r * cos(a)
            zs += 280.0 + r * sin(a)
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

    /** Uma avenida com uma curva de 40 graus para a direita num raio de 250 m, a partir de 280 m. */
    private fun vistaExemplo(): Transito.Vista {
        val (xs, zs) = curvaSuave(40, 250.0)
        val marcas = listOf(
            Transito.Marca(0.0, 400.0, Transito.Nivel.LIVRE),
            Transito.Marca(400.0, 700.0, Transito.Nivel.LENTO),
            Transito.Marca(700.0, 900.0, Transito.Nivel.PARADO),
            Transito.Marca(900.0, 1_300.0, Transito.Nivel.LIVRE),
        )
        return Transito.Vista(null, xs, zs, marcas, Transito.curva(xs, zs))
    }

    private fun dados(mapa: Boolean, vista: Transito.Vista?, speed: Int = 62, limit: Int? = 60, cena: Cena? = Cena(speed = 62.0)) = EstradaData(
        clock = "17:20", outside = 31, speed = speed, stale = false, gear = "D", engineOn = false, rpm = null, ev = true,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = List(4) { 240 }, tyreAlerts = List(4) { false },
        homeKm = 12, range = 644, limit = limit, limitSource = "mapa", scene = cena, modoMapa = mapa, mapa = vista,
    )

    private fun render(name: String, w: Int, h: Int, d: EstradaData): EstradaView {
        val v = EstradaView(app)
        v.show(d)
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.getColor(R.color.bg))
        v.draw(c)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${w}x$h")
        return v
    }

    /** A aba Estrada no mapa, deitada (o tamanho da aba na central: 1280 x 492). */
    @Test
    fun mapaDeitado() {
        val v = render("44-aba-estrada-mapa", 1280, 492, dados(true, vistaExemplo()))
        val desc = v.contentDescription.toString()
        assertTrue(desc, desc.contains("mapa, curva à direita em 300 m, em 400 m: lento"))
    }

    @Test
    fun mapaEmPe() {
        render("45-aba-estrada-mapa-em-pe", 720, 1052, dados(true, vistaExemplo(), speed = 48, limit = 60, cena = Cena(speed = 48.0, flash = 4)))
    }

    @Test
    fun mapaSemAChave() {
        val v = render("46-aba-estrada-mapa-sem-chave", 1280, 492, dados(true, Transito.Vista(Transito.SEM_CHAVE)))
        assertTrue(v.contentDescription.toString().endsWith("mapa: " + Transito.SEM_CHAVE))
    }

    /** No carro, o botão Carro/Mapa embaixo na direita, sem cobrir os pneus. */
    @Test
    fun carroComOBotao() {
        val cena = Cena(speed = 104.0, accColor = 4, accSet = 115, accGap = 3, accLead = 5, leftLine = 1, rightLine = 1)
        val v = render("47-aba-estrada-carro-com-botao", 1280, 492, dados(false, null, speed = 104, limit = 110, cena = cena))
        // "pelo mapa" é a plaquinha; o mapa da via não aparece no modo carro
        assertFalse(v.contentDescription.toString().contains(", mapa"))
        assertNotNull(v)
    }
}
