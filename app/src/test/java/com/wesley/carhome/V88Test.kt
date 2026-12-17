package com.wesley.carhome

import android.app.Application
import com.wesley.carhome.fakecar.FakeCar
import com.wesley.carhome.fakecar.FakeEventValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * v88, pelo registro de 14/12, 12h59 (a primeira captura do ACC): as setas, o freio e os pedais a cada segundo, as
 * funções por número (faixas, ponto cego, volante) pelo get genérico, e os valores que mudam o tempo todo calados.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V88Test {
    private val fake = "com.wesley.carhome.fakecar."
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        FakeCar.reset()
    }

    private fun bus() = CarBus(CarContext(app), fake)

    private fun values(r: JSONObject): Map<String, String> {
        val o = r.getJSONObject("valores")
        return o.keys().asSequence().associateWith { o.getString(it) }
    }

    @Test
    fun setasFreioEFuncoesPorNumeroACadaSegundo() {
        FakeCar.speed = 90.0
        FakeCar.turnRight = 1
        FakeCar.brake = 30
        FakeCar.features[828375052] = 2
        FakeCar.features[300941320] = -45
        FakeCar.features[828375100] = 7
        val v = values(bus().handle(listOf("acc")))
        assertEquals("2", v["light.getTurnLightState"])
        assertEquals("1", v["light.getStopLightState"])
        assertEquals("30", v["speed.getBrakeDeepness"])
        assertEquals("0", v["speed.getAccelerateDeepness"])
        // v89: pedido como int (como Integer o carro devolve "falhou"), e só o número
        assertEquals("2", v["id.ADAS_LEFT_LINE_TRACKING_STATUS"])
        assertEquals("-45", v["id.BODYWORK_STEERING_WHEEL_ANGEL"])
        // do rodízio: esta central de mentira só tem uma, então vem já na primeira leitura
        assertEquals("7", v["id.ADAS_ESP_STATE"])
        // a seta pela luz (getLightStatus) vinha sempre 0 no carro: saiu
        assertFalse(v.keys.any { it.startsWith("light.getLightStatus") })
        // nome que esta central não tem: nada
        assertFalse(v.containsKey("id.ADAS_BSD_STATE_HAL"))
        assertTrue(FakeCar.calls.none { it.startsWith("set") })
    }

    @Test
    fun rodizioPassaPorTodas() {
        // com mais nomes que o rodízio por leitura, cada um aparece em alguma das próximas leituras
        val b = bus()
        val seen = HashSet<String>()
        repeat(6) { seen += values(b.handle(listOf("acc"))).keys.filter { it.startsWith("id.") } }
        assertTrue(seen.toString(), seen.containsAll(listOf("id.ADAS_LEFT_LINE_TRACKING_STATUS", "id.BODYWORK_STEERING_WHEEL_ANGEL", "id.ADAS_ESP_STATE")))
    }

    @Test
    fun catalogoTrazALeituraPorNumero() {
        FakeCar.features[828375054] = 1
        FakeCar.features[828375052] = 2
        val cat = bus().handle(listOf("acc_catalogo")).getString("texto")
        // a sondagem vem no começo (a v88 ficou cortada no fim)
        assertTrue(cat, cat.startsWith("# leitura por número"))
        assertTrue(cat, cat.contains("controle ADAS_LKS_MODE=828375054 (adas.getLKSMode=2): int=1 Integer=-2147482648"))
        assertTrue(cat, cat.contains("ADAS_LEFT_LINE_TRACKING_STATUS=828375052: int=2 Integer=-2147482648"))
        assertTrue(cat, cat.contains("ADAS_BSD_STATE_HAL: não existe"))
        assertTrue(cat, cat.contains("classe BYDAutoEventValue: não existe"))
        assertTrue(cat, cat.contains("# instrument"))
        assertTrue(FakeCar.calls.none { it.startsWith("set") })
    }

    @Test
    fun respostaCurta() {
        assertEquals("{}", AccLeitor.compact(FakeEventValue(0, 0.0, 99L)))
        assertEquals("{doubleValue=2.5}", AccLeitor.compact(FakeEventValue(0, 2.5, 99L)))
        assertEquals("5", AccLeitor.compact(5))
        assertEquals("null", AccLeitor.compact(null))
    }

    @Test
    fun valorQueMudaOTempoTodoDeixaDeIrACadaSegundo() {
        val s = AccSessao()
        s.onReading("t0", 100.0, "D", mapOf("sensor.x" to "0", "instrument.get2in1AccDistance" to "6"), 40)
        var quieted = -1
        for (i in 1..45) {
            val lines = s.onReading("t$i", 100.0, "D", mapOf("sensor.x" to "$i", "instrument.get2in1AccDistance" to "6"), 40)
            if (lines.any { it.contains("deixam de ir a cada segundo: sensor.x") }) quieted = i
            if (i > 40) assertTrue(lines.toString(), lines.isEmpty())
        }
        assertEquals(AccSessao.MUTE_CHANGES, quieted)
        assertTrue(s.muted.contains("sensor.x"))
        // o resto continua indo
        val other = s.onReading("t46", 100.0, "D", mapOf("sensor.x" to "99", "instrument.get2in1AccDistance" to "2"), 40)
        assertEquals(listOf("t46 100 km/h D | instrument.get2in1AccDistance: 6 -> 2"), other)
        assertTrue(s.summary("teste").contains("1 calados"))
    }

    @Test
    fun acelerometroEVelocidadeNaoPassamAserLidosACadaSegundo() {
        val s = AccSessao()
        s.onFull("t1", "sensor", mapOf("sensor.getSensorAxValue" to "x01", "sensor.getSlope" to "0", "sensor.getYaw" to "0"))
        s.onFull("t2", "sensor", mapOf("sensor.getSensorAxValue" to "x02", "sensor.getSlope" to "2", "sensor.getYaw" to "3"))
        s.onFull("t3", "speed", mapOf("speed.getCurrentSpeed" to "35"))
        s.onFull("t4", "speed", mapOf("speed.getCurrentSpeed" to "110"))
        assertEquals(setOf("sensor.getYaw"), s.watch)
    }
}
