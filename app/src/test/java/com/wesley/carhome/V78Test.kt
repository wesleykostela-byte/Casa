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
import org.robolectric.RuntimeEnvironment
import java.util.Calendar
import org.robolectric.annotation.Config as RoboConfig

/** Versão 78: o resumo da semana no WhatsApp, a manutenção e a saída de casa. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V78Test {
    /** v91: estes testes contam 0,48 L por ponto do ponteiro (a conta de antes da bomba, [Tanque]). */
    @org.junit.Before
    fun litrosPorPontoDeAntes() {
        Tanque.forTest(0.48, 0.48)
    }

    @org.junit.After
    fun litrosPorPontoDeVolta() {
        Tanque.forgetForTest()
    }

    private val hour = 60 * 60_000L
    private val day = 24 * hour

    private fun at(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0): Long = Calendar.getInstance().apply {
        clear()
        set(y, m - 1, d, h, min, 0)
    }.timeInMillis

    // ---------- resumo da semana ----------

    @Test
    fun resumoDaSemanaSomaAsViagens() {
        val now = at(2026, 12, 13, 19) // domingo
        val recs = listOf(
            Semana.Rec(now - 10 * day, now - 10 * day + hour, 100.0, 40.0, 50.0, 3.0, hour, hour / 2, 0), // fora
            Semana.Rec(now - 5 * day, now - 5 * day + 2 * hour, 120.0, 60.0, 50.0, 3.0, 2 * hour, 40 * 60_000L, 1),
            Semana.Rec(now - 2 * day, now - 2 * day + hour, 80.0, 40.0, 30.0, 2.5, hour, 20 * 60_000L, 0),
        )
        val w = Semana.week(recs, null, now - 7 * day, now + 1)
        assertEquals(2, w.trips)
        assertEquals(200.0, w.km, 0.001)
        assertEquals(100.0, w.evKm, 0.001)
        assertEquals(80.0, w.hevKm, 0.001)
        assertEquals(5.5, w.liters, 0.001)
        assertEquals(1, w.refuels)
        val text = Semana.text(w, 6.39, null, listOf("Pneus: tudo certo na semana", "Próxima revisão: com 48.000 km"))
        println(text)
        assertTrue(text, text.startsWith("Resumo da semana do King (06/12 a 13/12)"))
        assertTrue(text, text.contains("• 200 km em 2 viagens, 3 h com o carro ligado"))
        assertTrue(text, text.contains("• 50% no elétrico (100 km)"))
        assertTrue(text, text.contains("• 5,5 L de gasolina (R$ 35,1"))
        assertTrue(text, text.contains(", 1 abastecimento"))
        // 80 km no HEV com 5,5 L e 200 km no geral
        assertTrue(text, text.contains("• Consumo da semana: 14,5 km/l no HEV e 36,4 km/l no geral"))
        assertTrue(text, text.contains("• Motor a combustão ligado por 1 h"))
        assertTrue(text, text.contains("• Pneus: tudo certo na semana"))
        assertTrue(text, text.contains("• Próxima revisão: com 48.000 km"))

        // o consumo real das últimas viagens entra no fim
        val real = Consumo.compute(listOf(Consumo.Rec(0L, 300.0, 240.0, 14.4)), null)
        assertTrue(Semana.text(w, null, real, emptyList()).contains("• Consumo real: 16,7 km/l no HEV"))
        // sem preço, sem custo
        assertFalse(Semana.text(w, null, null, emptyList()).contains("R$"))
    }

    @Test
    fun semanaParadaEViagemDeAgora() {
        val now = at(2026, 12, 13, 19)
        val parada = Semana.week(emptyList(), null, now - 7 * day, now + 1)
        assertTrue(Semana.text(parada, 6.39, null, emptyList()).contains("O carro não rodou nesta semana."))

        // a viagem de agora (ainda não terminada) também conta: 50 km, 20 no EV, 30 no HEV, 1,92 L
        val t = Viagem.Trip(
            startedAt = now - hour, lastOnAt = now - 60_000L, startOdo = 1000, odo = 1050, startFuel = 80, fuel = 76,
            segStartFuel = 80, onMs = hour, evKm = 20.0, otherKm = 30.0, hevKm = 30.0,
            // v81: 20 km pagos pela bateria (20 pontos a 1 km por ponto), 30 pela gasolina
            batUsedPct = 20.0, kmPerPct = 1.0,
        )
        val w = Semana.week(emptyList(), t, now - 7 * day, now + 1)
        assertEquals(1, w.trips)
        assertEquals(50.0, w.km, 0.001)
        assertEquals(20.0, w.evKm, 0.001)
        assertEquals(30.0, w.hevKm, 0.001)
        assertEquals(1.92, w.liters, 0.001)
        val text = Semana.text(w, null, null, emptyList())
        assertTrue(text, text.contains("• 50 km em 1 viagem, 1 h com o carro ligado"))
        assertTrue(text, text.contains("• 40% no elétrico (20 km)"))
        // pouco combustível: sem a linha do consumo da semana
        assertFalse(text, text.contains("Consumo da semana"))
        assertEquals("47 min", Semana.hours(47 * 60_000L))
        assertEquals("2 h 5 min", Semana.hours(125 * 60_000L))
    }

    @Test
    fun resumoNoDomingoDepoisDas18h() {
        val sunday6pm = at(2026, 12, 13, 18)
        assertEquals(sunday6pm, Semana.dueSince(at(2026, 12, 13, 19)))
        assertEquals(at(2026, 12, 6, 18), Semana.dueSince(at(2026, 12, 13, 17)))
        assertEquals(sunday6pm, Semana.dueSince(at(2026, 12, 14, 7)))
        assertEquals(sunday6pm, Semana.dueSince(at(2026, 12, 19, 23)))
        // mandado no domingo passado: falta o desta semana; mandado hoje: não manda de novo
        assertTrue(Semana.due(at(2026, 12, 13, 19), at(2026, 12, 6, 18)))
        assertFalse(Semana.due(at(2026, 12, 13, 19), sunday6pm))
        assertFalse(Semana.due(at(2026, 12, 14, 7), sunday6pm))
        assertTrue(Semana.due(at(2026, 12, 20, 18, 1), sunday6pm))
    }

    @Test
    fun viagemTerminadaFicaGuardada() {
        val app = RuntimeEnvironment.getApplication()
        Semana.init(app)
        Semana.forgetMemory()
        val before = Semana.saved().size
        val now = System.currentTimeMillis()
        Semana.onTripEnd(
            Viagem.Trip(
                startedAt = now - 2 * hour, lastOnAt = now - hour, startOdo = 2000, odo = 2080, onMs = hour, evKm = 30.0, otherKm = 50.0, hevKm = 50.0,
                // v81: 30 km pagos pela bateria (30 pontos a 1 km por ponto)
                batUsedPct = 30.0, kmPerPct = 1.0,
            ),
        )
        // parada sem andar (menos de 1 minuto ligado e sem km): não guarda
        Semana.onTripEnd(Viagem.Trip(startedAt = now, lastOnAt = now, onMs = 10_000L))
        Semana.forgetMemory()
        val after = Semana.saved()
        assertEquals(before + 1, after.size)
        assertEquals(80.0, after.last().km, 0.001)
        assertEquals(30.0, after.last().evKm, 0.001)
        assertEquals(50.0, after.last().hevKm, 0.001)
    }

    // ---------- manutenção ----------

    @Test
    fun manutencaoPelosMarcosDaBYD() {
        val now = at(2026, 12, 13)
        // sem a última: o próximo marco de 12.000 km
        val rev = Manutencao.due(Manutencao.Plan(Manutencao.REVISAO, null, null, 12_000, 12), 41_956, now)
        assertEquals(48_000, rev.km)
        assertEquals(6_044, rev.leftKm)
        assertNull(rev.at)
        assertFalse(rev.soon)
        assertEquals(4 to 2472, Manutencao.reviewNumber(48_000))
        assertEquals(1 to 926, Manutencao.reviewNumber(12_000))
        assertNull(Manutencao.reviewNumber(50_000))
        assertNull(Manutencao.reviewNumber(132_000))
        assertEquals("revisão com 48.000 km (4ª da BYD, R$ 2.472 sugeridos), faltam 6.044 km", Manutencao.phrase(rev))

        // a última com 36.000 km em 10/01/2026: a próxima com 48.000 km ou até 10/01/2027 (28 dias)
        val soon = Manutencao.due(Manutencao.Plan(Manutencao.REVISAO, 36_000, at(2026, 1, 10), 12_000, 12), 47_600, now)
        assertEquals(48_000, soon.km)
        assertEquals(400, soon.leftKm)
        assertEquals(28, soon.leftDays)
        assertTrue(soon.soon)
        assertFalse(soon.late)
        assertTrue(Manutencao.phrase(soon), Manutencao.phrase(soon).endsWith("faltam 400 km ou até 10/01/2027"))

        // a data chegando antes dos km: 8.000 km, mas 11 dias
        val byDate = Manutencao.due(Manutencao.Plan(Manutencao.REVISAO, 36_000, at(2026, 1, 10), 12_000, 12), 40_000, at(2026, 12, 30))
        assertEquals(11, byDate.leftDays)
        assertTrue(byDate.soon)
        assertFalse(Manutencao.due(Manutencao.Plan(Manutencao.REVISAO, 36_000, at(2026, 1, 10), 12_000, 12), 40_000, now).soon)
        // o óleo passou
        val oil = Manutencao.due(Manutencao.Plan(Manutencao.OLEO, 30_000, null, 10_000, 12), 41_956, now)
        assertTrue(oil.late)
        assertTrue(Manutencao.phrase(oil), Manutencao.phrase(oil).contains("passou 1.956 km"))
        // o rodízio pelos marcos de 10.000 km
        val rot = Manutencao.due(Manutencao.Plan(Manutencao.RODIZIO, null, null, 10_000, 0), 41_956, now)
        assertEquals(50_000, rot.km)
    }

    @Test
    fun datasDaManutencao() {
        assertEquals(at(2026, 6, 10, 0), Manutencao.parseDate("10/06/2026"))
        assertEquals(at(2026, 6, 10, 0), Manutencao.parseDate(" 10/6/2026 "))
        assertNull(Manutencao.parseDate("31/02/2026"))
        assertNull(Manutencao.parseDate("lixo"))
        // dois algarismos no ano: 2026, não o ano 26
        assertEquals(at(2026, 6, 10, 0), Manutencao.parseDate("10/06/26"))
        val thisYear = Calendar.getInstance().get(Calendar.YEAR)
        assertEquals(at(thisYear, 6, 10, 0), Manutencao.parseDate("10/06"))
    }

    @Test
    fun manutencaoPelaVoz() {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Config(app)
        CarLink.forgetReadings()
        cfg.lastOdo = -1
        assertTrue(Manutencao.status(app).contains("Ainda não li o hodômetro"))
        cfg.lastOdo = 41_956
        val r = Manutencao.byVoice(app, "feita", "revisao", 36_000, "10/06/2026")
        assertEquals(36_000, cfg.maintKm(Manutencao.REVISAO))
        assertEquals(at(2026, 6, 10, 0), cfg.maintAt(Manutencao.REVISAO))
        assertTrue(r, r.startsWith("Anotado. Próxima revisão com 48.000 km"))
        assertTrue(r, r.contains("ou até 10/06/2027"))
        // km maior que o hodômetro não pode ser
        assertTrue(Manutencao.byVoice(app, "feita", "revisao", 60_000, null).contains("não pode ser"))
        assertEquals(36_000, cfg.maintKm(Manutencao.REVISAO))
        // "fiz o rodízio hoje": o hodômetro de agora
        Manutencao.byVoice(app, "feita", "rodízio", null, null)
        assertEquals(41_956, cfg.maintKm(Manutencao.RODIZIO))
        assertNotNull(cfg.maintAt(Manutencao.RODIZIO))
        val status = Manutencao.status(app)
        assertTrue(status, status.startsWith("Hodômetro: 41.956 km."))
        assertTrue(status, status.contains("Próximo rodízio dos pneus com 51.956 km"))
        // o óleo sem a última: pelo marco, com o aviso para dizer a última
        assertTrue(status, status.contains("Próxima troca de óleo com 48.000 km, faltam 6.044 km (pelo marco"))
        assertTrue(Manutencao.byVoice(app, "feita", "freio", null, null).startsWith("Não entendi qual"))
        cfg.setMaint(Manutencao.REVISAO, null, null)
        cfg.setMaint(Manutencao.RODIZIO, null, null)
        assertNull(cfg.maintKm(Manutencao.REVISAO))
        assertNull(cfg.maintAt(Manutencao.REVISAO))
    }

    // ---------- saída de casa ----------

    @Test
    fun horarioDaSaida() {
        assertEquals("05:00", SaidaDeCasa.clock("5"))
        assertEquals("05:00", SaidaDeCasa.clock("5h"))
        assertEquals("05:30", SaidaDeCasa.clock("5h30"))
        assertEquals("05:30", SaidaDeCasa.clock("05:30"))
        assertEquals("05:30", SaidaDeCasa.clock("0530"))
        assertEquals("09:30", SaidaDeCasa.clock("9.30"))
        assertNull(SaidaDeCasa.clock("25:00"))
        assertNull(SaidaDeCasa.clock("abc"))
        // segunda 14/12 às 7h: sim; às 10h: não; sábado 12/12 às 7h: só sem a trava dos dias úteis
        assertTrue(SaidaDeCasa.inWindow(at(2026, 12, 14, 7), "05:00", "09:30", true))
        assertFalse(SaidaDeCasa.inWindow(at(2026, 12, 14, 10), "05:00", "09:30", true))
        assertFalse(SaidaDeCasa.inWindow(at(2026, 12, 14, 9, 30), "05:00", "09:30", true))
        assertFalse(SaidaDeCasa.inWindow(at(2026, 12, 12, 7), "05:00", "09:30", true))
        assertTrue(SaidaDeCasa.inWindow(at(2026, 12, 12, 7), "05:00", "09:30", false))
        // passando da meia-noite
        assertTrue(SaidaDeCasa.inWindow(at(2026, 12, 14, 23, 30), "22:00", "02:00", false))
        assertTrue(SaidaDeCasa.inWindow(at(2026, 12, 14, 1), "22:00", "02:00", false))
        assertFalse(SaidaDeCasa.inWindow(at(2026, 12, 14, 3), "22:00", "02:00", false))
        assertEquals("Bom dia!", SaidaDeCasa.greeting(at(2026, 12, 14, 7)))
    }

    @Test
    fun tempoDeViagemNaTelaDoWaze() {
        val a = SaidaDeCasa.eta(listOf("07:42", "18 min", "12 km"))!!
        assertEquals(18, a.minutes)
        assertEquals("07:42", a.arrival)
        assertEquals("12", a.km)
        assertEquals("O Waze calcula 18 minutos até o trabalho, 12 quilômetros, chegando às 07:42.", SaidaDeCasa.etaPhrase(a))

        val b = SaidaDeCasa.eta(listOf("Chegada", "7:42", "1 h 05 min", "84,5", "km", "0", "km/h"))!!
        assertEquals(65, b.minutes)
        assertEquals("07:42", b.arrival)
        assertEquals("84,5", b.km)

        val c = SaidaDeCasa.eta(listOf("1:05 h", "08:15"))!!
        assertEquals(65, c.minutes)
        assertEquals("08:15", c.arrival)

        val d = SaidaDeCasa.eta(listOf("25 min"))!!
        assertNull(d.arrival)
        assertNull(d.km)
        assertEquals("O Waze calcula 25 minutos até o trabalho.", SaidaDeCasa.etaPhrase(d))

        // a velocidade e o nome da rua não são tempo de viagem
        assertNull(SaidaDeCasa.eta(listOf("60", "km/h", "Rua 7 de Setembro")))
        assertNull(SaidaDeCasa.eta(emptyList()))

        assertEquals("18 minutos", SaidaDeCasa.duration(18))
        assertEquals("1 minuto", SaidaDeCasa.duration(1))
        assertEquals("1 hora e 5 minutos", SaidaDeCasa.duration(65))
        assertEquals("2 horas", SaidaDeCasa.duration(120))
    }

    @Test
    fun bomDiaComOTempo() {
        val now = at(2026, 12, 14, 7)
        // coordenadas de mentira
        val rain = Weather.Forecast(
            1.5, 2.5, null, now, Weather.Now(24.4, 26.0, 0, true, 70, 8.0),
            listOf(Weather.Hour(now + hour, 25.0, 20, 2), Weather.Hour(now + 3 * hour, 30.0, 60, 61)),
            listOf(Weather.Day(now, 33.2, 21.6, 60, 4.0, 61)),
        )
        assertEquals(
            "Agora faz 24 graus, céu limpo. Hoje a máxima é 33 e a mínima 22, com 60% de chance de chuva, mais provável por volta das 10h.",
            SaidaDeCasa.weatherLine(rain, now),
        )
        val dry = Weather.Forecast(
            1.5, 2.5, null, now, Weather.Now(24.4, 26.0, 0, true, 70, 8.0), emptyList(),
            listOf(Weather.Day(now, 33.2, 21.6, 10, 0.0, 0)),
        )
        assertEquals("Agora faz 24 graus, céu limpo. Hoje a máxima é 33 e a mínima 22, sem chuva prevista.", SaidaDeCasa.weatherLine(dry, now))
    }

    @Test
    fun trabalhoSoNoAparelho() {
        val app = RuntimeEnvironment.getApplication()
        val cfg = Config(app)
        assertNull(cfg.work())
        // coordenadas de mentira
        cfg.setWork(1.5, 2.5, "Rua de Teste, 100")
        assertEquals(1.5 to 2.5, cfg.work())
        assertEquals("1.500000, 2.500000", cfg.workText)
        assertEquals("Rua de Teste, 100", cfg.workName)
        cfg.clearWork()
        assertNull(cfg.work())
        assertEquals("", cfg.workName)
        // horário inválido mantém o anterior
        cfg.departFrom = "6h"
        assertEquals("06:00", cfg.departFrom)
        cfg.departFrom = "lixo"
        assertEquals("06:00", cfg.departFrom)
        assertEquals(SaidaDeCasa.DEFAULT_JARVIS_TEXT, cfg.departJarvisText)
        // "navegar para o trabalho" vai para a rota salva
        assertTrue(SaidaDeCasa.isWork("trabalho"))
        assertTrue(SaidaDeCasa.isWork("o trabalho"))
        assertTrue(SaidaDeCasa.isWork("pro trabalho"))
        assertTrue(SaidaDeCasa.isWork("Trabalho."))
        assertTrue(SaidaDeCasa.isWork("meu serviço"))
        assertFalse(SaidaDeCasa.isWork("padaria"))
        // sem o trabalho salvo, a rota explica como salvar
        assertTrue(SaidaDeCasa.openRoute(app, "teste").startsWith("O trabalho ainda não está salvo"))
    }
}
