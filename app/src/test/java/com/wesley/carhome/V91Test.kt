package com.wesley.carhome

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import kotlin.math.roundToInt
import org.robolectric.annotation.Config as RoboConfig

/**
 * v91, pelo registro de 14/12 (a volta para casa): depois de encher, o ponteiro ficou em 100% por uns 80 km e em 98% com
 * uns 110 km, e o consumo real começou o dia em 24 km/l e terminou em 15. O trecho com o tanque cheio sai da conta.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V91Test {
    private lateinit var app: Application
    private val minute = 60_000L

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Viagem.init(app)
        Viagem.forgetMemory()
        File(app.filesDir, "consumo.json").delete()
        Consumo.forgetMemory()
        // as contas do trecho cheio abaixo usam 0,48 L por ponto; as da bomba esquecem isso
        Tanque.forTest(0.48, 0.48)
    }

    @After
    fun tearDown() {
        Tanque.forgetForTest()
    }

    /** Leituras de minuto em minuto: o hodômetro e o tanque, como no carro. */
    private class Drive(val t: Viagem.Trip, var odo: Int, var now: Long, var mono: Long) {
        fun at(o: Int, pct: Int) {
            odo = o
            now += 60_000L
            mono += 60_000L
            Viagem.odoStep(t, o, mono, 60_000L)
            Viagem.fuelStep(t, pct, now)
        }
    }

    /** O dia 14/12 refeito: 540 km, o tanque de 100% para 28%; parado em cima nos primeiros 115 km. */
    private fun day14(): Viagem.Trip {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        val d = Drive(t, 11476, 1_797_240_000_000L, 1_000L)
        Viagem.odoStep(t, 11476, d.mono, 0L)
        Viagem.fuelStep(t, 100, d.now)
        // 2 km por minuto: 100% até 80 km, 99% até 100 km, 98% até 115 km
        var km = 0
        while (km < 115) {
            km += 2
            d.at(11476 + km, if (km <= 80) 100 else if (km <= 100) 99 else 98)
        }
        // daí em diante, no ritmo normal: de 97% (com 116 km) até 28% (com 540 km)
        d.at(11476 + 116, 97)
        km = 116
        while (km < 540) {
            km = minOf(540, km + 2)
            d.at(11476 + km, 97 - ((km - 116) * 69.0 / 424.0).roundToInt())
        }
        return t
    }

    @Test
    fun trechoComOTanqueCheioNaoEntraNoConsumo() {
        val t = day14()
        assertEquals(540.0, t.km, 0.001)
        // o tanque: 72 pontos (34,56 L), como antes; o consumo: só de 97% para baixo
        assertEquals(72.0 * 0.48, t.liters, 0.001)
        assertEquals(116.0, t.fullKm, 0.001)
        assertEquals(3, t.fullPts)
        assertNull("fechado", t.fullFromPct)
        assertEquals(424.0, t.measuredKm, 0.001)
        assertEquals(69.0 * 0.48, t.measuredLiters, 0.001)
        val r = Consumo.compute(emptyList(), t)
        // 424 km com 33,1 L: 12,8 km/l. Contando os km do tanque cheio dava 540 / 34,56 = 15,6.
        assertEquals(12.8, r.hevKmL!!, 0.05)
        assertEquals(12.8, r.overallKmL!!, 0.05)
    }

    /** Com o ponteiro ainda em cima, a viagem de agora não entra: fica o número das viagens anteriores (antes, 24 km/l). */
    @Test
    fun comOPonteiroParadoEmCimaFicaONumeroDeAntes() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        val d = Drive(t, 11476, 1_797_240_000_000L, 1_000L)
        Viagem.odoStep(t, 11476, d.mono, 0L)
        Viagem.fuelStep(t, 100, d.now)
        var km = 0
        while (km < 110) {
            km += 2
            d.at(11476 + km, if (km <= 80) 100 else if (km <= 100) 99 else 98)
        }
        assertEquals(110.0, t.fullTotalKm, 0.001)
        assertEquals(0.0, t.measuredKm, 0.001)
        assertEquals(0.0, t.measuredLiters, 0.001)
        // a viagem de 13/12: 205 km da gasolina com 10,6 L
        val past = Consumo.Rec(Consumo.V81_AT + 1, 275.0, 205.0, 10.56)
        assertEquals(205.0 / 10.56, Consumo.compute(listOf(past), t).hevKmL!!, 0.01)
    }

    /** Abastecer até encher no meio da viagem abre outro trecho cheio; o gasto de antes continua contando. */
    @Test
    fun abastecerAteEncherNoMeioDaViagem() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        val d = Drive(t, 1000, 1_797_240_000_000L, 1_000L)
        Viagem.odoStep(t, 1000, d.mono, 0L)
        Viagem.fuelStep(t, 60, d.now)
        // 100 km com 10 pontos (4,8 L): 20,8 km/l
        var km = 0
        while (km < 100) {
            km += 2
            d.at(1000 + km, 60 - km / 10)
        }
        assertEquals(100.0, t.measuredKm, 0.001)
        // na bomba: o salto vale quando a leitura seguinte confirma
        d.at(1100, 100)
        d.at(1100, 100)
        assertEquals(1, t.refuels.size)
        assertEquals(100, t.fullFromPct)
        // 60 km com o ponteiro parado em 100% e depois 99%, e aí 97%
        km = 100
        while (km < 160) {
            km += 2
            d.at(1000 + km, if (km < 140) 100 else 99)
        }
        d.at(1162, 97)
        assertEquals(62.0, t.fullKm, 0.001)
        assertEquals(3, t.fullPts)
        // o de antes do abastecimento continua: 100 km e 10 pontos
        assertEquals(100.0, t.measuredKm, 0.001)
        assertEquals(10.0 * 0.48, t.measuredLiters, 0.001)
        // e o trecho novo conta de 97% para baixo
        km = 162
        while (km < 182) {
            km += 2
            d.at(1000 + km, if (km < 172) 97 else if (km < 182) 96 else 95)
        }
        assertEquals(120.0, t.measuredKm, 0.001)
        assertEquals(12.0 * 0.48, t.measuredLiters, 0.001)
    }

    /** Com o carro ligado na bomba o ponteiro sobe aos poucos: o cheio é visto mesmo assim (de 96 para 100, sem salto de 5). */
    @Test
    fun ponteiroSubindoAosPoucosAteOCheio() {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        var now = 1_797_240_000_000L
        Viagem.fuelStep(t, 40, now)
        // uma leitura a cada 20 s, enchendo em 7 minutos
        for (pct in listOf(43, 46, 49, 52, 55, 58, 61, 64, 67, 70, 73, 76, 79, 82, 85, 88, 91, 94, 96, 99, 100)) {
            now += 20_000L
            Viagem.fuelStep(t, pct, now)
        }
        assertEquals(1, t.refuels.size)
        assertEquals(40, t.refuels[0].fromPct)
        assertEquals(100, t.refuels[0].toPct)
        assertEquals(100, t.segStartFuel)
        assertEquals(100, t.fullFromPct)
        assertEquals(0.0, t.usedPct, 0.001)
    }

    /** Guardado no aparelho: o trecho cheio continua depois de reabrir o app; a viagem de antes da v91 segue sem ele. */
    @Test
    fun trechoCheioGuardadoNoAparelho() {
        val t = day14()
        val back = Viagem.Trip.fromJson(t.toJson())
        assertEquals(t.fullKm, back.fullKm, 0.001)
        assertEquals(t.fullFuelKm, back.fullFuelKm, 0.001)
        assertEquals(t.fullPts, back.fullPts)
        assertEquals(t.measuredKm, back.measuredKm, 0.001)
        val open = Viagem.Trip(startedAt = 0L, lastOnAt = 0L, startOdo = 100, odo = 150, startFuel = 100, fuel = 100, segStartFuel = 100, fullFromKm = 0.0, fullFromFuelKm = 0.0, fullFromPct = 100)
        val openBack = Viagem.Trip.fromJson(open.toJson())
        assertEquals(100, openBack.fullFromPct)
        assertEquals(50.0, openBack.fullTotalKm, 0.001)
        val old = Viagem.Trip.fromJson(t.toJson().apply {
            remove("cheio_km"); remove("cheio_km_gasolina"); remove("cheio_pontos")
        })
        assertEquals(0.0, old.fullKm, 0.001)
        assertEquals(old.km, old.measuredKm, 0.001)
        assertEquals(old.liters, old.measuredLiters, 0.001)
    }

    /** A viagem que termina entra na conta só com o que foi medido; a que foi toda com o tanque cheio não entra. */
    @Test
    fun fimDaViagemEntraSoComOMedido() {
        Consumo.onTripEnd(day14())
        val r = Consumo.real(null)
        assertEquals(69.0 * 0.48, r.liters, 0.001)
        assertEquals(424.0, r.hevKm, 0.001)
        assertNotNull(r.hevKmL)
        val full = Viagem.Trip(startedAt = 0L, lastOnAt = 1L, startOdo = 100, odo = 150, startFuel = 100, fuel = 99, segStartFuel = 100, fullFromKm = 0.0, fullFromFuelKm = 0.0, fullFromPct = 100)
        Consumo.onTripEnd(full)
        assertEquals(69.0 * 0.48, Consumo.real(null).liters, 0.001)
    }

    // ---------- os litros da bomba (14/12: 27% a 100% com 32,54 L) ----------

    /** O que o Wesley fala no carro. Pergunta não é abastecimento, nem "deu 5 litros de água". */
    @Test
    fun litrosFaladosNaBomba() {
        assertEquals(32.54, Tanque.litersSaid("Abasteci 32,54 litros")!!, 0.001)
        assertEquals(32.54, Tanque.litersSaid("E acabei de abastecer e completar, deu 32,54 litros aqui.")!!, 0.001)
        assertEquals(30.0, Tanque.litersSaid("Jarvis, coloquei 30 litros")!!, 0.001)
        assertEquals(32.54, Tanque.litersSaid("abasteci, deu 32 vírgula 54 litros")!!, 0.001)
        assertEquals(32.5, Tanque.litersSaid("completei com 32.5 L")!!, 0.001)
        assertNull(Tanque.litersSaid("quanto deu 32 litros de gasolina?"))
        assertNull(Tanque.litersSaid("deu 5 litros de água"))
        assertNull(Tanque.litersSaid("abasteci 200 litros"))
        assertNull(Tanque.litersSaid("abre o portão"))
    }

    /** Um tanque de 100% a 27%, com o abastecimento até 100% visto pelo ponteiro (leituras de minuto em minuto). */
    private fun cheioAte27(): Pair<Viagem.Trip, Long> {
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        var now = 1_797_240_000_000L
        Viagem.fuelStep(t, 100, now)
        for (pct in 99 downTo 27) {
            now += 60_000L
            Viagem.fuelStep(t, pct, now)
        }
        return t to now
    }

    private fun encher(t: Viagem.Trip, now: Long): Long {
        // o salto vale quando a leitura seguinte confirma
        Viagem.fuelStep(t, 100, now + 60_000L)
        Viagem.fuelStep(t, 100, now + 120_000L)
        return now + 120_000L
    }

    @Test
    fun bombaAjustaOsLitrosPorPonto() {
        Tanque.forgetForTest()
        Tanque.init(app)
        assertEquals(Tanque.LPT_ALL_DEFAULT, Tanque.lptAll, 0.0001)
        val (t, now) = cheioAte27()
        val at = encher(t, now)
        assertEquals(1, t.refuels.size)
        val said = Tanque.pump(app, 32.54, at + 5 * 60_000L)
        assertTrue(said, said.startsWith("Anotei 32,54 litros do abastecimento de 27% para 100%"))
        assertEquals(32.54 / 73, Tanque.lptAll, 0.0001)
        assertEquals((32.54 - Tanque.FULL_BAND_L) / 70, Tanque.lptBelow, 0.0001)
        // falar de novo não conta duas vezes
        Tanque.pump(app, 32.54, at + 6 * 60_000L)
        assertEquals(32.54 / 73, Tanque.lptAll, 0.0001)
        // e a conta das viagens segue: 50 pontos abaixo do cheio são 50 x 0,40 L
        val trip = Viagem.Trip(startedAt = 0L, lastOnAt = 0L, startFuel = 97, fuel = 47, segStartFuel = 97)
        assertEquals(50 * (32.54 - Tanque.FULL_BAND_L) / 70, trip.measuredLiters, 0.001)
        // guardado no aparelho
        Tanque.reloadForTest()
        assertEquals(32.54 / 73, Tanque.lptAll, 0.0001)
    }

    /** Os litros falados antes de o app ver o ponteiro subir (o carro desligado na bomba) entram quando ele sobe. */
    @Test
    fun litrosFaladosAntesDoPonteiroSubir() {
        Tanque.forgetForTest()
        Tanque.init(app)
        val (t, now) = cheioAte27()
        val said = Tanque.pump(app, 32.54, now + 30_000L)
        assertTrue(said, said.contains("Assim que o ponteiro subir"))
        assertEquals(Tanque.LPT_ALL_DEFAULT, Tanque.lptAll, 0.0001)
        encher(t, now)
        assertEquals(32.54 / 73, Tanque.lptAll, 0.0001)
    }

    /** De um tanque que não estava cheio, ou sem encher, os litros não ajustam a conta. */
    @Test
    fun abastecimentoQueNaoEncheNaoAjusta() {
        Tanque.forgetForTest()
        Tanque.init(app)
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 0L)
        var now = 1_797_240_000_000L
        Viagem.fuelStep(t, 60, now)
        for (pct in 59 downTo 30) {
            now += 60_000L
            Viagem.fuelStep(t, pct, now)
        }
        Viagem.fuelStep(t, 80, now + 60_000L)
        Viagem.fuelStep(t, 80, now + 120_000L)
        val said = Tanque.pump(app, 24.0, now + 5 * 60_000L)
        assertTrue(said, said.startsWith("Anotei 24 litros."))
        assertEquals(Tanque.LPT_ALL_DEFAULT, Tanque.lptAll, 0.0001)
        assertEquals(Tanque.LPT_BELOW_DEFAULT, Tanque.lptBelow, 0.0001)
    }

    /** As viagens guardadas antes da v91 (litros a 0,48 por ponto) passam a seguir a conta da bomba. */
    @Test
    fun viagensGuardadasSeguemABomba() {
        Tanque.forgetForTest()
        Tanque.init(app)
        File(app.filesDir, "consumo.json").writeText(
            """[{"em":${Consumo.V81_AT + 1000},"km":275.0,"km_gasolina":205.0,"litros":10.56}]""",
        )
        Consumo.forgetMemory()
        val r = Consumo.real(null)
        assertEquals(22 * Tanque.LPT_ALL_DEFAULT, r.liters, 0.001)
        assertEquals(205.0 / (22 * Tanque.LPT_ALL_DEFAULT), r.hevKmL!!, 0.01)
    }

    // ---------- a aba Estrada como o painel ----------

    /** A seta de um toque só vem pelo pisca (2 esquerda, 4 direita) e fica piscando um pouco na tela. */
    @Test
    fun setaDeUmToque() {
        assertTrue(Cena(turn = 1, flash = 2).left)
        assertTrue(Cena(turn = 1, flash = 4).right)
        assertFalse(Cena(turn = 1, flash = 4).left)
        val art = CenaArt(TelaArt(app))
        val c = android.graphics.Canvas(android.graphics.Bitmap.createBitmap(812, 409, android.graphics.Bitmap.Config.ARGB_8888))
        val r = android.graphics.RectF(0f, 0f, 812f, 409f)
        art.draw(c, r, Cena(speed = 0.0, turn = 1, flash = 4), 1_000L, moving = true)
        assertEquals(CenaArt.BLINK_FRAME_MS, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, turn = 1, flash = 1), 1_800L, moving = true)
        assertEquals("ainda piscando", CenaArt.BLINK_FRAME_MS, art.nextFrameMs)
        art.draw(c, r, Cena(speed = 0.0, turn = 1, flash = 1), 2_300L, moving = true)
        assertEquals(0L, art.nextFrameMs)
    }

    /** As linhas da faixa como o painel: 1 vista, 0 não vista, 3 sendo cruzada (o volante vibrou em 14/12, 18h51). */
    @Test
    fun linhasDaFaixa() {
        assertTrue(Cena(rightLine = 3).departRight)
        assertFalse(Cena(rightLine = 1).departRight)
        assertTrue(Cena(lanePos = 2).departLeft)
        assertFalse(Cena(leftLine = 0, rightLine = 0).departLeft)
    }

    /** "painel cena" traz as linhas da faixa pelo número da função. */
    @Test
    fun painelCenaComAsLinhas() {
        com.wesley.carhome.fakecar.FakeCar.reset()
        com.wesley.carhome.fakecar.FakeCar.features[828375052] = 1
        val r = CarBus(CarContext(app), "com.wesley.carhome.fakecar.").handle(listOf("painel", "cena"))
        val s = CarState(r).scene!!
        assertEquals(r.toString(), 1, s.leftLine)
    }
}
