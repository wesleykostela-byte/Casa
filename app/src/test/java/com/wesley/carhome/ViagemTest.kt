package com.wesley.carhome

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Config as RoboConfig

/** A conta da viagem (aba Viagem, v71) com leituras de mentira do vigia do carro. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class ViagemTest {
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
        // 12/12/2026, 05:11
        wall = java.util.Calendar.getInstance().apply { set(2026, 11, 12, 5, 11, 0) }.timeInMillis
    }

    /** Uma leitura: [secs] depois da anterior (no relógio da central e no comum). */
    private fun read(
        secs: Long, on: Boolean = true, speed: Double = 0.0, ev: Boolean? = null, rpm: Int? = null,
        odo: Int? = null, fuel: Int? = null, battery: Double? = null,
    ) {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(secs))
        wall += secs * 1000
        val o = JSONObject().put("energia", if (on) 3 else 0).put("velocidade", speed)
        ev?.let { o.put("modo_ev", it) }
        rpm?.let { o.put("motor_rpm", it) }
        odo?.let { o.put("hodometro", it) }
        fuel?.let { o.put("tanque", it) }
        battery?.let { o.put("bateria", it) }
        Viagem.onReading(app, CarState(o), full = odo != null || fuel != null || battery != null, now = wall)
    }

    /** v76: a distância no HEV separada (para o consumo real); sem o modo informado, não entra no HEV. */
    @Test
    fun contaOHevSeparado() {
        read(0, speed = 60.0, ev = true, rpm = 0, odo = 2000, fuel = 70)
        repeat(12) { read(5, speed = 60.0, ev = true, rpm = 0) }
        repeat(24) { read(5, speed = 90.0, ev = false, rpm = 1800) }
        repeat(12) { read(5, speed = 60.0) }
        read(5, speed = 60.0, odo = 2005, fuel = 69)
        val t = Viagem.current(app)!!
        assertEquals(3.0, t.hevKm, 0.15)
        assertTrue(t.otherKm > t.hevKm + 0.8)
        assertEquals(t.km * t.hevKm / (t.evKm + t.otherKm), t.hevOdoKm, 0.001)
        // viagem gravada antes da v76 (sem km_hev): o que não era EV conta como HEV
        val old = Viagem.Trip.fromJson(t.toJson().apply { remove("km_hev") })
        assertEquals(t.otherKm, old.hevKm, 0.001)
    }

    @Test
    fun contaKmEvMotorETanque() {
        assertNull(Viagem.current(app))
        // saída: EV, 60 km/h, motor parado
        read(0, speed = 60.0, ev = true, rpm = 0, odo = 1000, fuel = 80, battery = 90.0)
        repeat(12) { read(5, speed = 60.0, ev = true, rpm = 0) } // 1 minuto a 60 km/h: 1 km no EV
        // HEV a 90 km/h com o motor ligado por 2 minutos: 3 km
        repeat(24) { read(5, speed = 90.0, ev = false, rpm = 1800) }
        read(5, speed = 90.0, ev = false, rpm = 1800, odo = 1004, fuel = 78, battery = 60.0)

        val t = Viagem.current(app)!!
        assertEquals(4.0, t.km, 0.001)
        // (o trecho da troca de modo conta no modo de antes: 1,1 de 4,1 km)
        assertEquals(0.27, t.evShare!!, 0.01)
        assertEquals(2.0 * 48 / 100, t.liters, 0.001)
        // 3 minutos ligado, 2 deles com o motor
        assertEquals(185_000L, t.onMs)
        assertEquals(2.0 / 3.0, t.engineShare!!, 0.05)
        assertEquals(90.0, t.startBattery!!, 0.01)
        assertEquals(60.0, t.battery!!, 0.01)

        // parada para abastecer (carro desligado 20 min) e volta com o tanque cheio (v85: o salto do ponteiro vale quando a
        // leitura seguinte confirma)
        read(60, on = false)
        read(20 * 60, speed = 0.0, ev = false, rpm = 0, odo = 1004, fuel = 100)
        read(60, speed = 0.0, ev = false, rpm = 0, odo = 1004, fuel = 100)
        val after = Viagem.current(app)!!
        assertEquals(1, after.refuels.size)
        assertEquals(78, after.refuels[0].fromPct)
        assertEquals(100, after.refuels[0].toPct)
        // o gasto continua o de antes (o abastecimento não conta) e o trecho novo começa do cheio
        assertEquals(2.0 * 48 / 100, after.liters, 0.001)
        read(60, speed = 100.0, ev = false, rpm = 2000, odo = 1006, fuel = 97)
        assertEquals(5.0 * 48 / 100, Viagem.current(app)!!.liters, 0.001)
        assertEquals(6.0, Viagem.current(app)!!.km, 0.001)
        // a parada desligada não entra no tempo ligado
        assertTrue(Viagem.current(app)!!.onMs < 6 * 60_000L)
    }

    @Test
    fun guardadaNoAparelhoERecomecaDepoisDe6Horas() {
        read(0, speed = 50.0, ev = true, rpm = 0, odo = 500, fuel = 60, battery = 80.0)
        read(5, speed = 50.0, ev = true, rpm = 0, odo = 502, fuel = 60)
        val started = Viagem.current(app)!!.startedAt
        // o app fechado e reaberto pela central: a viagem continua
        Viagem.forgetMemory()
        val back = Viagem.current(app)
        assertNotNull(back)
        assertEquals(started, back!!.startedAt)
        assertEquals(2.0, back.km, 0.001)

        // 5 horas desligado: a mesma viagem
        read(60, on = false)
        read(5 * 3600, speed = 0.0, ev = true, odo = 502, fuel = 60)
        assertEquals(started, Viagem.current(app)!!.startedAt)
        // mais de 6 horas desligado: viagem nova
        read(60, on = false)
        read(7 * 3600, speed = 0.0, ev = true, odo = 502, fuel = 60)
        val fresh = Viagem.current(app)!!
        assertTrue(fresh.startedAt > started)
        assertEquals(0.0, fresh.km, 0.001)
    }

    @Test
    fun relogioDoCarroVoltandoUmaHoraNaoRecomeca() {
        read(0, speed = 50.0, ev = false, rpm = 1500, odo = 800, fuel = 50)
        val started = Viagem.current(app)!!.startedAt
        wall -= 60 * 60_000L // em 12/12 o horário da central voltou uma hora sozinho
        read(5, speed = 50.0, ev = false, rpm = 1500, odo = 801, fuel = 50)
        assertEquals(started, Viagem.current(app)!!.startedAt)
        assertEquals(1.0, Viagem.current(app)!!.km, 0.001)
    }

    @Test
    fun botaoNovaViagemApaga() {
        read(0, speed = 50.0, odo = 100, fuel = 50)
        assertNotNull(Viagem.current(app))
        Viagem.reset(app)
        assertNull(Viagem.current(app))
        Viagem.forgetMemory()
        assertNull(Viagem.current(app))
    }

    @Test
    fun precoDoLitroEContas() {
        assertEquals(6.39, Viagem.price("6,39")!!, 0.001)
        assertEquals(6.39, Viagem.price("R$ 6.39")!!, 0.001)
        assertNull(Viagem.price(""))
        assertNull(Viagem.price("abc"))
        assertNull(Viagem.price("639")) // fora do razoável: provavelmente faltou a vírgula
        assertEquals("R$ 230", Viagem.money(230.04))
        assertEquals("R$ 12,50", Viagem.money(12.5))
        assertEquals("9 h 12 min", Viagem.duration((9 * 60 + 12) * 60_000L))
        assertEquals("47 min", Viagem.duration(47 * 60_000L))
        // casa a 548 km em linha reta: uns 712 km pela estrada
        assertEquals(712, Viagem.roadKm(548_000f))
    }
}
