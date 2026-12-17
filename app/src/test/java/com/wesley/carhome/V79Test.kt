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
import kotlin.math.cos
import org.robolectric.annotation.Config as RoboConfig

/** Versão 79: a plaquinha de velocidade máxima (pelo mapa aberto e pela tela do Waze). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V79Test {
    // um lugar de mentira (não é de ninguém): as vias são desenhadas em metros a partir dele
    private val lat0 = 1.5
    private val lon0 = 2.5
    private val kx = 111_320.0 * cos(Math.toRadians(lat0))
    private val ky = 110_540.0

    private fun way(id: Long, pts: List<Pair<Double, Double>>, max: Int? = null, fwd: Int? = null, bwd: Int? = null, oneway: Int = 0) =
        Limite.Way(
            id, "primary", max, fwd, bwd, oneway,
            DoubleArray(pts.size) { lat0 + pts[it].second / ky },
            DoubleArray(pts.size) { lon0 + pts[it].first / kx },
        )

    private fun lat(y: Double) = lat0 + y / ky
    private fun lon(x: Double) = lon0 + x / kx

    /**
     * Uma rodovia de pista dupla no sentido norte-sul (a pista que sobe, a 10 m para o leste, com 110; a que desce, a 10 m
     * para o oeste, com 80), uma rua de mão dupla de oeste para leste com limite diferente em cada sentido (60 indo para o
     * leste, 40 voltando), uma paralela a 6 m dela com 70 e uma rua sem limite cadastrado.
     */
    private fun area() = Limite.Area(
        lat0, lon0, 1000,
        listOf(
            way(1, listOf(10.0 to -500.0, 10.0 to 500.0), max = 110, oneway = 1),
            way(2, listOf(-10.0 to 500.0, -10.0 to -500.0), max = 80, oneway = 1),
            way(3, listOf(-500.0 to 300.0, 500.0 to 300.0), fwd = 60, bwd = 40),
            way(4, listOf(-500.0 to 306.0, 500.0 to 306.0), max = 70),
            way(5, listOf(-500.0 to -300.0, 500.0 to -300.0)),
        ),
        0L,
    )

    @Test
    fun limiteDoMapaPeloRumo() {
        val a = area()
        // subindo pela pista da direita
        assertEquals(110, Limite.match(a, lat(0.0), lon(8.0), 0.0, 30.0, null)!!.limit)
        // entre as duas pistas, mais perto da que desce, mas andando para o norte: é a que sobe
        val m = Limite.match(a, lat(0.0), lon(-2.0), 0.0, 30.0, null)!!
        assertEquals(1L, m.way.id)
        assertEquals(110, m.limit)
        // descendo pela outra pista
        assertEquals(80, Limite.match(a, lat(0.0), lon(-9.0), 180.0, 30.0, null)!!.limit)
        // a rua de mão dupla: 60 indo para o leste, 40 voltando; parado (sem rumo), nenhum dos dois
        assertEquals(60, Limite.match(a, lat(302.0), lon(100.0), 90.0, 30.0, null)!!.limit)
        assertEquals(40, Limite.match(a, lat(302.0), lon(100.0), 270.0, 30.0, null)!!.limit)
        assertNull(Limite.match(a, lat(302.0), lon(100.0), null, 30.0, null)!!.limit)
        // a rua sem limite cadastrado: acha a rua, mas sem número (a plaquinha some)
        val none = Limite.match(a, lat(-301.0), lon(100.0), 90.0, 30.0, null)!!
        assertEquals(5L, none.way.id)
        assertNull(none.limit)
        // longe de tudo
        assertNull(Limite.match(a, lat(100.0), lon(200.0), 90.0, 30.0, null))
    }

    @Test
    fun ficaNaViaDeAntesQuandoEmpata() {
        val a = area()
        // a 3,5 m da rua de 60 e a 2,5 m da paralela de 70: sem via antes, a mais perto; vindo da de 60, continua nela
        assertEquals(4L, Limite.match(a, lat(303.5), lon(100.0), 90.0, 30.0, null)!!.way.id)
        assertEquals(3L, Limite.match(a, lat(303.5), lon(100.0), 90.0, 30.0, 3L)!!.way.id)
        assertEquals(0.0, Limite.angleDiff(10.0, 10.0), 0.001)
        assertEquals(20.0, Limite.angleDiff(350.0, 10.0), 0.001)
        assertEquals(180.0, Limite.angleDiff(0.0, 180.0), 0.001)
    }

    @Test
    fun lerOLimiteCadastrado() {
        assertEquals(80, Limite.parseMaxspeed("80"))
        assertEquals(60, Limite.parseMaxspeed(" 60 km/h "))
        assertEquals(80, Limite.parseMaxspeed("50 mph"))
        assertNull(Limite.parseMaxspeed("BR:urban"))
        assertNull(Limite.parseMaxspeed("none"))
        assertNull(Limite.parseMaxspeed("signals"))
        assertNull(Limite.parseMaxspeed("60;80"))
        assertNull(Limite.parseMaxspeed("999"))
        assertNull(Limite.parseMaxspeed(""))
        assertNull(Limite.parseMaxspeed(null))

        val json = """
            {"elements":[
             {"type":"way","id":1,"tags":{"highway":"primary","maxspeed":"60","oneway":"yes"},"geometry":[{"lat":1.5,"lon":2.5},{"lat":1.501,"lon":2.5}]},
             {"type":"way","id":2,"tags":{"highway":"motorway","maxspeed":"50 mph"},"geometry":[{"lat":1.5,"lon":2.5},{"lat":1.5,"lon":2.501}]},
             {"type":"way","id":3,"tags":{"highway":"residential","junction":"roundabout","maxspeed":"BR:urban"},"geometry":[{"lat":1.5,"lon":2.5},{"lat":1.5001,"lon":2.5001}]},
             {"type":"way","id":4,"tags":{"highway":"secondary","oneway":"-1","maxspeed:forward":"80","maxspeed:backward":"60"},"geometry":[{"lat":1.5,"lon":2.5},{"lat":1.5,"lon":2.5002}]},
             {"type":"way","id":5,"tags":{"highway":"tertiary"},"geometry":[{"lat":1.5,"lon":2.5}]},
             {"type":"node","id":6,"lat":1.5,"lon":2.5}
            ]}
        """.trimIndent()
        val ways = Limite.parseWays(json)
        assertEquals(listOf(1L, 2L, 3L, 4L), ways.map { it.id })
        assertEquals(60, ways[0].maxspeed)
        assertEquals(1, ways[0].oneway)
        // rodovia (motorway) é mão única mesmo sem dizer
        assertEquals(1, ways[1].oneway)
        assertEquals(80, ways[1].maxspeed)
        // rotatória: mão única; "BR:urban" não é número
        assertEquals(1, ways[2].oneway)
        assertNull(ways[2].maxspeed)
        assertEquals(-1, ways[3].oneway)
        assertEquals(80, ways[3].forward)
        assertEquals(60, ways[3].backward)
        assertEquals(2, ways[3].lat.size)
        assertTrue(Limite.parseWays("""{"elements":[]}""").isEmpty())
    }

    @Test
    fun lerOLimiteNaTelaDoWaze() {
        // pelo id da view (ou de um pai) que fala de limite
        assertEquals(80, Limite.wazeLimit(listOf(Limite.Node("speedometer/current_speed", "72", ""), Limite.Node("speedometer/speed_limit/value", "80", ""))))
        assertEquals(60, Limite.wazeLimit(listOf(Limite.Node("speedLimitView", "", "60"))))
        // pela descrição de acessibilidade
        assertEquals(110, Limite.wazeLimit(listOf(Limite.Node("", "", "Limite de velocidade 110"))))
        // a velocidade do carro e o tempo de viagem não são limite
        assertNull(Limite.wazeLimit(listOf(Limite.Node("speedometer/current_speed", "72", ""), Limite.Node("eta", "18 min", ""))))
        assertNull(Limite.wazeLimit(emptyList()))
        // no registro, só ids e números (sem nome de rua)
        val sample = Limite.wazeSample(
            listOf(
                Limite.Node("speedometer/current_speed", "72", ""),
                Limite.Node("street_name", "Rua 7 de Setembro", ""),
                Limite.Node("", "Avenida Brasil, 100", ""),
                Limite.Node("eta/eta_minutes", "18", ""),
            ),
        )
        assertEquals("speedometer/current_speed=72, eta/eta_minutes=18", sample)
        assertFalse(sample.contains("Rua"))
        assertEquals("nenhum", Limite.wazeSample(emptyList()))
    }

    @Test
    fun passouDoLimiteComFolga() {
        // o painel do carro marca uns 2 a 3 km/h acima da velocidade real
        assertFalse(Limite.over(82, 80))
        assertTrue(Limite.over(83, 80))
        assertFalse(Limite.over(null, 80))
        assertFalse(Limite.over(120, null))
    }

    @Test
    fun quandoBaixarOMapa() {
        assertEquals(600, Limite.radiusFor(0.0))
        assertEquals(1500, Limite.radiusFor(100.0))
        assertEquals(2000, Limite.radiusFor(150.0))
        val a = Limite.Area(lat0, lon0, 1500, emptyList(), 0L)
        assertTrue(Limite.needsFetch(null, lat0, lon0, 0.0))
        assertFalse(Limite.needsFetch(a, lat(500.0), lon0, 100.0))
        // a 100 km/h a folga é de ~694 m: a 900 m do centro (de 1.500) já baixa de novo
        assertTrue(Limite.needsFetch(a, lat(900.0), lon0, 100.0))
        assertFalse(Limite.needsFetch(a, lat(900.0), lon0, 20.0))
    }

    @Test
    fun oDoWazeVemPrimeiro() {
        Limite.reset()
        assertNull(Limite.sign())
        Limite.setForTest(map = 60, waze = 80)
        assertEquals(80, Limite.sign()!!.kmh)
        assertEquals("Waze", Limite.sign()!!.source)
        Limite.setForTest(map = 60, waze = null)
        assertEquals(60, Limite.sign()!!.kmh)
        assertEquals("mapa", Limite.sign()!!.source)
        Limite.setForTest(map = null, waze = null)
        assertNull(Limite.sign())
        assertNotNull(CarLocation.rateText(CarLocation.FAST_MS))
        assertEquals("plaquinha de velocidade na tela: GPS a cada 2 s", CarLocation.rateText(CarLocation.FAST_MS))
        Limite.reset()
    }
}
