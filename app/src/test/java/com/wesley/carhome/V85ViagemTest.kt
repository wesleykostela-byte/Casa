package com.wesley.carhome

import android.app.Application
import android.location.Location
import android.os.SystemClock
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
import java.util.Calendar
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 85 (auditoria de 13/12): a viagem com leituras erradas do carro, a autonomia com posição velha, a semana
 * fechada do resumo, a data da manutenção, a cidade sem o serviço de nomes do Android e a trava do portão.
 * Coordenadas de mentira (perto de 1,5 / 2,5, que não é a casa de ninguém).
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V85ViagemTest {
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
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Viagem.init(app)
        Viagem.forgetMemory()
        CarLocation.netNames = false
    }

    @After
    fun tearDown() {
        // nos testes o Nominatim fica sempre desligado (o padrão já é esse no Robolectric)
        CarLocation.netNames = false
        CarLocation.forgetPlaceForTest()
    }

    private fun at(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0): Long = Calendar.getInstance().apply {
        clear()
        set(y, m - 1, d, h, min, 0)
    }.timeInMillis

    // ---------- hodômetro ----------

    @Test
    fun hodometroComZeroVoltaEPuloNaoEstragaAViagem() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        assertTrue(Viagem.odoStep(t, 11464, mono = 1_000L, sinceOnMs = 0L))
        // zero no meio (o carro sem ler): fica de fora; antes, virava uma viagem de 11 mil km
        assertFalse(Viagem.odoStep(t, 0, 61_000L, minute))
        assertTrue(Viagem.odoStep(t, 11465, 121_000L, minute))
        assertEquals(1.0, t.km, 0.001)
        // voltou: fica de fora (antes recomeçava a conta dali)
        assertFalse(Viagem.odoStep(t, 11400, 181_000L, minute))
        assertEquals(11465, t.odo)
        // pulou mil km em um minuto: fica de fora
        assertFalse(Viagem.odoStep(t, 12465, 241_000L, minute))
        assertEquals(1.0, t.km, 0.001)
        // a leitura certa seguinte entra (3 minutos depois da última aceita: até 17 km)
        assertTrue(Viagem.odoStep(t, 11466, 301_000L, minute))
        assertEquals(2.0, t.km, 0.001)
        // três leituras seguidas iguais confirmam um hodômetro diferente: a conta segue dali, sem o salto
        assertFalse(Viagem.odoStep(t, 11300, 361_000L, minute))
        assertFalse(Viagem.odoStep(t, 11300, 421_000L, minute))
        assertTrue(Viagem.odoStep(t, 11301, 481_000L, minute))
        assertEquals(11301, t.odo)
        assertEquals(2.0, t.km, 0.001)
        // o app reaberto (sem a hora da última leitura): vale o tempo desde a última leitura ligada (1 hora: até 302 km)
        Viagem.forgetMemory()
        assertTrue(Viagem.odoStep(t, 11401, 5_000L, hour))
        assertEquals(102.0, t.km, 0.001)
    }

    @Test
    fun hodometroZeroPelaLeituraDoCarro() {
        var wall = at(2026, 12, 14, 7)
        fun read(secs: Long, odo: Int?, fuel: Int? = null) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(secs))
            wall += secs * 1000
            val o = org.json.JSONObject().put("energia", 3).put("velocidade", 60.0)
            odo?.let { o.put("hodometro", it) }
            fuel?.let { o.put("tanque", it) }
            Viagem.onReading(app, CarState(o), full = true, now = wall)
        }
        Viagem.reset(app)
        read(0, 11464, 53)
        read(60, 0, 0)
        read(60, 11465, 53)
        val t = Viagem.current(app)!!
        assertEquals(1.0, t.km, 0.001)
        assertEquals(53, t.fuel)
        assertEquals(0, t.refuels.size)
        assertEquals(0.0, t.usedPct, 0.001)
        Viagem.reset(app)
    }

    @Test
    fun relogioSemAHoraCertaNaoComecaViagem() {
        Viagem.reset(app)
        val o = org.json.JSONObject().put("energia", 3).put("velocidade", 10.0).put("hodometro", 500)
        // a central acabou de ligar com a data de fábrica
        Viagem.onReading(app, CarState(o), full = true, now = 1_000_000L)
        assertNull(Viagem.current(app))
        Viagem.onReading(app, CarState(o), full = true, now = at(2026, 12, 14, 7))
        assertNotNull(Viagem.current(app))
        Viagem.reset(app)
    }

    // ---------- tanque ----------

    @Test
    fun tanqueQueBalancaNaoViraAbastecimento() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        val t0 = at(2026, 12, 14, 7)
        Viagem.fuelStep(t, 53, t0)
        // 53, 45, 53: o ponteiro balançou numa subida
        Viagem.fuelStep(t, 45, t0 + minute)
        assertEquals(53, t.fuel)
        Viagem.fuelStep(t, 53, t0 + 2 * minute)
        assertEquals(0, t.refuels.size)
        assertEquals(0.0, t.usedPct, 0.001)
        // zero: o carro sem ler o tanque
        Viagem.fuelStep(t, 0, t0 + 3 * minute)
        assertEquals(53, t.fuel)
        // uma queda de verdade (confirmada pela leitura seguinte) entra
        Viagem.fuelStep(t, 45, t0 + 4 * minute)
        assertEquals(53, t.fuel)
        Viagem.fuelStep(t, 45, t0 + 5 * minute)
        assertEquals(45, t.fuel)
        assertEquals(8.0, t.usedPct, 0.001)
        // um pico para cima que não se confirma também não é abastecimento
        Viagem.fuelStep(t, 60, t0 + 6 * minute)
        Viagem.fuelStep(t, 45, t0 + 7 * minute)
        assertEquals(0, t.refuels.size)
        assertEquals(8.0, t.usedPct, 0.001)
    }

    @Test
    fun abastecimentoComOPonteiroSubindoAosPoucos() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        val t0 = at(2026, 12, 14, 7)
        var now = t0
        for (pct in listOf(24, 23, 22, 21, 20)) { Viagem.fuelStep(t, pct, now); now += minute }
        assertEquals(4.0, t.usedPct, 0.001)
        // ligado na bomba: o ponteiro sobe de 3 em 3 (nenhum salto de 5 pontos de uma vez)
        for (pct in listOf(23, 26, 29, 32, 35, 38, 41, 44, 47, 50)) { Viagem.fuelStep(t, pct, now); now += minute }
        assertEquals(1, t.refuels.size)
        assertEquals(20, t.refuels[0].fromPct)
        assertEquals(50, t.refuels[0].toPct)
        // o gasto de antes do abastecimento continua contado
        assertEquals(4.0, t.usedPct, 0.001)
        Viagem.fuelStep(t, 49, now)
        assertEquals(5.0, t.usedPct, 0.001)
        // uma viagem gravada antes da v85 (sem o menor valor do trecho) continua funcionando
        val old = Viagem.Trip.fromJson(t.toJson().apply { remove("tanque_minimo") })
        assertNull(old.segMinFuel)
        Viagem.fuelStep(old, 48, now + minute)
        assertEquals(6.0, old.usedPct, 0.001)
    }

    // ---------- consumo ----------

    @Test
    fun viagensDeAntesDaV81SaemDoConsumoDaGasolina() {
        val before = Consumo.V81_AT - day
        val after = Consumo.V81_AT + day
        assertFalse(Consumo.isNewer(true, before))
        assertFalse(Consumo.isNewer(false, after))
        assertTrue(Consumo.isNewer(true, after))
        // antiga: 300 km "no HEV" com 10 L (30 km/l, inflado pela bateria da tomada); nova: 380 km da gasolina com 20 L
        val old = Consumo.Rec(before, 320.0, 300.0, 10.0, fuelKmKnown = false)
        val new = Consumo.Rec(after, 400.0, 380.0, 20.0)
        val r = Consumo.compute(listOf(old, new), null)
        assertEquals(19.0, r.hevKmL!!, 0.001)
        // o geral continua com todas
        assertEquals(720.0 / 30.0, r.overallKmL!!, 0.001)
        // só antigas: ficam (é o que tem)
        assertEquals(30.0, Consumo.compute(listOf(old), null).hevKmL!!, 0.001)
    }

    // ---------- autonomia ----------

    @Test
    fun casaComPosicaoVelhaViraEstimativa() {
        val cfg = Config(app)
        CasaRota.forget()
        val home = 1.5 to 2.5
        // uma rota perguntada agora há pouco, perto do carro: 1,3 vezes a linha reta
        cfg.homeRoute = String.format(java.util.Locale.US, "%.4f,%.2f,%.2f,%d", 1.3, 2.5, 2.5, System.currentTimeMillis())
        val fresh = Autonomia.homeEstFor(app, home, CarLocation.Fix(2.5, 2.5, 5f, 10_000L, "gps"))
        assertTrue(fresh.measured)
        assertNull(fresh.staleMin)
        // a mesma posição, mas de 40 minutos atrás (longe de casa o GPS entrega uma por hora): estimativa, com a idade
        val stale = Autonomia.homeEstFor(app, home, CarLocation.Fix(2.5, 2.5, 5f, 40 * minute, "gps"))
        assertFalse(stale.measured)
        assertEquals(40, stale.staleMin)
        assertEquals(fresh.km, stale.km)
        val c = Autonomia.Calc(Autonomia.tank(75, null), 20, 596, stale)
        assertTrue(Autonomia.line(c, 75), Autonomia.line(c, 75).contains("posição de 40 min atrás"))
        assertTrue(Autonomia.spoken(c)!!.contains("numa estimativa"))
        cfg.homeRoute = ""
        CasaRota.forget()
    }

    // ---------- resumo da semana ----------

    @Test
    fun resumoDaSemanaNaPrimeiraVezENaSemanaFechada() {
        assertTrue(Semana.firstRun(0L))
        assertFalse(Semana.firstRun(at(2026, 12, 13, 18)))
        val cfg = Config(app)
        val saved = cfg.weeklySentFor
        // primeira vez: não manda na hora; o desta semana fica como mandado
        cfg.weeklySentFor = 0L
        val before = System.currentTimeMillis()
        Semana.maybeSend(app)
        assertEquals(Semana.dueSince(before), cfg.weeklySentFor)

        // pela voz, depois do domingo às 18h, o desta semana fica como mandado
        val now = at(2026, 12, 13, 19)
        cfg.weeklySentFor = at(2026, 12, 6, 18)
        Semana.markSentByVoice(cfg, now)
        assertEquals(at(2026, 12, 13, 18), cfg.weeklySentFor)
        cfg.weeklySentFor = saved

        assertTrue(Semana.sendFailed("Não consegui abrir o WhatsApp: erro"))
        assertTrue(Semana.sendFailed("O WhatsApp não está instalado na multimídia."))
        assertFalse(Semana.sendFailed("Abri o WhatsApp com o resumo da semana."))

        // a semana fechada (até o domingo às 18h): a viagem que terminou depois fica para a semana seguinte
        val due = at(2026, 12, 13, 18)
        val recs = listOf(
            Semana.Rec(due - 2 * day, due - 2 * day + hour, 100.0, 40.0, 50.0, 3.0, hour, hour / 2, 0),
            Semana.Rec(due - hour, due + 2 * hour, 200.0, 50.0, 140.0, 8.0, 3 * hour, 2 * hour, 1),
        )
        val trip = Viagem.Trip(startedAt = due + hour, lastOnAt = due + 3 * hour, startOdo = 1000, odo = 1050, onMs = hour)
        val closed = Semana.week(recs, trip, due - 7 * day, due)
        assertEquals(1, closed.trips)
        assertEquals(100.0, closed.km, 0.001)
        val next = Semana.week(recs, null, due, due + 7 * day)
        assertEquals(1, next.trips)
        assertEquals(200.0, next.km, 0.001)
    }

    // ---------- manutenção ----------

    @Test
    fun manutencaoGuardaADataQuandoSoOsKmSaoDitos() {
        val cfg = Config(app)
        CarLink.forgetReadings()
        cfg.lastOdo = 41_956
        val june = at(2026, 6, 10, 0)
        cfg.setMaint(Manutencao.REVISAO, 36_000, june)
        // os mesmos km da última anotada: a data dela fica (antes era apagada)
        Manutencao.byVoice(app, "feita", "revisao", 36_000, null)
        assertEquals(june, cfg.maintAt(Manutencao.REVISAO))
        // uma data que não dá para entender: pergunta de novo e não muda nada
        val r = Manutencao.byVoice(app, "feita", "revisao", 40_000, "31/02/2026")
        assertTrue(r, r.startsWith("Não entendi a data"))
        assertEquals(36_000, cfg.maintKm(Manutencao.REVISAO))
        assertEquals(june, cfg.maintAt(Manutencao.REVISAO))
        // perto do hodômetro de agora: foi há pouco, hoje
        Manutencao.byVoice(app, "feita", "revisao", 41_900, null)
        assertTrue(cfg.maintAt(Manutencao.REVISAO)!! > System.currentTimeMillis() - day)
        // longe do hodômetro e sem data: não sei a data
        Manutencao.byVoice(app, "feita", "revisao", 30_000, null)
        assertNull(cfg.maintAt(Manutencao.REVISAO))
        assertEquals(30_000, cfg.maintKm(Manutencao.REVISAO))
        cfg.setMaint(Manutencao.REVISAO, null, null)
    }

    // ---------- tempo ----------

    @Test
    fun tempoPeloFusoDaCentralEPosicaoArredondada() {
        val u = Weather.url(-12.73456, -60.14567, "America/Porto_Velho")
        assertTrue(u, u.contains("latitude=-12.73&longitude=-60.15"))
        assertTrue(u, u.contains("timezone=America%2FPorto_Velho"))
        assertFalse(u, u.contains("timezone=auto"))
    }

    // ---------- nome dos lugares ----------

    @Test
    fun buscaPrefereACidadeQuandoOPedidoEUmaCidade() {
        val json = """[
            {"lat":"1.51","lon":"2.51","display_name":"Rua Cáceres, Setor 1, Cidade de Teste","name":"Rua Cáceres","category":"highway","type":"residential","addresstype":"road"},
            {"lat":"1.9","lon":"2.9","display_name":"Cáceres, Mato Grosso, Brasil","name":"Cáceres","category":"boundary","type":"administrative","addresstype":"municipality"}
        ]"""
        val list = Geo.parseSearch(json)
        assertEquals(2, list.size)
        assertEquals("Cáceres", Geo.pick(list, "Cáceres, MT")!!.name)
        assertEquals("Cáceres", Geo.pick(list, "caceres")!!.name)
        assertEquals("Rua Cáceres", Geo.pick(list, "Rua Cáceres")!!.name)
        assertEquals("Rua Cáceres", Geo.pick(list, "Shopping Cáceres")!!.name)
        assertTrue(Geo.hasState("Cáceres, MT"))
        assertTrue(Geo.hasState("Porto Velho - Rondônia"))
        assertFalse(Geo.hasState("Rio de Janeiro"))
        assertTrue(Geo.looksLikeCity("Guajará-Mirim, RO"))
        assertFalse(Geo.looksLikeCity("Avenida Brasil 1234, Cuiabá, MT"))
        assertFalse(Geo.looksLikeCity("Shopping Estação"))
        assertEquals(Geo.Area("Cáceres", "Mato Grosso"), Geo.parseReverse("""{"address":{"town":"Cáceres","state":"Mato Grosso"}}"""))
        assertNull(Geo.parseReverse("""{"address":{"state":"Mato Grosso"}}"""))
        assertNull(Geo.parseReverse("lixo"))
    }

    @Test
    fun lugarDeAgoraAcompanhaAPosicaoMesmoSemNome() {
        CarLocation.forgetPlaceForTest()
        fun fix(lat: Double, lon: Double) = Location("gps").apply {
            latitude = lat
            longitude = lon
            accuracy = 5f
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
        CarLocation.offerForTest(fix(1.5, 2.5))
        val a = CarLocation.recent()!!
        assertEquals(1.5, a.lat, 1e-9)
        assertNull(a.city)
        // 3 km depois, ainda sem nome: o lugar anda junto (antes ficava o do último pedido de voz)
        CarLocation.offerForTest(fix(1.527, 2.5))
        assertEquals(1.527, CarLocation.recent()!!.lat, 1e-9)
        // o Nominatim: a primeira vez sempre; depois, 10 minutos E 5 km
        assertTrue(CarLocation.reverseDue(0L, 0.0, 0.0, 1_000L, 1.5, 2.5))
        assertFalse(CarLocation.reverseDue(1_000L, 1.5, 2.5, 1_000L + 5 * minute, 1.6, 2.5))
        assertFalse(CarLocation.reverseDue(1_000L, 1.5, 2.5, 1_000L + 11 * minute, 1.52, 2.5))
        assertTrue(CarLocation.reverseDue(1_000L, 1.5, 2.5, 1_000L + 11 * minute, 1.6, 2.5))
    }

    // ---------- trava do portão ----------

    @Test
    fun portaoSoComPosicaoBoaDoGps() {
        fun loc(provider: String, acc: Float?) = Location(provider).apply { latitude = 1.5; longitude = 2.5; acc?.let { accuracy = it } }
        assertTrue(CarLocation.gateGood(loc("gps", 4f)))
        assertTrue(CarLocation.gateGood(loc("gps", 50f)))
        assertFalse("ruim demais", CarLocation.gateGood(loc("gps", 80f)))
        assertFalse("da rede", CarLocation.gateGood(loc("network", 20f)))
        assertFalse("sem precisão", CarLocation.gateGood(loc("gps", null)))
    }

    @Test
    fun posicaoGuardadaDeixaDeValerComOCarroAndando() {
        // andando sem posição boa há 15 s ou mais: marca; com posição boa nova, ou parado, não
        assertTrue(CarLocation.movedWithoutFix(40.0, null))
        assertTrue(CarLocation.movedWithoutFix(6.0, 20_000L))
        assertFalse(CarLocation.movedWithoutFix(40.0, 3_000L))
        assertFalse(CarLocation.movedWithoutFix(2.0, null))
        assertFalse(CarLocation.movedWithoutFix(null, null))
        // com a marca, a guardada não vale para o portão
        val cfg = Config(app)
        cfg.savedFix = CarLocation.formatSaved(CarLocation.Saved(1.5, 2.5, 4f, System.currentTimeMillis(), 41_950))
        Config.prefsOf(app).edit().putBoolean("v85_viagem_moved", true).commit()
        assertTrue(CarLocation.moved(app))
        assertNull(CarLocation.stillHere(app))
        // sem a marca, mas sem hodômetro lido agora (só o guardado): também não
        Config.prefsOf(app).edit().putBoolean("v85_viagem_moved", false).commit()
        CarLink.forgetReadings()
        cfg.lastOdo = 41_950
        assertNull(CarLocation.stillHere(app))
        cfg.savedFix = ""
    }
}
