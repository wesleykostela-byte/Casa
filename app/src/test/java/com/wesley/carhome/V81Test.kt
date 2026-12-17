package com.wesley.carhome

import android.app.Application
import org.json.JSONObject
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.Base64
import kotlin.math.cos
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 81 (viagem de 13/12, volta de Cuiabá): a autonomia sem a bateria da tomada contada como gasolina, com a
 * distância de casa pela rota e folga de 10%; e o mapa de velocidades guardado no carro.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V81Test {
    /** v91: estes testes contam 0,48 L por ponto do ponteiro (a conta de antes da bomba, [Tanque]). */
    @org.junit.Before
    fun litrosPorPontoDeAntes() {
        Tanque.forTest(0.48, 0.48)
    }

    @org.junit.After
    fun litrosPorPontoDeVolta() {
        Tanque.forgetForTest()
    }

    private lateinit var app: Application
    private var wall = 0L

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Viagem.init(app)
        Viagem.reset(app)
        Viagem.forgetMemory()
        wall = java.util.Calendar.getInstance().apply { set(2026, 11, 13, 7, 15, 0) }.timeInMillis
    }

    private fun read(
        secs: Long, on: Boolean = true, speed: Double = 0.0, odo: Int? = null, fuel: Int? = null, battery: Double? = null, evRange: Int? = null,
    ) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(secs))
        wall += secs * 1000
        val o = JSONObject().put("energia", if (on) 3 else 0).put("velocidade", speed)
        odo?.let { o.put("hodometro", it) }
        fuel?.let { o.put("tanque", it) }
        battery?.let { o.put("bateria", it) }
        evRange?.let { o.put("autonomia_eletrica", it) }
        Viagem.onReading(app, CarState(o), full = odo != null || fuel != null || battery != null, now = wall)
    }

    // ---------- a autonomia ----------

    /** O dia 13/12 refeito: 263 km, tanque de 75% para 53% e a bateria da tomada de 82% para 31%. */
    @Test
    fun bateriaDaTomadaNaoViraGasolina() {
        // v85: leituras de minuto em minuto, como no carro (o hodômetro não pula 99 km em 20 s, e o tanque desce aos poucos)
        var odo = 11201
        fun fuelAt(o: Int) = 75 - Math.round(22.0 * (o - 11201) / 263).toInt()
        fun driveTo(target: Int, battery: Double, evRange: Int) {
            while (odo < target) {
                odo = minOf(target, odo + 2)
                val last = odo == target
                read(60, speed = 120.0, odo = odo, fuel = fuelAt(odo), battery = if (last) battery else null, evRange = if (last) evRange else null)
            }
        }
        read(0, speed = 120.0, odo = 11201, fuel = 75, battery = 82.0, evRange = 80)
        driveTo(11300, 60.0, 50)
        driveTo(11464, 31.0, 10)
        val t = Viagem.current(app)!!
        assertEquals(263.0, t.km, 0.001)
        assertEquals(51.0, t.batUsedPct, 0.001)
        // km por ponto pela autonomia elétrica da BYD acima da reserva de 20%: 80/62, 50/40 e 10/11, suavizado
        assertEquals(1.2076, t.kmPerPct!!, 0.001)
        assertEquals(263.0 - 51.0 * 1.2076, t.fuelKm, 0.1)
        val r = Consumo.compute(emptyList(), t)
        // só a gasolina: uns 19 km/l (a conta da v76 dava 25, com a bateria junto)
        assertEquals(19.1, r.hevKmL!!, 0.1)
        assertEquals(24.9, r.overallKmL!!, 0.1)
        assertNull(Viagem.kmPerPct(25.0, 5))
        assertNull(Viagem.kmPerPct(80.0, null))
        assertEquals(1.25, Viagem.kmPerPct(60.0, 50)!!, 0.001)
    }

    @Test
    fun cargaNaTomadaComOCarroDesligadoNaoConta() {
        read(0, speed = 40.0, odo = 1000, fuel = 60, battery = 50.0, evRange = 36)
        read(20, speed = 40.0, odo = 1010, fuel = 60, battery = 42.0, evRange = 26)
        read(20, on = false)
        // duas horas na tomada (menos de 6 horas: a mesma viagem)
        read(2 * 3600, speed = 0.0, odo = 1010, fuel = 60, battery = 90.0, evRange = 84)
        read(20, speed = 40.0, odo = 1020, fuel = 60, battery = 85.0, evRange = 78)
        assertEquals(13.0, Viagem.current(app)!!.batUsedPct, 0.001)
        // sem a leitura de desligado (o app fechado junto com o carro): mais de 5 minutos sem leitura também recomeça
        read(3600, speed = 0.0, odo = 1020, fuel = 60, battery = 95.0, evRange = 90)
        read(20, speed = 40.0, odo = 1030, fuel = 60, battery = 92.0, evRange = 86)
        assertEquals(16.0, Viagem.current(app)!!.batUsedPct, 0.001)
    }

    @Test
    fun tanqueSemMedicaoEFolgaDeDezPorCento() {
        // 400 km, 380 pagos pela gasolina, 20 L: 19 km/l
        val real = Consumo.compute(listOf(Consumo.Rec(0L, 400.0, 380.0, 20.0)), null)
        val t = Autonomia.tank(53, real)!!
        assertEquals(483, t.km)
        assertTrue(t.measured)
        // sem medição: 16 km/l de estrada, marcado como estimado (antes: a autonomia da BYD)
        val est = Autonomia.tank(75, null)!!
        assertEquals(576, est.km)
        assertFalse(est.measured)
        assertNull(Autonomia.tank(null, real))
        // "dá" só com 10% de folga (no mínimo 20 km)
        assertEquals(20, Autonomia.margin(150))
        assertEquals(70, Autonomia.margin(700))
        assertEquals(Autonomia.State.OK, Autonomia.state(780, 700))
        assertEquals(Autonomia.State.TIGHT, Autonomia.state(720, 700))
        assertEquals(Autonomia.State.TIGHT, Autonomia.state(700, 700))
        assertEquals(Autonomia.State.SHORT, Autonomia.state(650, 700))
        // a saída de Cuiabá refeita: 36 L a 19 km/l mais 60 km de bateria, para 700 km: no limite (a tela dizia 280 de sobra)
        val c = Autonomia.Calc(Autonomia.tank(75, real), 60, 744, CasaRota.Est(700, true))
        assertEquals(Autonomia.State.TIGHT, c.state)
        assertEquals(
            "tanque 75% (36,0 L) × 19,0 km/l (medido) = 684 km + bateria 60 km; autonomia 744 km; casa a 700 km pela rota; no limite: sobram só 44 km",
            Autonomia.line(c, 75),
        )
        assertEquals(
            "Até em casa são uns 700 km pela estrada. Está no limite: sobram só uns 44 km, melhor abastecer no caminho.",
            Autonomia.spoken(c),
        )
        val short = Autonomia.Calc(Autonomia.tank(53, real), 10, 493, CasaRota.Est(612, false))
        assertEquals(Autonomia.State.SHORT, short.state)
        assertTrue(Autonomia.line(short, 53).endsWith("casa a 612 km (linha reta × 1,3); faltam 119 km"))
        assertTrue(Autonomia.spoken(short)!!.contains("numa estimativa"))
    }

    @Test
    fun rotaDeCasaPeloServicoDeRotas() {
        assertEquals(612345.6, CasaRota.parseMeters("""{"code":"Ok","routes":[{"distance":612345.6,"duration":25000.1}],"waypoints":[]}""")!!, 0.01)
        assertNull(CasaRota.parseMeters("""{"code":"NoRoute","routes":[]}"""))
        assertNull(CasaRota.parseMeters("lixo"))
        assertEquals(1.3028, CasaRota.ratioOf(612.3, 470.0), 0.001)
        // fora do razoável: no máximo 3 vezes a linha reta; perto de casa, a estimativa de sempre
        assertEquals(3.0, CasaRota.ratioOf(100.0, 20.0), 0.001)
        assertEquals(1.0, CasaRota.ratioOf(10.0, 20.0), 0.001)
        assertEquals(1.3, CasaRota.ratioOf(10.0, 0.3), 0.001)
    }

    // ---------- o mapa de velocidades guardado no carro ----------

    /**
     * Um arquivo de verdade do tools/limites.py, feito de um mapa de mentira (perto de 1,4 S / 2,4 L, que não é de
     * ninguém): uma rodovia com 110, uma avenida sem limite que passa para o quadradinho do lado, uma rua com 30 e uma
     * de mão única com 80 na ida e 60 na volta. A rua sem limite e a calçada ficaram de fora.
     */
    private val fixture = "SlZMMQAAAAEAAAGicXe0AAAAAAIACAf5AAAAAAAAADQAAABdAAgH+gAAAAAAAACRAAAALR+LCAAAAAAAAv9jYGBgYWBgSGVkzGNgYGZgUnrA" +
        "wLyy4QI/wwV+EaB4GjOQYGCCiO/lYFgwhxHIT+dhkAOLqp1gYF6bAVQLFMxi+c8QYAMXXCDPAAAR8zXxXAAAAB+LCAAAAAAAAv9jYGBgZGBgSGMGEgxM" +
        "DExKDxiY93IwLJjDCAAwv6C1GgAAAA=="

    @Test
    fun mapaGuardadoNoCarro() {
        val bytes = Base64.getDecoder().decode(fixture)
        assertEquals(1797200000000L to 2, MapaLimites.parseHeader(bytes))
        val idx = MapaLimites.parseIndex(bytes)!!
        assertEquals(setOf(526329, 526330), idx.entries.keys)
        fun tile(id: Int): List<Limite.Way> {
            val e = idx.entries[id]!!
            return MapaLimites.parseTile(bytes.copyOfRange(e.offset.toInt(), e.offset.toInt() + e.length))
        }
        val ways = tile(526329)
        assertEquals(listOf(101L, 102L, 103L, 106L), ways.map { it.id })
        val road = ways[0]
        assertEquals("motorway", road.highway)
        assertEquals(110, road.maxspeed)
        assertEquals(1, road.oneway)
        assertEquals(1.42, road.lat[2], 1e-9)
        assertEquals(2.4001, road.lon[2], 1e-9)
        assertNull(ways[1].maxspeed)
        assertEquals("residential", ways[2].highway)
        assertEquals(30, ways[2].maxspeed)
        assertEquals(-1, ways[3].oneway)
        assertEquals(80, ways[3].forward)
        assertEquals(60, ways[3].backward)
        // a avenida que passa da borda está nos dois quadradinhos
        assertEquals(listOf(102L), tile(526330).map { it.id })
        assertNull(MapaLimites.parseHeader("XXXX0000000000000000".toByteArray()))
        assertNull(MapaLimites.parseIndex(bytes.copyOfRange(0, 30)))

        // o quadradinho de um ponto, e o vizinho junto perto da borda
        assertEquals(526329, MapaLimites.tileId(1.41, 2.41))
        assertEquals(listOf(526329), MapaLimites.tilesAround(1.41, 2.41))
        assertEquals(listOf(526329, 526330), MapaLimites.tilesAround(1.41, 2.4995))
        assertEquals(9, MapaLimites.neighbors(526329).size)

        // com o índice e os quadradinhos na memória: a área pronta e a rodovia com 110 subindo para o norte
        MapaLimites.setForTest(idx, mapOf(526329 to ways, 526330 to tile(526330)))
        val r = MapaLimites.area(app, 1.41, 2.4001)
        assertEquals(MapaLimites.Status.READY, r.status)
        val m = Limite.match(r.area!!, 1.41, 2.40005, 0.0, 30.0, null)!!
        assertEquals(101L, m.way.id)
        assertEquals(110, m.limit)
        // fora do Brasil do arquivo (nenhum quadradinho com via): pronto, sem área
        val none = MapaLimites.area(app, 10.0, 10.0)
        assertEquals(MapaLimites.Status.READY, none.status)
        assertNull(none.area)
        assertNotNull(MapaLimites.status(app))
        MapaLimites.setForTest(null, emptyMap())
    }

    /** Uma rua atravessada (rumo 90° diferente) a 8 m não dá o limite dela; no sentido certo, dá. */
    @Test
    fun ruaAtravessadaNaoDaOLimite() {
        val lat0 = 1.5
        val lon0 = 2.5
        val kx = 111_320.0 * cos(Math.toRadians(lat0))
        val ky = 110_540.0
        fun way(id: Long, pts: List<Pair<Double, Double>>, fwd: Int?, bwd: Int?) = Limite.Way(
            id, "primary", null, fwd, bwd, 0,
            DoubleArray(pts.size) { lat0 + pts[it].second / ky }, DoubleArray(pts.size) { lon0 + pts[it].first / kx },
        )
        val a = Limite.Area(lat0, lon0, 1000, listOf(way(3, listOf(-500.0 to 300.0, 500.0 to 300.0), 60, 40)), 0L)
        // andando para o norte, a 8 m da rua que vai de oeste para leste: não é ela
        assertNull(Limite.match(a, lat0 + 292.0 / ky, lon0 + 100.0 / kx, 0.0, 20.0, null))
        // andando para o leste em cima dela: 60
        assertEquals(60, Limite.match(a, lat0 + 292.0 / ky, lon0 + 100.0 / kx, 90.0, 20.0, null)!!.limit)
    }
}
