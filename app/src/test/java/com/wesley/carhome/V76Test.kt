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
import org.robolectric.annotation.Config as RoboConfig

/** Versão 76: o consumo real (km no HEV pelos litros do tanque) e a autonomia do tanque por ele. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V76Test {
    /** v91: estes testes contam 0,48 L por ponto do ponteiro (a conta de antes da bomba, [Tanque]). */
    @org.junit.Before
    fun litrosPorPontoDeAntes() {
        Tanque.forTest(0.48, 0.48)
    }

    @org.junit.After
    fun litrosPorPontoDeVolta() {
        Tanque.forgetForTest()
    }


    /**
     * Uma viagem de 80 km pelo hodômetro, com o tanque de 80% para 76% (1,92 L) e 20 pontos da bateria gastos a 1 km por
     * ponto: 20 km da bateria e 60 da gasolina (v81: a conta é pela bateria, não mais pelo modo HEV).
     */
    private fun trip(fuel: Int = 76) = Viagem.Trip(
        startedAt = 0L, lastOnAt = 0L, startOdo = 1000, odo = 1080, startFuel = 80, fuel = fuel, segStartFuel = 80,
        evKm = 20.0, otherKm = 60.0, hevKm = 60.0, batUsedPct = 20.0, kmPerPct = 1.0,
    )

    @Test
    fun consumoRealSoComLitrosSuficientes() {
        val t = trip()
        assertEquals(60.0, t.hevOdoKm, 0.001)
        assertEquals(60.0, t.fuelKm, 0.001)
        // 1,92 L: pouco para a conta
        val r = Consumo.compute(emptyList(), t)
        assertNull(r.hevKmL)
        assertNull(r.overallKmL)
        assertEquals(1.92, r.liters, 0.001)
        // sem medição: o consumo conservador de estrada (16 km/l), marcado como estimado
        val est = Autonomia.tank(75, r)!!
        assertFalse(est.measured)
        assertEquals(576, est.km)
        assertTrue(Consumo.describe(r), Consumo.describe(r).contains("medindo"))

        // com uma viagem anterior (300 km, 240 no HEV, 14,4 L). v86: a de agora (1,92 L, menos de 5 pontos do tanque) ainda
        // não entra: HEV 240 / 14,4 L; geral 300 / 14,4 L
        val r2 = Consumo.compute(listOf(Consumo.Rec(0L, 300.0, 240.0, 14.4)), t)
        assertEquals(240.0 / 14.4, r2.hevKmL!!, 0.001)
        assertEquals(300.0 / 14.4, r2.overallKmL!!, 0.001)
        // o tanque com 75% (36 L) pelo consumo no HEV
        assertEquals(Math.round(36.0 * 240.0 / 14.4).toInt(), Autonomia.tank(75, r2)!!.km)
        assertTrue(Autonomia.tank(75, r2)!!.measured)
        assertNull(Autonomia.tank(null, r2))
        assertTrue(Consumo.describe(r2), Consumo.describe(r2).startsWith("consumo real: 16,7 km/l no HEV, 20,8 km/l no geral"))
        // com 5 pontos ou mais gastos, ela entra: (240 + 60) / (14,4 + 2,4); geral (300 + 80) / 16,8
        val r3 = Consumo.compute(listOf(Consumo.Rec(0L, 300.0, 240.0, 14.4)), trip(fuel = 75))
        assertEquals(300.0 / 16.8, r3.hevKmL!!, 0.001)
        assertEquals(380.0 / 16.8, r3.overallKmL!!, 0.001)
    }

    @Test
    fun contaForaDoPossivelNaoAparece() {
        // 600 km no HEV com 6 L (100 km/l): tanque mal lido, não mostra
        val r = Consumo.compute(listOf(Consumo.Rec(0L, 600.0, 600.0, 6.0)), null)
        assertNull(r.hevKmL)
        assertEquals(100.0, r.overallKmL!!, 0.001)
        // quase tudo no EV: o geral alto aparece, o HEV (poucos km) não
        val ev = Consumo.compute(listOf(Consumo.Rec(0L, 500.0, 10.0, 6.0)), null)
        assertNull(ev.hevKmL)
        assertNotNull(ev.overallKmL)
    }

    @Test
    fun janelaDeUns100Litros() {
        val list = MutableList(10) { Consumo.Rec(it.toLong(), 200.0, 150.0, 12.0) }
        Consumo.trim(list)
        // sai a mais antiga enquanto as mais novas já somam 100 L
        assertEquals(9, list.size)
        assertEquals(1L, list.first().at)
        val many = MutableList(50) { Consumo.Rec(it.toLong(), 10.0, 5.0, 0.5) }
        Consumo.trim(many)
        assertEquals(40, many.size)
    }

    @Test
    fun viagemTerminadaEntraNaConta() {
        val app = RuntimeEnvironment.getApplication()
        Viagem.init(app)
        Consumo.forgetMemory()
        val before = Consumo.real(null)
        Consumo.onTripEnd(trip())
        // v81: 300 km com 60 pontos de bateria gastos a 1 km por ponto: 240 km da gasolina
        Consumo.onTripEnd(Viagem.Trip(startedAt = 0L, lastOnAt = 1L, startOdo = 1080, odo = 1380, startFuel = 76, fuel = 46, segStartFuel = 76, evKm = 60.0, otherKm = 240.0, hevKm = 240.0, batUsedPct = 60.0, kmPerPct = 1.0))
        // e continua depois de reabrir o app (guardado no aparelho)
        Consumo.forgetMemory()
        val r = Consumo.real(null)
        assertEquals(before.liters + 1.92 + 14.4, r.liters, 0.001)
        assertEquals(before.hevKm + 60.0 + 240.0, r.hevKm, 0.001)
        assertNotNull(r.hevKmL)
    }

    @Test
    fun abrirAppPeloNomeFalado() {
        val apps = listOf(
            "CamSam PLUS" to "com.camsam.plus", "Spotify" to "com.spotify.music", "YouTube" to "com.google.android.youtube",
            "Waze" to "com.waze", "Música" to "com.byd.music",
        )
        assertEquals("com.spotify.music", AbrirApp.best("Spotify", apps)?.second)
        assertEquals("com.spotify.music", AbrirApp.best("o spotify", apps)?.second)
        assertEquals("com.google.android.youtube", AbrirApp.best("youtube", apps)?.second)
        assertEquals("com.byd.music", AbrirApp.best("musica", apps)?.second)
        assertEquals("com.camsam.plus", AbrirApp.best("camsam", apps)?.second)
        assertNull(AbrirApp.best("Netflix", apps))
        // as abas do Jarvis pelo nome falado, com ou sem acento
        assertEquals(Abas.ESTRADA, AbrirApp.tabFor("Estrada"))
        assertEquals(Abas.ESTRADA, AbrirApp.tabFor("a aba estrada"))
        assertEquals(Abas.ULTIMA_HORA, AbrirApp.tabFor("ultima hora"))
        assertEquals(Abas.PORTAO, AbrirApp.tabFor("Portão"))
        assertNull(AbrirApp.tabFor("Spotify"))
        assertNull(AbrirApp.tabFor(null))
    }

    @Test
    fun legendaDoTanque() {
        val ctx = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val v = EstradaView(ctx)
        fun data(range: Int?, real: Boolean) = EstradaData(
            "", null, null, false, null, null, null, null, 75, range, null, null, List(4) { null }, List(4) { false }, null, null,
            fuelRangeReal = real,
        )
        assertEquals("tanque · 619 km", v.tankCaption(data(619, true)))
        assertEquals("tanque · 576 km (estimado)", v.tankCaption(data(576, false)))
        assertEquals("tanque", v.tankCaption(data(null, false)))
    }
}
