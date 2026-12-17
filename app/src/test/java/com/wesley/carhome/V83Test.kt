package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 83 (13/12, 21h): a viagem começou de manhã, antes da v81, e a bateria que caiu de 82% para 31% não entrava no
 * desconto (a soma só começou na atualização). O consumo da gasolina ficava inflado, parecido com o da BYD.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V83Test {
    /** v91: estes testes contam 0,48 L por ponto do ponteiro (a conta de antes da bomba, [Tanque]). */
    @org.junit.Before
    fun litrosPorPontoDeAntes() {
        Tanque.forTest(0.48, 0.48)
    }

    @org.junit.After
    fun litrosPorPontoDeVolta() {
        Tanque.forgetForTest()
    }

    @Test
    fun viagemQueComecouAntesDaAtualizacao() {
        // 263 km, tanque de 75% para 53% (10,56 L); a soma da v81 só pegou 3 pontos, mas a bateria caiu 51 desde a saída
        val t = Viagem.Trip(
            startedAt = 0L, lastOnAt = 1L, startOdo = 11201, odo = 11464, startFuel = 75, fuel = 53, segStartFuel = 75,
            startBattery = 82.0, battery = 31.0, batUsedPct = 3.0,
        )
        assertEquals(51.0, t.batUsed, 0.001)
        // sem os km por ponto medidos: 1,2 km por ponto
        assertEquals(263.0 - 51.0 * 1.2, t.fuelKm, 0.001)
        assertEquals((263.0 - 61.2) / 10.56, Consumo.compute(emptyList(), t).hevKmL!!, 0.001)
    }

    @Test
    fun cargaNaTomadaNoMeioDaViagemContinuaPelaSoma() {
        // saiu com 50%, gastou 13 pontos com o carro ligado e carregou na tomada até 85%: a queda (-35) não vale, a soma sim
        val t = Viagem.Trip(startedAt = 0L, lastOnAt = 1L, startBattery = 50.0, battery = 85.0, batUsedPct = 13.0)
        assertEquals(13.0, t.batUsed, 0.001)
        // sem a leitura da bateria: a soma
        assertEquals(7.0, Viagem.Trip(startedAt = 0L, lastOnAt = 1L, batUsedPct = 7.0).batUsed, 0.001)
    }
}
