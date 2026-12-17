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
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.robolectric.annotation.Config as RoboConfig

/**
 * v96, pelo teste do Wesley em 15/12 com a v95: o mapa 3D com as ruas por perto e o trânsito em todas elas (pedaços do
 * TomTom), uma faixa só do nosso lado com o carro no meio e do tamanho dela, e a tela do painel numa janela por cima da
 * tela do painel (1280x480, 320 dpi). Tudo com pedaços falsos, montados aqui, em coordenadas falsas (perto de 1,5 e 2,5).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V96Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private val lat0 = 1.5
    private val lon0 = 2.5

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

    // ---------- um escritor de protobuf (para montar pedaços falsos) ----------

    private class PbW {
        val out = ByteArrayOutputStream()

        fun varint(v: Long) {
            var x = v
            while (true) {
                if (x and 0x7FL.inv() == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
        }

        fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
        fun bytes(field: Int, b: ByteArray) {
            tag(field, 2)
            varint(b.size.toLong())
            out.write(b)
        }
        fun string(field: Int, s: String) = bytes(field, s.toByteArray(Charsets.UTF_8))
        fun uint(field: Int, v: Long) {
            tag(field, 0)
            varint(v)
        }
        fun double(field: Int, d: Double) {
            tag(field, 1)
            val bits = java.lang.Double.doubleToLongBits(d)
            for (i in 0 until 8) out.write(((bits ushr (8 * i)) and 0xFF).toInt())
        }
        fun packed(field: Int, vals: IntArray) {
            val w = PbW()
            for (v in vals) w.varint(v.toLong() and 0xFFFFFFFFL)
            bytes(field, w.out.toByteArray())
        }
        fun bytes() = out.toByteArray()
    }

    private fun zz(n: Int) = (n shl 1) xor (n shr 31)

    /** A geometria de uma linha: MoveTo no primeiro ponto e LineTo nos outros. */
    private fun linha(vararg pts: Pair<Int, Int>): IntArray {
        val out = ArrayList<Int>()
        out += 1 or (1 shl 3)
        out += zz(pts[0].first)
        out += zz(pts[0].second)
        out += 2 or ((pts.size - 1) shl 3)
        var x = pts[0].first
        var y = pts[0].second
        for (p in pts.drop(1)) {
            out += zz(p.first - x)
            out += zz(p.second - y)
            x = p.first
            y = p.second
        }
        return out.toIntArray()
    }

    /** Uma camada: as chaves e os valores, e as feições (tipo, etiquetas em pares de índices, geometria). */
    private fun camada(nome: String, keys: List<String>, values: List<Any>, feicoes: List<Triple<Int, IntArray, IntArray>>): ByteArray {
        val w = PbW()
        w.uint(15, 2)
        w.string(1, nome)
        for ((tipo, tags, geom) in feicoes) {
            val f = PbW()
            f.packed(2, tags)
            f.uint(3, tipo.toLong())
            f.packed(4, geom)
            w.bytes(2, f.bytes())
        }
        for (k in keys) w.string(3, k)
        for (v in values) {
            val vv = PbW()
            when (v) {
                is String -> vv.string(1, v)
                is Double -> vv.double(3, v)
                is Boolean -> vv.uint(7, if (v) 1 else 0)
                is Int -> vv.uint(4, v.toLong())
            }
            w.bytes(4, vv.bytes())
        }
        w.uint(5, 4096)
        return w.bytes()
    }

    private fun pedaco(vararg camadas: ByteArray): ByteArray {
        val w = PbW()
        for (c in camadas) w.bytes(3, c)
        return w.bytes()
    }

    // ---------- o formato dos pedaços ----------

    @Test
    fun leUmPedacoDeMapa() {
        val keys = listOf("category", "name", "direction")
        val values = listOf<Any>("street", "Rua A", "primary", "Av. B", 1, "path", -1)
        val roads = camada(
            "roads", keys, values,
            listOf(
                Triple(2, intArrayOf(0, 0, 1, 1), linha(0 to 0, 4096 to 0)),
                Triple(2, intArrayOf(0, 2, 1, 3, 2, 4), linha(2048 to 4096, 2048 to 2048, 3000 to 0)),
                Triple(2, intArrayOf(0, 5), linha(10 to 10, 20 to 20)),
                Triple(2, intArrayOf(0, 0, 2, 6), linha(100 to 100, 200 to 100)),
            ),
        )
        val agua = camada("water", listOf("category"), listOf<Any>("sea"), listOf(Triple(3, intArrayOf(0, 0), intArrayOf())))
        val camadas = MapaRuas.lerMvt(pedaco(agua, roads))
        assertEquals(listOf("water", "roads"), camadas.map { it.nome })
        val z = 15
        val tx = MapaRuas.pedacoX(MapaRuas.mercX(lon0), z)
        val ty = MapaRuas.pedacoY(MapaRuas.mercY(lat0), z)
        val vias = MapaRuas.viasDe(camadas, z, tx, ty)
        // o caminho de pedestres fica de fora
        assertEquals(3, vias.size)
        assertEquals(listOf(4, 1, 4), vias.map { it.classe })
        assertEquals(listOf("Rua A", "Av. B", null), vias.map { it.nome })
        assertEquals(listOf(0, 1, -1), vias.map { it.mao })
        // a rua A vai da beira de cima, de um canto ao outro do pedaço (uns 1,2 km)
        val s = MapaRuas.tamanho(z)
        val a = vias[0].pts
        assertEquals(s, a[2] - a[0], 1e-6)
        assertEquals(0.0, a[3] - a[1], 1e-6)
        assertTrue(MapaRuas.latDe(a[1]) > lat0 - 0.02)
        assertEquals(3, vias[1].pts.size / 2)
    }

    @Test
    fun leUmPedacoDeTransito() {
        val keys = listOf("traffic_level", "road_type", "road_closure", "traffic_road_coverage")
        val values = listOf<Any>(0.9, "Major road", 0.5, "Local road", 0.2, true, "one_side")
        val flow = camada(
            "Traffic flow", keys, values,
            listOf(
                Triple(2, intArrayOf(0, 0, 1, 1, 3, 6), linha(0 to 0, 100 to 0)),
                Triple(2, intArrayOf(0, 2, 1, 3), linha(0 to 10, 100 to 10)),
                Triple(2, intArrayOf(0, 4, 1, 3), linha(0 to 20, 100 to 20)),
                Triple(2, intArrayOf(0, 4, 1, 1, 2, 5), linha(0 to 30, 100 to 30)),
            ),
        )
        val fluxos = MapaRuas.fluxosDe(MapaRuas.lerMvt(pedaco(flow)), 15, 100, 100)
        assertEquals(
            listOf(Transito.Nivel.LIVRE, Transito.Nivel.LENTO, Transito.Nivel.PARADO, Transito.Nivel.FECHADO),
            fluxos.map { it.nivel },
        )
        assertEquals(listOf(1, 4, 4, 1), fluxos.map { it.classe })
        // os limites dos níveis, como na v95
        assertEquals(Transito.Nivel.LIVRE, MapaRuas.nivelDe(0.75, false))
        assertEquals(Transito.Nivel.LENTO, MapaRuas.nivelDe(0.45, false))
        assertEquals(Transito.Nivel.PARADO, MapaRuas.nivelDe(0.44, false))
        assertNull(MapaRuas.nivelDe(null, false))
    }

    @Test
    fun pedacosDaVista() {
        val z = MapaRuas.ZOOM
        val mx = MapaRuas.mercX(lon0)
        val my = MapaRuas.mercY(lat0)
        assertEquals(lon0, MapaRuas.lonDe(mx), 1e-9)
        assertEquals(lat0, MapaRuas.latDe(my), 1e-9)
        val aqui = MapaRuas.chave(z, MapaRuas.pedacoX(mx, z), MapaRuas.pedacoY(my, z))
        assertEquals(Triple(z, MapaRuas.pedacoX(mx, z), MapaRuas.pedacoY(my, z)), MapaRuas.partes(aqui))
        val lista = MapaRuas.pedacosDaVista(lat0, lon0, 0.0)
        assertTrue(aqui in lista)
        // uns 1,1 km para a frente e 0,8 km para os lados: de 1 a 9 pedaços de 1,2 km
        assertTrue("${lista.size}", lista.size in 1..9)
    }

    @Test
    fun noLimiteParaDeBaixar() {
        assertTrue(MapaRuas.podeBaixar(app, 10))
        MapaRuas.contar(app)
        assertTrue(MapaRuas.contagem(app).startsWith("1 pedaços hoje e 1 no mês ("))
        val p = Config.prefsOf(app)
        p.edit().putInt("v96_pedacos_dia_n", MapaRuas.LIMITE_DIA - 5).apply()
        assertFalse(MapaRuas.podeBaixar(app, 10))
        assertTrue(MapaRuas.podeBaixar(app, 5))
        p.edit().putInt("v96_pedacos_dia_n", 0).putInt("v96_pedacos_mes_n", MapaRuas.LIMITE_MES).apply()
        assertFalse(MapaRuas.podeBaixar(app, 1))
        p.edit().putInt("v96_pedacos_mes_n", 0).apply()
    }

    // ---------- uma cidade falsa ----------

    private val k = cos(Math.toRadians(lat0))
    private fun mx(leste: Double) = MapaRuas.mercX(lon0) + leste / k
    private fun my(norte: Double) = MapaRuas.mercY(lat0) + norte / k

    /** Uma linha em metros (leste, norte) a partir do carro, em Mercator. */
    private fun pts(vararg en: Pair<Double, Double>): DoubleArray {
        val out = DoubleArray(en.size * 2)
        for ((i, p) in en.withIndex()) {
            out[2 * i] = mx(p.first)
            out[2 * i + 1] = my(p.second)
        }
        return out
    }

    private fun pts(en: List<Pair<Double, Double>>) = pts(*en.toTypedArray())

    /** A avenida: reta para o norte até [reto] m e depois [graus] para a direita num raio de [raio] m, mais 700 m. */
    private fun avenida(reto: Double, graus: Int, raio: Double): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var n = -300.0
        while (n <= reto) {
            out += 0.0 to n
            n += 50.0
        }
        if (graus > 0) {
            for (g in 5..graus step 5) {
                val a = Math.toRadians(g.toDouble())
                out += (raio - raio * cos(a)) to (reto + raio * sin(a))
            }
        }
        val a = Math.toRadians(graus.toDouble())
        val (e0, n0) = out.last()
        for (m in 100..700 step 100) out += (e0 + m * sin(a)) to (n0 + m * cos(a))
        return out
    }

    /** A linha deslocada [off] metros para a direita de quem anda nela, de [de] a [ate] metros. */
    private fun ao(lado: List<Pair<Double, Double>>, off: Double, de: Double, ate: Double): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var acc = 0.0
        for (i in 1 until lado.size) {
            val (e1, n1) = lado[i - 1]
            val (e2, n2) = lado[i]
            val len = hypot(e2 - e1, n2 - n1)
            val ue = (e2 - e1) / len
            val un = (n2 - n1) / len
            var s = 0.0
            while (s < len) {
                val m = acc + s
                if (m in de..ate) out += (e1 + ue * s + un * off) to (n1 + un * s - ue * off)
                s += 10.0
            }
            acc += len
        }
        return out
    }

    private class Cidade(val vias: List<MapaRuas.Via>, val fluxos: List<MapaRuas.Fluxo>)

    /** A cidade: a avenida, as ruas em quadras de 100 m, uma avenida em diagonal e o trânsito. */
    private fun cidade(graus: Int = 40, maoUnica: Boolean = false): Cidade {
        val av = avenida(300.0, graus, 250.0)
        val vias = ArrayList<MapaRuas.Via>()
        // a avenida em dois pedaços (com 50 m em comum), como vem do TomTom
        val i1 = av.indexOfFirst { it.second >= 250.0 }
        vias += MapaRuas.Via(pts(av.subList(0, i1 + 2)), 1, "Av. das Palmeiras", if (maoUnica) 1 else 0)
        vias += MapaRuas.Via(pts(av.subList(i1, av.size)), 1, "Av. das Palmeiras", if (maoUnica) 1 else 0)
        val nomes = listOf("R. Seis", "R. Sete", "R. Oito", "R. Nove", "R. Dez", "R. Onze", "R. Doze", "R. Treze")
        for ((i, n) in (-100..600 step 100).withIndex()) {
            vias += MapaRuas.Via(pts(-700.0 to n.toDouble(), 700.0 to n.toDouble()), 4, nomes[i], 0)
        }
        for (e in listOf(-400.0, -300.0, -200.0, -100.0, 100.0, 200.0)) {
            vias += MapaRuas.Via(pts(e to -300.0, e to 900.0), 4, null, 0)
        }
        vias += MapaRuas.Via(pts(30.0 to 380.0, 700.0 to 520.0), 2, "Av. Brasil", 0)
        val fluxos = ArrayList<MapaRuas.Fluxo>()
        // a nossa mão (à direita): livre até 400 m do carro, lento até 700, parado até 900 (a avenida começa 300 m atrás)
        fluxos += MapaRuas.Fluxo(pts(ao(av, 3.0, 0.0, 700.0)), Transito.Nivel.LIVRE, 1)
        fluxos += MapaRuas.Fluxo(pts(ao(av, 3.0, 700.0, 1000.0)), Transito.Nivel.LENTO, 1)
        fluxos += MapaRuas.Fluxo(pts(ao(av, 3.0, 1000.0, 1200.0)), Transito.Nivel.PARADO, 1)
        // a outra mão (à esquerda, no sentido contrário): parada, para conferir que não é a nossa
        fluxos += MapaRuas.Fluxo(pts(ao(av.reversed(), 3.0, 0.0, 1500.0)), Transito.Nivel.PARADO, 1)
        // as outras ruas
        fluxos += MapaRuas.Fluxo(pts(150.0 to 200.0, 600.0 to 200.0), Transito.Nivel.PARADO, 4)
        fluxos += MapaRuas.Fluxo(pts(-500.0 to 100.0, -20.0 to 100.0), Transito.Nivel.LIVRE, 4)
        fluxos += MapaRuas.Fluxo(pts(30.0 to 380.0, 700.0 to 520.0), Transito.Nivel.LENTO, 2)
        return Cidade(vias, fluxos)
    }

    /** O carro 2 m à direita do meio da avenida, olhando 4 graus para a direita da avenida. */
    private val latCarro = MapaRuas.latDe(MapaRuas.mercY(lat0))
    private val lonCarro = MapaRuas.lonDe(MapaRuas.mercX(lon0) + 2.0 / cos(Math.toRadians(lat0)))

    @Test
    fun aViaDoCarroOTransitoEACurva() {
        val c = cidade(graus = 0)
        val v = MapaRuas.montarVista(latCarro, lonCarro, 4.0, c.vias, c.fluxos)
        assertNull(v.status)
        val n = v.nossa
        assertNotNull(n)
        n!!
        assertEquals("Av. das Palmeiras", n.nome)
        assertFalse(n.maoUnica)
        // a vista girou para a avenida e andou até o meio dela: a avenida fica reta, no x = 0
        assertEquals(0.0, n.xs[0], 0.6)
        for (i in n.xs.indices) assertTrue("x ${n.xs[i]} em ${n.zs[i]}", abs(n.xs[i]) < 1.5)
        // seguiu pelo outro pedaço (a avenida tem 1.000 m à frente do carro)
        assertTrue("${n.zs.last()}", n.zs.last() >= 850.0)
        // o trânsito da nossa mão, não o da outra
        assertEquals(Transito.Nivel.LIVRE, n.marcas.first().nivel)
        val lento = n.marcas.first { it.nivel == Transito.Nivel.LENTO }
        assertEquals(400.0, lento.de, 15.0)
        assertNull(n.curva)
        assertTrue(v.vias.size >= 10)
        assertTrue(v.fluxos.isNotEmpty())
        // com a curva de 40 graus a 300 m
        val cc = cidade(graus = 40)
        val vc = MapaRuas.montarVista(latCarro, lonCarro, 4.0, cc.vias, cc.fluxos)
        assertEquals(Transito.Curva(true, 300.0), vc.nossa?.curva)
    }

    @Test
    fun semViaPertoNadaDeNossa() {
        // longe de tudo (2 km ao norte da cidade): sem a via do carro, sem cartões
        val c = cidade()
        val v = MapaRuas.montarVista(MapaRuas.latDe(my(2_500.0)), lon0, 0.0, c.vias, c.fluxos)
        assertNull(v.nossa)
    }

    @Test
    fun aVistaPeloMapaGuardado() {
        val c = cidade()
        val chave = MapaRuas.chave(MapaRuas.ZOOM, MapaRuas.pedacoX(mx(0.0), MapaRuas.ZOOM), MapaRuas.pedacoY(my(0.0), MapaRuas.ZOOM))
        MapaRuas.resetForTest(mapOf(chave to c.vias), mapOf(chave to c.fluxos))
        Config(app).tomtomKey = "AbCdEfGh12345678"
        // sem a posição: pede para andar
        assertEquals(MapaRuas.PARADO, MapaRuas.vista(app).status)
        MapaRuas.posicaoParaTeste(latCarro, lonCarro, 4.0)
        val v = MapaRuas.vista(app)
        assertNull(v.status)
        assertEquals(Transito.Curva(true, 300.0), v.nossa?.curva)
        // a mesma vista de novo, sem montar outra
        assertTrue(v === MapaRuas.vista(app))
    }

    /** v110 (auditoria EST-05): com o carro andando, a vista nova é montada fora da linha da tela; até lá, fica a anterior. */
    @Test
    fun aVistaNovaEMontadaEmSegundoPlano() {
        val c = cidade()
        val chave = MapaRuas.chave(MapaRuas.ZOOM, MapaRuas.pedacoX(mx(0.0), MapaRuas.ZOOM), MapaRuas.pedacoY(my(0.0), MapaRuas.ZOOM))
        MapaRuas.resetForTest(mapOf(chave to c.vias), mapOf(chave to c.fluxos))
        Config(app).tomtomKey = "AbCdEfGh12345678"
        MapaRuas.posicaoParaTeste(latCarro, lonCarro, 4.0)
        val v1 = MapaRuas.vista(app)
        assertNull(v1.status)
        // andou um pouco: a tela segue com a vista de antes, e a nova chega logo depois
        MapaRuas.posicaoParaTeste(latCarro + 0.0002, lonCarro, 4.0)
        assertTrue(v1 === MapaRuas.vista(app))
        var v2 = v1
        val ate = System.currentTimeMillis() + 5_000L
        while (v2 === v1 && System.currentTimeMillis() < ate) {
            Thread.sleep(20)
            v2 = MapaRuas.vista(app)
        }
        assertTrue("a vista nova não chegou", v2 !== v1)
        assertNull(v2.status)
        // as vias na ordem do desenho: as menores primeiro
        val classes = v2.paraDesenhar.map { it.classe }
        assertEquals(classes.sortedDescending(), classes)
    }

    /** v110 (auditoria EST-11): o trânsito só dos pedaços no caminho (200 m para cada lado), nunca fora da vista. */
    @Test
    fun transitoSoNoCaminho() {
        var menor = 0
        for (i in 0 until 24) {
            val lon = MapaRuas.lonDe(mx(i * 100.0))
            val todos = MapaRuas.pedacosDaVista(lat0, lon, 0.0)
            val caminho = MapaRuas.pedacosDaVista(lat0, lon, 0.0, lado = MapaRuas.TRANSITO_LADO_M)
            assertTrue(todos.containsAll(caminho))
            assertTrue(caminho.isNotEmpty())
            if (caminho.size < todos.size) menor++
        }
        assertTrue("o caminho nunca foi menor que a vista", menor > 0)
    }

    // ---------- as telas ----------

    private fun dados(vista: MapaRuas.Vista?, speed: Int = 52, limit: Int? = 60, cena: Cena? = Cena(speed = 52.0)) = EstradaData(
        clock = "17:20", outside = 31, speed = speed, stale = false, gear = "D", engineOn = false, rpm = null, ev = true,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = List(4) { 240 }, tyreAlerts = List(4) { false },
        homeKm = 12, range = 644, limit = limit, limitSource = "mapa", scene = cena, modoMapa = true, mapa = vista,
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

    /** O carro cabe na faixa dele e fica no meio dela. */
    private fun confereCarro(v: EstradaView) {
        val cena = v.cenaParaTeste
        assertTrue("carro ${cena.lastCarPx} na faixa ${cena.lastLanePx}", cena.lastCarPx <= cena.lastLanePx)
        assertEquals(cena.lastLaneCx, cena.lastCarCx, 1f)
    }

    @Test
    fun mapa3dDeitado() {
        val c = cidade()
        val vista = MapaRuas.montarVista(latCarro, lonCarro, 4.0, c.vias, c.fluxos)
        val v = render("48-aba-estrada-mapa3d", 1280, 492, dados(vista))
        val desc = v.contentDescription.toString()
        assertTrue(desc, desc.contains("na Av. das Palmeiras, curva à direita em 300 m, em 400 m: lento"))
        confereCarro(v)
    }

    @Test
    fun mapa3dEmPe() {
        val c = cidade()
        val vista = MapaRuas.montarVista(latCarro, lonCarro, 4.0, c.vias, c.fluxos)
        val v = render("49-aba-estrada-mapa3d-em-pe", 720, 1052, dados(vista, speed = 48, cena = Cena(speed = 48.0, flash = 4)))
        confereCarro(v)
    }

    @Test
    fun mapa3dMaoUnica() {
        // numa mão única, a faixa do carro fica no meio da via
        val c = cidade(graus = 0, maoUnica = true)
        val vista = MapaRuas.montarVista(latCarro, lonCarro, 4.0, c.vias, c.fluxos)
        assertTrue(vista.nossa?.maoUnica == true)
        val v = render("50-aba-estrada-mapa3d-mao-unica", 1280, 492, dados(vista, speed = 38, limit = 40))
        confereCarro(v)
    }

    @Test
    fun mapa3dSemAChave() {
        val v = render("51-aba-estrada-mapa3d-sem-chave", 1280, 492, dados(MapaRuas.Vista(MapaRuas.SEM_CHAVE)))
        assertTrue(v.contentDescription.toString().endsWith("mapa: " + MapaRuas.SEM_CHAVE))
        confereCarro(v)
    }

    /** A tela do painel no tamanho de verdade do painel do King: 1280 x 480 com densidade 2 (320 dpi). */
    @Test
    @RoboConfig(qualifiers = "w640dp-h240dp-land-xhdpi")
    fun painelDoKing() {
        val v = PainelView(app).apply { live = false }
        val cena = Cena(speed = 104.0, accColor = 4, accSet = 115, accGap = 3, accLead = 5, leftLine = 1, rightLine = 1)
        v.show(dados(null, speed = 104, limit = 110, cena = cena).let {
            EstradaData(
                clock = it.clock, outside = it.outside, speed = it.speed, stale = false, gear = "D", engineOn = false, rpm = null,
                ev = true, fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = List(4) { 240 },
                tyreAlerts = List(4) { false }, homeKm = null, range = null, limit = 110, limitSource = "mapa", scene = cena,
            )
        })
        val w = 1280
        val h = 480
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "52-painel-1280x480-320dpi.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertEquals(2f, app.resources.displayMetrics.density)
        assertEquals("Painel: 104 km/h, máxima 110, ACC 115, carro à frente: distância segura, marcha D", v.contentDescription)
    }
}
