package com.wesley.carhome

import android.app.Application
import com.wesley.carhome.fakecar.FakeCar
import org.json.JSONObject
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
 * v87: a leitura do ACC e dos sensores pelo ajudante (só leitura, contra o carro de mentira) e a captura com o carro
 * andando (o arquivo só com o que muda, o que passa a ser lido a cada segundo, a marca falada).
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V87Test {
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
    fun accLeOAccSemMandarNada() {
        FakeCar.speed = 87.0
        val r = bus().handle(listOf("acc"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        val v = values(r)
        assertEquals("110", v["instrument.getAccCruisingSpeed"])
        assertEquals("3", v["instrument.get2in1AccDistance"])
        assertEquals("0", v["instrument.getLaneLineState"])
        // v89: as chaves de ajuste da assistência não vão a cada segundo (nunca mudaram dirigindo), só na leitura completa
        assertFalse(v.keys.any { it.startsWith("adas.") })
        // o que não é do ACC no painel não entra a cada segundo; o de telefone nunca entra
        assertFalse(v.containsKey("instrument.getBatteryPercent"))
        assertFalse(v.keys.any { it.contains("Call") })
        // andando a 87 km/h os sensores de estacionamento não são lidos
        assertFalse(v.keys.any { it.startsWith("radar.") })
        // velocidade e marcha vêm junto, como no painel
        assertEquals(87.0, r.getDouble("velocidade"), 0.01)
        // nada de set, nada com argumento
        assertTrue(FakeCar.calls.toString(), FakeCar.calls.none { it.startsWith("set") })
        assertFalse(v.containsKey("instrument.getLineValue"))
    }

    @Test
    fun leituraCompletaDaAssistencia() {
        val v = values(bus().handle(listOf("acc_tudo", "adas")))
        assertEquals("0", v["adas.getTJAState"])
        assertEquals("2", v["adas.getLKSMode"])
        assertEquals("false", v["adas.getActive"])
        assertEquals("!IllegalStateException", v["adas.getBroken"])
        // a lista vai separada por espaço e com até 3 casas (no registro sem dados pessoais, "1,2345" viraria coordenada)
        assertEquals("[1.5 12.346]", v["adas.getCSTData"])
        assertEquals("Hint{code=0 text=\"faixa\"}", v["adas.getInterActiveHint"])
        assertEquals("[1 2 3]", v["adas.getAllStatus"])
        assertTrue(FakeCar.calls.none { it.startsWith("set") })
    }

    @Test
    fun sensoresDeEstacionamentoSoDevagar() {
        FakeCar.speed = 6.0
        FakeCar.radar = intArrayOf(50, 150, 150, 60)
        val v = values(bus().handle(listOf("acc")))
        assertEquals("[50 150 150 60]", v["radar.getAllRadarDistance"])
        assertEquals("[3 1 1 3]", v["radar.getAllRadarProbeStates"])
        assertFalse(v.containsKey("radar.getAllRadarObstacleDistances"))
        assertFalse(v.containsKey("radar.getRadarManufacture"))
        assertFalse(v.containsKey("radar.getAllStatus"))
    }

    @Test
    fun accLeTambemOsPedidosSoSeForemDeLeitura() {
        val r = bus().handle(
            listOf("acc", "instrument.getBatteryPercent", "instrument.getLineValue", "instrument.setAccTarget", "location.getLocationLongitudeLatitudeValue", "bodywork.getPowerLevel", "semponto"),
        )
        val v = values(r)
        assertEquals("44", v["instrument.getBatteryPercent"])
        assertFalse(v.containsKey("instrument.getLineValue"))
        assertFalse(v.containsKey("instrument.setAccTarget"))
        assertFalse(v.keys.any { it.startsWith("location.") || it.startsWith("bodywork.") })
        assertTrue(FakeCar.calls.none { it.startsWith("set") })
    }

    @Test
    fun leituraCompletaECatalogo() {
        val b = bus()
        val all = b.handle(listOf("acc_tudo", "instrument"))
        assertTrue(all.toString(), all.getBoolean("ok"))
        val v = values(all)
        assertEquals("44", v["instrument.getBatteryPercent"])
        assertFalse(v.keys.any { it.contains("Call") || it.contains("LineValue") || it.contains("Instance") })
        assertFalse(b.handle(listOf("acc_tudo", "location")).getBoolean("ok"))
        assertFalse(b.handle(listOf("acc_tudo", "bodywork")).getBoolean("ok"))

        val cat = b.handle(listOf("acc_catalogo")).getString("texto")
        assertTrue(cat, cat.contains("# instrument"))
        assertTrue(cat, cat.contains("ACC_STATE_ON=1"))
        assertTrue(cat, cat.contains("getLineValue(int):int"))
        assertTrue(cat, cat.contains("Adas.ADAS_ACC_TARGET_DISTANCE=1342177300"))
        assertTrue(cat, cat.contains("# sensor: não existe"))
        assertTrue(FakeCar.calls.none { it.startsWith("set") })
    }

    @Test
    fun valoresEmTextoSempreIguais() {
        assertEquals("[3 1200]", AccLeitor.show(intArrayOf(3, 1200)))
        assertEquals("12.346", AccLeitor.show(12.34567))
        assertEquals("80", AccLeitor.show(80.0))
        assertEquals("\"<oculto>\"", AccLeitor.show("LGXC16AF1N0012345"))
        assertEquals("null", AccLeitor.show(null))
        // um objeto sem campos públicos: o texto dele, sem o endereço na memória (mudaria a cada leitura)
        val o = object : Any() {
            override fun toString() = "Valor@1a2b3c4d"
        }
        assertEquals("Valor", AccLeitor.show(o))
    }

    @Test
    fun capturaGravaSoOQueMuda() {
        val s = AccSessao()
        val first = s.onReading("10:00:01.0", 80.4, "D", mapOf("instrument.getAccCruisingSpeed" to "110", "adas.getTJAState" to "0"), 50)
        assertTrue(first.toString(), first[0].startsWith("10:00:01.0 80 km/h D | valores no começo (2)"))
        assertTrue(first.toString(), first.any { it.contains("instrument: getAccCruisingSpeed=110") })
        assertTrue(s.onReading("10:00:02.0", 80.0, "D", mapOf("instrument.getAccCruisingSpeed" to "110", "adas.getTJAState" to "0"), 50).isEmpty())
        val change = s.onReading("10:00:03.0", 81.0, "D", mapOf("instrument.getAccCruisingSpeed" to "100", "adas.getTJAState" to "0", "radar.getAllRadarObstacleDistances" to "[255 800]"), 60)
        assertEquals(
            listOf("10:00:03.0 81 km/h D | instrument.getAccCruisingSpeed: 110 -> 100; radar.getAllRadarObstacleDistances = [255 800] (novo)"),
            change,
        )
        // um valor que não veio nesta leitura (sensores acima de 20 km/h) não conta como mudança
        assertTrue(s.onReading("10:00:04.0", 90.0, "D", mapOf("instrument.getAccCruisingSpeed" to "100"), 40).isEmpty())
        assertEquals(4, s.readings)
        assertEquals(1, s.changeLines)
        assertTrue(s.mark("10:00:05.0", "carro na frente").endsWith("MARCA: \"carro na frente\""))
        assertTrue(s.end("14/12 10:01:00", "parado em P").contains("4 leituras, 1 com mudança, 1 marcas"))
    }

    @Test
    fun oQueMudaNaLeituraCompletaPassaASerLidoACadaSegundo() {
        val s = AccSessao()
        s.onReading("10:00:01.0", 80.0, "D", mapOf("instrument.getAccCruisingSpeed" to "110"), 50)
        val first = s.onFull("10:01:00.0", "sensor", mapOf("sensor.getYawRate" to "0", "sensor.getCurrentJourneyDriveTime" to "10", "sensor.getX" to "1"))
        assertTrue(first[0], first[0].contains("leitura completa de sensor (3)"))
        assertTrue(s.watch.isEmpty())
        val later = s.onFull("10:11:00.0", "sensor", mapOf("sensor.getYawRate" to "12", "sensor.getCurrentJourneyDriveTime" to "20", "sensor.getX" to "1"))
        assertTrue(later.toString(), later[0].contains("sensor.getYawRate: 0 -> 12"))
        assertEquals(setOf("sensor.getYawRate"), s.watch)
        assertTrue(later.last(), later.last().contains("passam a ser lidos a cada segundo: sensor.getYawRate"))
        // o que já é lido a cada segundo não entra de novo
        s.onFull("10:21:00.0", "instrument", mapOf("instrument.getAccCruisingSpeed" to "110"))
        s.onFull("10:31:00.0", "instrument", mapOf("instrument.getAccCruisingSpeed" to "90"))
        assertEquals(setOf("sensor.getYawRate"), s.watch)
    }

    @Test
    fun ritmoCaiComOCarroPesado() {
        val s = AccSessao()
        repeat(4) { s.onReading("t", 50.0, "D", mapOf("a.b" to "$it"), 500) }
        assertFalse(s.heavy(300))
        s.onReading("t", 50.0, "D", mapOf("a.b" to "x"), 500)
        assertTrue(s.heavy(300))
        repeat(10) { s.onReading("t", 50.0, "D", mapOf("a.b" to "y$it"), 40) }
        assertFalse(s.heavy(300))
    }

    @Test
    fun marcaFalada() {
        assertEquals("carro na frente", AccCaptura.markText("marca carro na frente"))
        assertEquals("troquei de faixa", AccCaptura.markText("Jarvis, marca: troquei de faixa"))
        assertEquals("(sem texto)", AccCaptura.markText("marcar"))
        assertNull(AccCaptura.markText("marcação de consulta amanhã"))
        assertNull(AccCaptura.markText("abre o portão"))
        // sem a captura rodando, a fala segue o caminho de sempre
        assertNull(AccCaptura.mark(app, "marca carro na frente"))
    }

    @Test
    fun horaDaCapturaComoADoRegistro() {
        assertTrue(Registro.clockText().matches(Regex("\\d{2}:\\d{2}:\\d{2}\\.\\d")))
        assertTrue(Registro.clockText("dd/MM HH:mm:ss").matches(Regex("\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2}")))
    }

    /** v107 (auditoria EST-08): a captura do ACC vem desligada; liga nas Configurações para investigar. */
    @Test
    fun capturaDesligadaPorPadrao() {
        val cfg = Config(app)
        assertFalse(cfg.accCapture)
        cfg.accCapture = true
        assertTrue(Config(app).accCapture)
        cfg.accCapture = false
    }
}
