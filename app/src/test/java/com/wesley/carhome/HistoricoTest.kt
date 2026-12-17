package com.wesley.carhome

import android.app.Application
import org.json.JSONArray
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
import org.robolectric.annotation.Config as RoboConfig

/** Os históricos das abas Última hora, Pneus e Portão (v72). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class HistoricoTest {
    private lateinit var app: Application
    private val t0 = java.util.Calendar.getInstance().apply { set(2026, 11, 12, 20, 0, 0) }.timeInMillis
    private val min = 60_000L
    private val day = 24 * 60 * min

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        Guardar.init(app)
        UltimaHora.forgetMemory()
        PneusLog.forgetMemory()
        PortaoLog.clearAll()
        listOf("ultima-hora.json", "pneus-historico.json").forEach { java.io.File(app.filesDir, it).delete() }
    }

    private fun car(on: Boolean = true, speed: Double = 0.0, ev: Boolean? = null, rpm: Int? = null, tyres: List<Int?>? = null) =
        CarState(JSONObject().put("energia", if (on) 3 else 0).put("velocidade", speed).apply {
            ev?.let { put("modo_ev", it) }
            rpm?.let { put("motor_rpm", it) }
            tyres?.let { put("pneus", JSONArray(it)) }
        })

    @Test
    fun ultimaHoraContaMotorKmParadasELeituraParada() {
        var t = t0
        // 10 min no EV a 60 km/h (10 km), motor parado
        repeat(60) { UltimaHora.onReading(app, car(speed = 60.0, ev = true, rpm = 0), t, battery = 46.0); t += 10_000L }
        // 20 min no HEV a 90 km/h com o motor ligado (30 km), com a leitura parada 60 s no meio
        repeat(120) { i ->
            if (i in 50..55) { t += 10_000L; return@repeat }
            UltimaHora.onReading(app, car(speed = 90.0, ev = false, rpm = 1800), t, battery = 45.0)
            t += 10_000L
        }
        // 4 min parado, carro ligado
        repeat(24) { UltimaHora.onReading(app, car(speed = 0.0, ev = true, rpm = 0), t, battery = 44.0); t += 10_000L }
        UltimaHora.onReading(app, car(speed = 30.0, ev = true, rpm = 0), t, battery = 44.0)

        val list = UltimaHora.snapshot(app, t)
        val sum = UltimaHora.summary(list)
        assertEquals(1, sum.gaps.size)
        assertEquals(70_000L, sum.gaps[0].second - sum.gaps[0].first)
        // o trecho da leitura parada não entra na conta: 20 min menos 70 s de motor ligado
        assertEquals((20 * 60 - 70) * 1000L, sum.engineMs)
        assertTrue(sum.engineKnown)
        assertEquals(10.0 + 0.125, sum.evKm, 0.2)
        assertEquals(1, sum.stops)
        assertTrue(sum.stopMs in 3 * min..5 * min)

        // o app reaberto: a última hora continua
        UltimaHora.flush(t)
        UltimaHora.forgetMemory()
        assertEquals(list.size, UltimaHora.snapshot(app, t).size)
    }

    @Test
    fun appReabertoNaoEhLeituraParada() {
        var t = t0
        repeat(6) { UltimaHora.onReading(app, car(speed = 0.0, ev = true, rpm = 0), t); t += 10_000L }
        // o Jarvis fecha e reabre para destravar o volante: 31 s sem amostra, e a próxima é a primeira desta abertura
        UltimaHora.newRun()
        t += 21_000L
        repeat(6) { UltimaHora.onReading(app, car(speed = 0.0, ev = true, rpm = 0), t); t += 10_000L }
        val sum = UltimaHora.summary(UltimaHora.snapshot(app, t))
        assertTrue(sum.gaps.isEmpty())
        assertEquals(1, sum.restarts.size)
        assertEquals(31_000L, sum.restarts[0].second - sum.restarts[0].first)
        // guardado e lido de volta, a marca continua
        UltimaHora.flush(t)
        UltimaHora.forgetMemory()
        assertEquals(1, UltimaHora.summary(UltimaHora.snapshot(app, t)).restarts.size)
    }

    @Test
    fun ultimaHoraDesligadoNaoEhLeituraParada() {
        var t = t0
        repeat(6) { UltimaHora.onReading(app, car(speed = 40.0, ev = true, rpm = 0), t); t += 10_000L }
        UltimaHora.onReading(app, car(on = false), t)
        t += 20 * min
        repeat(6) { UltimaHora.onReading(app, car(speed = 40.0, ev = true, rpm = 0), t); t += 10_000L }
        val sum = UltimaHora.summary(UltimaHora.snapshot(app, t))
        assertTrue(sum.gaps.isEmpty())
        // desligado 20 minutos conta como uma parada
        assertEquals(1, sum.stops)
        // amostras a cada 10 s, não a cada leitura de 5 s
        UltimaHora.onReading(app, car(speed = 40.0, ev = true, rpm = 0), t - 5_000L)
        assertEquals(13, UltimaHora.snapshot(app, t).size)
    }

    @Test
    fun pneuPerdendoPressaoDevagar() {
        // 7 dias, duas leituras por dia: o traseiro direito cai de 34 para 30 psi; os outros ficam em 35
        var t = t0 - 7 * day
        repeat(15) { k ->
            val rr = ((34.0 - 4.0 * k / 14) / 0.145038).toInt()
            PneusLog.onReading(app, car(tyres = listOf(241, 241, 241, rr)), t)
            t += day / 2
        }
        val list = PneusLog.snapshot(app)
        assertEquals(15, list.size)
        val stable = PneusLog.trend(list, 0, t)
        assertNotNull(stable)
        assertTrue(stable!!.stable)
        assertFalse(stable.leaking)
        val rr = PneusLog.trend(list, 3, t)!!
        assertTrue(rr.leaking)
        assertEquals(-0.57, rr.perDay, 0.08)
        // a cada 2 horas no máximo
        PneusLog.onReading(app, car(tyres = listOf(241, 241, 241, 207)), t - day / 2 + 30 * min)
        assertEquals(15, PneusLog.snapshot(app).size)
        // poucos dados: sem tendência
        assertNull(PneusLog.trend(list.takeLast(3), 3, t))
        // fica guardado
        PneusLog.forgetMemory()
        assertEquals(15, PneusLog.snapshot(app).size)
    }

    @Test
    fun historicoDoPortao() {
        val a = PortaoLog.command(close = true, origin = "voz", now = t0)
        PortaoLog.result(a, "o sensor de fechado confirmou em 14 s", true)
        PortaoLog.refused(close = false, origin = "pergunta ao chegar", why = "longe de casa", now = t0 + min)
        PortaoLog.manual(closed = true, now = t0 + 2 * min)
        PortaoLog.forgetMemory()
        val list = PortaoLog.snapshot(app)
        assertEquals(3, list.size)
        assertEquals("Fechar", list[0].what)
        assertEquals(1, list[0].tone)
        assertEquals("o sensor de fechado confirmou em 14 s", list[0].result)
        assertEquals(2, list[1].tone)
        assertTrue(list[1].result.startsWith("não acionei"))
        assertEquals("Marcado fechado", list[2].what)
        // guarda só as últimas 60
        repeat(70) { PortaoLog.command(close = it % 2 == 0, origin = "tela", now = t0 + (10 + it) * min) }
        assertEquals(PortaoLog.MAX, PortaoLog.snapshot(app).size)
    }
}
