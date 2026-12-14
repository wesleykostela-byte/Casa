package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
@RoboConfig(sdk = [34], application = Application::class)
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
}
