package com.wesley.carhome

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.pm.PackageInfoCompat
import com.wesley.carhome.fakecar.FakeCar
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.robolectric.annotation.Config as RoboConfig

/**
 * As funções do carro contra um carro de mentira (pacote fakecar, com as mesmas classes e métodos
 * das classes android.hardware.bydauto da central): leitura, janelas, ar, porta-malas, as frases
 * e a conversa do app com o ajudante pela porta local.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class CarroTest {
    private val fake = "com.wesley.carhome.fakecar."
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        FakeCar.reset()
    }

    private fun bus() = CarBus(CarContext(app), fake)

    @Test
    fun appComumERecusadoEOContextoDoCarroPassa() {
        assumeTrue(app.checkCallingOrSelfPermission(FakeCar.PERMISSION) == PackageManager.PERMISSION_DENIED)
        val plain = CarBus(app, fake)
        val r = plain.read(full = false)
        assertTrue(plain.problems.toString(), plain.problems["bodywork"].orEmpty().contains("SecurityException"))
        assertTrue(r.getJSONArray("janelas").isNull(0))

        FakeCar.windows[0] = 30
        val ok = bus().read(full = false)
        assertEquals(30, ok.getJSONArray("janelas").getInt(0))
    }

    @Test
    fun leTudo() {
        FakeCar.windows[0] = 30
        FakeCar.acOn = 1
        FakeCar.acTemp = 21
        val s = CarState(bus().read(full = true))
        assertEquals(80.4, s.battery!!, 0.01)
        assertEquals(62, s.fuel)
        assertEquals(625, s.range)
        assertEquals(31, s.outside)
        assertEquals("P", s.gear)
        assertEquals(true, s.on)
        assertEquals(30, s.windows[0])
        assertNull("65535 é 'sem leitura'", s.fuelUse)
        assertEquals(listOf(250, 252, 245, 180), s.tyres)
        val text = s.summary()
        assertTrue(text, text.contains("Bateria 80%, autonomia elétrica 85 km."))
        assertTrue(text, text.contains("Autonomia total 625 km."))
        assertTrue(text, text.contains("Ar-condicionado ligado em 21 °C"))
        assertTrue(text, text.contains("do motorista 30% aberta"))
        assertTrue(text, text.contains("pressão baixa no traseiro direito"))
        assertEquals("Pneu com pressão baixa" to true, s.chip())
        File("build/telas").mkdirs()
        File("build/telas/carro-resumo.txt").writeText(text)
    }

    @Test
    fun fechaTodasAsJanelasDeUmaVez() {
        FakeCar.windows = intArrayOf(100, 20, 40, 5)
        val r = bus().handle(listOf("janelas", "0,1,2,3", "fechar"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        assertEquals(listOf(0, 0, 0, 0), FakeCar.windows.toList())
        assertTrue(FakeCar.calls.toString(), FakeCar.calls.contains("setAllWindowState(2,2,2,2)"))
        val text = CarVoice.windowsResult(listOf(0, 1, 2, 3), "fechar", null, r)
        assertTrue(text, text.startsWith("Fechando todas as janelas."))
    }

    @Test
    fun soMexeNasJanelasQuePrecisam() {
        FakeCar.windows = intArrayOf(100, 0, 40, 0)
        val r = bus().handle(listOf("janelas", "0,1,2,3", "fechar"))
        assertTrue(r.getBoolean("ok"))
        assertEquals(listOf("setBodyWindowCtrlState(1,2)", "setBodyWindowCtrlState(3,2)"), FakeCar.calls.filter { it.startsWith("set") })
    }

    @Test
    fun janelaJaFechada() {
        val r = bus().handle(listOf("janelas", "0", "fechar"))
        assertTrue(r.getBoolean("ja_estava"))
        assertTrue(FakeCar.calls.none { it.startsWith("setBody") || it.startsWith("setAll") })
        assertEquals("A janela do motorista já estava fechada.", CarVoice.windowsResult(listOf(0), "fechar", null, r))
    }

    /** Depois de o carro aceitar, só diz o que mandou: não fica acompanhando a janela andar. */
    @Test
    fun soMandaOComandoSemAcompanhar() {
        FakeCar.windowsStuck = true
        val started = System.currentTimeMillis()
        val r = bus().handle(listOf("janelas", "1", "abrir"))
        assertTrue(System.currentTimeMillis() - started < 1500)
        assertTrue(r.getBoolean("ok"))
        assertEquals("Abrindo a janela do passageiro.", CarVoice.windowsResult(listOf(1), "abrir", null, r))
    }

    @Test
    fun pontoExatoFechandoOuJaNoPonto() {
        FakeCar.windows[0] = 100
        val r = bus().handle(listOf("janelas", "0", "pct", "30"))
        assertEquals("Fechando a janela do motorista até 30%.", CarVoice.windowsResult(listOf(0), "pct", 30, r))
        FakeCar.windows[0] = 50
        val r2 = bus().handle(listOf("janelas", "0", "pct", "50"))
        assertTrue(r2.getBoolean("ja_estava"))
        assertEquals("A janela do motorista já estava em 50%.", CarVoice.windowsResult(listOf(0), "pct", 50, r2))
    }

    @Test
    fun janelaNoPontoExatoEPedidoApagado() {
        val r = bus().handle(listOf("janelas", "0", "pct", "30"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        assertFalse(r.optBoolean("aproximado"))
        assertEquals(30, FakeCar.windows[0])
        assertTrue(FakeCar.calls.toString(), FakeCar.calls.contains("set(1001,1276219408,30)"))
        assertTrue(FakeCar.calls.toString(), FakeCar.calls.contains("set(1001,1276219408,255)"))
        assertEquals("Abrindo a janela do motorista até 30%.", CarVoice.windowsResult(listOf(0), "pct", 30, r))
    }

    @Test
    fun temperaturaTentaAOrigemDeVoz() {
        FakeCar.acOn = 1
        FakeCar.tempOnlyFromVoice = true
        val r = bus().handle(listOf("ar", "temp", "20"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        assertEquals(20, FakeCar.acTemp)
        assertTrue(FakeCar.calls.contains("setAcTemperature(1,20,0,1)"))
        assertTrue(FakeCar.calls.contains("setAcTemperature(1,20,1,1)"))
    }

    @Test
    fun temperaturaForaDaFaixaLigaOArEVentilacao() {
        val r = bus().handle(listOf("ar", "temp", "40"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        assertEquals(33, FakeCar.acTemp)
        assertEquals(1, FakeCar.acOn)
        val r2 = bus().handle(listOf("ar", "vento", "5"))
        assertTrue(r2.getBoolean("ok"))
        assertEquals(5, FakeCar.fan)
        assertTrue(FakeCar.calls.contains("setAcWindLevel(0,5)"))
        val r3 = bus().handle(listOf("ar", "desliga"))
        assertTrue(r3.getBoolean("ok"))
        assertEquals(0, FakeCar.acOn)
    }

    @Test
    fun portaMalasSoComOCarroParado() {
        FakeCar.speed = 30.0
        FakeCar.gear = 4
        val r = bus().handle(listOf("portamalas", "abre"))
        assertFalse(r.getBoolean("ok"))
        assertEquals("andando", r.getString("erro"))
        assertEquals(0, FakeCar.doors[5])
        FakeCar.speed = 0.0
        FakeCar.gear = 1
        val r2 = bus().handle(listOf("portamalas", "abre"))
        assertTrue(r2.toString(), r2.getBoolean("ok"))
        assertEquals(1, FakeCar.doors[5])
    }

    @Test
    fun pedidoEstranhoNaoQuebra() {
        assertFalse(bus().handle(listOf("janelas", "9", "abrir")).getBoolean("ok"))
        assertFalse(bus().handle(listOf("janelas", "0", "voar")).getBoolean("ok"))
        assertFalse(bus().handle(listOf("explodir")).getBoolean("ok"))
        assertEquals(listOf(0, 0, 0, 0), FakeCar.windows.toList())
    }

    @Test
    fun avisoAoDesligar() {
        assertEquals(
            "Atenção: ficou aberta a janela traseira direita. Quer que eu feche a janela?",
            CarWatch.warningText(listOf(3), emptyList()),
        )
        assertEquals(
            "Atenção: ficaram abertas as janelas da frente. O porta-malas está aberto. Quer que eu feche as janelas?",
            CarWatch.warningText(listOf(0, 1), listOf("o porta-malas")),
        )
        assertEquals("Atenção: o porta-malas está aberto.", CarWatch.warningText(emptyList(), listOf("o porta-malas")))
    }

    @Test
    fun nomesDasJanelas() {
        assertEquals("todas as janelas", CarState.windowsName(listOf(0, 1, 2, 3)))
        assertEquals("a janela do motorista e a traseira esquerda", CarState.windowsName(listOf(0, 2)))
        assertEquals("a janela do motorista, a do passageiro e a traseira direita", CarState.windowsName(listOf(0, 1, 3)))
        assertEquals("as janelas de trás", CarState.windowsName(listOf(3, 2)))
    }

    @Test
    fun frasesDeMusica() {
        assertEquals("proxima", Musica.parse("Jarvis, próxima música"))
        assertEquals("proxima", Musica.parse("pula a música"))
        assertEquals("proxima", Musica.parse("troca de música"))
        assertEquals("anterior", Musica.parse("volta a música"))
        assertEquals("anterior", Musica.parse("Música anterior."))
        assertEquals("pausar", Musica.parse("pausa a música"))
        assertEquals("tocar", Musica.parse("continua a música"))
        assertEquals("tocar", Musica.parse("volta a tocar"))
        // pedidos maiores vão para o Claude
        assertNull(Musica.parse("toca música do Legião Urbana"))
        assertNull(Musica.parse("abre o portão"))
        assertNull(Musica.parse("para"))
    }

    @Test
    fun portaoLiberadoDeLongeSoComPin() {
        Brain.reload(app)
        Brain.cfg.gateRemoteUntil = 0L
        Brain.cfg.gatePinLockLeftMs = 0L
        // sem PIN cadastrado não libera
        assertFalse(Brain.cfg.hasGatePin())
        assertTrue(Brain.unlockRemoteGate("1234").startsWith("Cadastre um PIN"))
        assertEquals(0, Brain.remoteLeft())
        Brain.cfg.setGatePin("4321")
        // PIN errado não libera; três erros bloqueiam
        assertEquals("PIN errado.", Brain.unlockRemoteGate("1111"))
        assertEquals(0, Brain.remoteLeft())
        // certo: 2 comandos em 5 minutos
        val said = Brain.unlockRemoteGate("4321")
        assertTrue(said, said.startsWith("Portão liberado de longe até"))
        assertEquals(2, Brain.remoteLeft())
        // passou do prazo: bloqueia de novo
        Brain.cfg.gateRemoteUntil = System.currentTimeMillis() - 1
        assertEquals(0, Brain.remoteLeft())
        Brain.unlockRemoteGate("0000"); Brain.unlockRemoteGate("0000")
        assertTrue(Brain.unlockRemoteGate("0000").contains("bloqueado por 5 minutos"))
        assertTrue(Brain.unlockRemoteGate("4321").startsWith("O PIN está bloqueado"))
        // o PIN não fica guardado como número
        val prefs = app.getSharedPreferences("carhome", android.content.Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(prefs.contains("4321"))
    }

    /** De ponta a ponta: o app (CarLink) fala com o ajudante (CarHelper) pela porta local, com a senha. */
    @Test
    fun appFalaComOAjudantePelaPortaLocal() {
        val token = Config(app).carToken()
        val version = PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", CarLink.PORT), 8)
        }
        val ht = HandlerThread("carro-teste").apply { start() }
        Thread { CarHelper.serve(server, token, version, bus(), Handler(ht.looper), exitOnQuit = false) }
            .apply { isDaemon = true; start() }
        try {
            val r = CarLink.request(app, "ler")
            assertTrue(r.toString(), r.getBoolean("ok"))
            assertEquals("ajudante", CarLink.route)
            assertEquals(62, CarLink.full!!.fuel)

            FakeCar.windows = intArrayOf(0, 0, 0, 100)
            val text = CarVoice.windows(app, "traseira_direita", "fechar", null)
            assertTrue(text, text.startsWith("Fechando a janela traseira direita."))
            assertEquals(0, FakeCar.windows[3])

            // senha errada: o ajudante responde que não e não faz nada
            FakeCar.windows = intArrayOf(0, 0, 0, 0)
            val wrong = Socket("127.0.0.1", CarLink.PORT).use { s ->
                s.getOutputStream().write("senhaerrada janelas 0,1,2,3 abrir\n".toByteArray())
                s.getOutputStream().flush()
                BufferedReader(InputStreamReader(s.getInputStream())).readLine()
            }
            assertTrue(wrong, wrong.contains("\"senha\""))
            assertEquals(listOf(0, 0, 0, 0), FakeCar.windows.toList())

            // v106 (auditoria EST-02): o pedido que chega depois de o app desistir dele não mexe no carro
            // (v117: o prazo é pelo relógio desde que a central ligou; no teste ele só anda com o sleep)
            android.os.SystemClock.sleep(5_000L)
            val late = Socket("127.0.0.1", CarLink.PORT).use { s ->
                s.getOutputStream().write("$token janelas 0,1,2,3 abrir ${CarHelper.DEADLINE}${CarHelper.now() - 1000}\n".toByteArray())
                s.getOutputStream().flush()
                BufferedReader(InputStreamReader(s.getInputStream())).readLine()
            }
            assertTrue(late, late.contains("\"vencido\""))
            assertEquals(listOf(0, 0, 0, 0), FakeCar.windows.toList())
            // dentro do prazo, vale
            val onTime = Socket("127.0.0.1", CarLink.PORT).use { s ->
                s.getOutputStream().write("$token janelas 3 abrir ${CarHelper.DEADLINE}${CarHelper.now() + 20_000}\n".toByteArray())
                s.getOutputStream().flush()
                BufferedReader(InputStreamReader(s.getInputStream())).readLine()
            }
            assertTrue(onTime, JSONObject(onTime).getBoolean("ok"))
            assertEquals(100, FakeCar.windows[3])
        } finally {
            server.close()
            ht.quitSafely()
        }
    }

    /**
     * Música baixa enquanto a janelinha está aberta: o som de navegação mudo liga, não liga duas vezes e
     * desliga. (Se o Robolectric não tiver como tocar som, só confere que nada quebra.)
     */
    @Test
    fun somMudoParaAbaixarAMusica() {
        val line = MusicDip.start("janelinha")
        println("som mudo: $line")
        try {
            if (MusicDip.active) {
                assertTrue(line, line.contains("tocando"))
                // a tela também pede: o som só para quando as duas soltam
                assertTrue(MusicDip.start("tela").contains("já estava"))
                assertFalse(MusicDip.stop("janelinha"))
                assertTrue(MusicDip.active)
                assertTrue(MusicDip.stop("tela"))
            }
        } finally {
            MusicDip.stop("janelinha")
            MusicDip.stop("tela")
        }
        assertFalse(MusicDip.active)
        assertFalse(MusicDip.stop("janelinha"))
    }

    /** Ritmo do GPS conforme a distância de casa: a cada segundo até 1,5 km, a cada 5 s a partir de 1,8 km, com folga no meio. */
    @Test
    fun ritmoDoGpsPertoDeCasa() {
        val near = CarLocation.NEAR_MS
        val far = CarLocation.FAR_MS
        assertEquals(1_000L, near)
        assertEquals(far, CarLocation.rateFor(null, 0L)) // sem casa salva
        assertEquals(near, CarLocation.rateFor(300f, 0L))
        assertEquals(near, CarLocation.rateFor(1500f, far))
        assertEquals(far, CarLocation.rateFor(1600f, far)) // na folga, chegando de longe: continua a cada 5 s
        assertEquals(near, CarLocation.rateFor(1700f, near)) // na folga, saindo: continua a cada segundo
        assertEquals(far, CarLocation.rateFor(1800f, near))
        assertEquals(far, CarLocation.rateFor(25_000f, near))
    }

    /**
     * Em viagem (pedido de 12/12): posição a cada 10 minutos a partir de 50 km de casa e a cada hora a partir de
     * 200 km, com folga na volta. A hora começa longe o bastante para a chegada nunca ser pulada.
     */
    @Test
    fun ritmoDoGpsEmViagem() {
        val far = CarLocation.FAR_MS
        val trip = CarLocation.TRIP_MS
        val long = CarLocation.LONG_TRIP_MS
        assertEquals(10 * 60_000L, trip)
        assertEquals(60 * 60_000L, long)
        assertEquals(far, CarLocation.rateFor(49_000f, far)) // saindo: ainda a cada 5 s
        assertEquals(trip, CarLocation.rateFor(50_000f, far))
        assertEquals(trip, CarLocation.rateFor(49_000f, trip)) // voltando, na folga
        assertEquals(far, CarLocation.rateFor(47_000f, trip))
        assertEquals(trip, CarLocation.rateFor(199_000f, trip))
        assertEquals(long, CarLocation.rateFor(200_000f, trip))
        assertEquals(long, CarLocation.rateFor(712_000f, far))
        assertEquals(long, CarLocation.rateFor(196_000f, long)) // voltando, na folga
        assertEquals(trip, CarLocation.rateFor(194_000f, long))
        assertEquals(CarLocation.NEAR_MS, CarLocation.rateFor(300f, long)) // perto de casa, sempre a cada segundo
        // uma hora a 130 km/h a partir da folga ainda termina antes dos 50 km (onde vale o ritmo de 10 minutos)
        assertTrue(CarLocation.LONG_TRIP_BACK_M - 130_000f > CarLocation.TRIP_M)
        // e 10 minutos a 130 km/h (uns 22 km) a partir da folga de 48 km ainda termina longe do portão
        assertTrue(CarLocation.TRIP_BACK_M - 22_000f > CarLocation.FAR_AGAIN_M)
        // as contas: até 50 km, todas as posições; em viagem, uma por intervalo
        assertTrue(CarLocation.useNow(far, 1_000L))
        assertFalse(CarLocation.useNow(trip, 60_000L))
        assertTrue(CarLocation.useNow(trip, trip))
        assertFalse(CarLocation.useNow(long, 30 * 60_000L))
        assertTrue(CarLocation.useNow(long, long - 1_000L))
        assertEquals("a 200 km de casa ou mais: posição a cada hora", CarLocation.rateText(long))
        assertEquals("a 50 km de casa ou mais: posição a cada 10 minutos", CarLocation.rateText(trip))
        assertEquals("longe de casa: GPS a cada 5 s", CarLocation.rateText(far))
    }

    /** O painel a cada meio segundo: só ligado, velocidade, marcha, rotação, bateria e tanque, e quanto o carro levou. */
    @Test
    fun painelRapido() {
        FakeCar.speed = 84.0
        FakeCar.engineRpm = 1800
        val r = bus().handle(listOf("painel"))
        assertTrue(r.toString(), r.getBoolean("ok"))
        val s = CarState(r)
        assertEquals(84.0, s.speed!!, 0.01)
        assertEquals("P", s.gear)
        assertEquals(1800, s.engineRpm)
        assertEquals(80.4, s.battery!!, 0.01)
        assertEquals(62, s.fuel)
        assertEquals(true, s.on)
        assertTrue(s.hasData)
        assertTrue(r.toString(), r.getLong("ms_carro") >= 0)
        assertFalse("o painel não lê janelas", r.has("janelas"))
        assertFalse("nem pneus", r.has("pneus"))
    }

    /**
     * No modo EV o motor fica desligado na tela, mesmo com a central repetindo a última rotação (12/12). Qual número é
     * o EV vem das constantes da central; outro grupo com "EV" no nome não conta. O registro anota só quando muda.
     */
    @Test
    fun motorDesligadoNoModoEv() {
        assertTrue(CarBus.isEvModeName("ENERGY_MODE_EV"))
        assertTrue(CarBus.isEvModeName("ENERGY_MODE_FORCE_EV"))
        assertFalse(CarBus.isEvModeName("ENERGY_MODE_HEV"))
        assertFalse(CarBus.isEvModeName("OPERATION_MODE_EV_PRIORITY"))
        assertFalse(CarBus.isEvModeName("ENERGY_MODE_SAVE_EV"))
        val b = bus()
        assertEquals(setOf(1), b.evModeCodes())

        FakeCar.engineRpm = 1350
        val hev = CarState(b.read(full = false))
        assertEquals(false, hev.evMode)
        assertEquals(true, hev.engineOn)

        FakeCar.energyMode = 1 // EV: o motor parou, mas a central continua dando 1350 rpm
        val ev = CarState(b.handle(listOf("painel")))
        assertEquals(true, ev.evMode)
        assertEquals(false, ev.engineOn)
        assertTrue(ev.summary(), ev.summary().contains("Motor a combustão desligado (modo EV)."))
        assertEquals("desligado", CarArt(app).engineText(ev.engineOn, ev.engineRpm))

        // sem as constantes do EV na central: vale a rotação, como antes
        assertEquals(true, CarState(org.json.JSONObject().put("motor_rpm", 1350).put("modo_energia", 1)).engineOn)

        EngineLog.line(hev, full = false)
        val toEv = EngineLog.line(ev, full = false)
        assertTrue(toEv.toString(), toEv!!.contains("modo de energia 1 (EV)") && toEv.contains("na tela: desligado"))
        assertNull("nada mudou", EngineLog.line(ev, full = false))
        val back = EngineLog.line(hev, full = false)
        assertTrue(back.toString(), back!!.contains("modo de energia 2 (não é EV)") && back.contains("na tela: ligado"))
    }

    /**
     * 8191 de rotação é "o motor não manda sinal": era o que a central dava no modo EV (diagnóstico de 12/12, 19:04), e a
     * janelinha mostrava "8.191 rpm", ligado. Agora vale como desligado; outro número alto demais fica sem leitura.
     */
    @Test
    fun rotacao8191EMotorParado() {
        val b = bus()
        FakeCar.engineRpm = 8191
        val r = b.handle(listOf("painel"))
        val s = CarState(r)
        assertEquals(0, s.engineRpm)
        assertEquals(false, s.engineOn)
        assertTrue(r.toString(), r.optBoolean("motor_sem_sinal"))
        assertEquals("desligado", CarArt(app).engineText(s.engineOn, s.engineRpm))
        FakeCar.engineRpm = 7500 // nem rotação de verdade, nem o "sem sinal"
        assertNull(CarState(b.read(full = false)).engineOn)
        FakeCar.engineRpm = 1500
        val running = CarState(b.read(full = false))
        assertEquals(true, running.engineOn)
        EngineLog.line(running, full = false)
        FakeCar.engineRpm = 8191
        val line = EngineLog.line(CarState(b.read(full = false)), full = false)
        assertTrue(line.toString(), line!!.contains("sem sinal do motor") && line.contains("na tela: desligado"))
    }

    /**
     * A fala em pedaços: o primeiro curto (12/12: uma frase de 5 s levou 7,5 s para começar), o segundo sozinho e os
     * outros juntos até 110 letras. As frases fixas do portão continuam inteiras (são as gravadas).
     */
    @Test
    fun falaEmPedacos() {
        assertEquals(
            listOf("Iniciei a rota no Waze para o Shopping Três Américas,", "na Avenida Brasília, no Jardim das Américas."),
            LocalTts.split("Iniciei a rota no Waze para o Shopping Três Américas, na Avenida Brasília, no Jardim das Américas."),
        )
        assertEquals(listOf(GateAuto.ASK_OPEN), LocalTts.split(GateAuto.ASK_OPEN))
        assertEquals(listOf("Tudo bem."), LocalTts.split("Tudo bem."))
        val q = LocalTts.split("Bom dia. O portão está fechado. A bateria está em 42%. O tanque está em 75%. Tudo certo por aqui.")
        assertEquals(listOf("Bom dia.", "O portão está fechado.", "A bateria está em 42%. O tanque está em 75%. Tudo certo por aqui."), q)
        val long = "Saindo agora, a viagem até Cuiabá leva umas sete horas, com uma parada em Cáceres, e o tanque cheio dá para ir e voltar sem abastecer, se o ar ficar no automático."
        val parts = LocalTts.split(long)
        assertTrue(parts.toString(), parts.first().length <= 60 && parts.drop(1).all { it.length <= 110 })
        assertEquals(long, parts.joinToString(" "))
    }

    /** Dois sinais de luz alta abrem o Jarvis em tela cheia, como um toque no ícone (não mais a janelinha de voz). */
    @Test
    fun doisSinaisAbremOApp() {
        FlashWatch.openApp(app)
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, started.component?.className)
        assertTrue(started.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    /** O ritmo da leitura do painel (meio segundo, sem acumular), a conta do registro e o prazo para reabrir o ajudante. */
    @Test
    fun ritmoDaLeituraDoPainel() {
        assertEquals(480L, CarLive.delayAfter(true, 20L))
        assertEquals(800L, CarLive.delayAfter(true, 800L)) // carro lento: espera o mesmo tanto, o ritmo cai
        assertEquals(5_000L, CarLive.delayAfter(true, 9_000L))
        assertEquals(1_000L, CarLive.delayAfter(false, 2_500L))

        val t = 1_000_000L
        CarLive.Stats.add(t, 10L, 6L, true)
        assertNull(CarLive.Stats.lineIfDue(t + 60_000L))
        CarLive.Stats.add(t + 1_000L, 30L, 20L, true)
        CarLive.Stats.add(t + 2_000L, 2_500L, -1L, false)
        assertEquals(
            "leitura do painel nos últimos 10 min: 2 leituras, média de 20 ms (13 ms no carro), máxima de 30 ms, 1 falhou",
            CarLive.Stats.lineIfDue(t + 10 * 60_000L),
        )
        assertNull("zerou depois de registrar", CarLive.Stats.lineIfDue(t + 30 * 60_000L))

        // reabrir o ajudante: na hora; se o carro continuar sem responder, 30 s, 2 min e depois 10 min
        assertEquals(0L, CarLink.restartWaitMs(0))
        assertEquals(30_000L, CarLink.restartWaitMs(1))
        assertEquals(120_000L, CarLink.restartWaitMs(2))
        assertEquals(600_000L, CarLink.restartWaitMs(5))
    }

    /** Anda um passo do portão na ré e devolve o que ele perguntaria. */
    private class Saida(var t: Long) {
        var m = GateAuto.Mem()
        fun step(gear: String?, d: Float?, open: Boolean = true, close: Boolean = true): GateAuto.Act {
            val (n, a) = GateAuto.decide(m, t, gear, d, 100f, open, close)
            m = n
            t += 1000
            return a
        }
    }

    /** Ré em casa pergunta se abre; o D depois da ré pergunta se fecha; nada é acionado sozinho. */
    @Test
    fun portaoNaRePergunta() {
        val s = Saida(1_000_000L)
        assertEquals(GateAuto.Act.NONE, s.step("P", 10f))
        assertEquals(GateAuto.Act.ASK_OPEN, s.step("R", 10f))
        assertEquals(GateAuto.Act.NONE, s.step("R", 15f)) // continua de ré: não pergunta de novo
        assertEquals(GateAuto.Act.ASK_CLOSE, s.step("D", 25f))
        assertEquals(GateAuto.Act.NONE, s.step("D", 60f)) // indo embora: não pergunta de novo nem fecha sozinho
        assertEquals(GateAuto.Act.NONE, s.step("D", 300f))
        // não existe mais ação de abrir ou fechar sozinho
        assertTrue(GateAuto.Act.values().none { it.name == "OPEN" || it.name == "CLOSE" })
    }

    /** Longe de casa ou sem posição, a ré não pergunta; com a pergunta da ré desligada, o D ainda pergunta. */
    @Test
    fun portaoNaReSoEmCasa() {
        assertEquals(GateAuto.Act.NONE, GateAuto.decide(GateAuto.Mem(lastGear = "D"), 0L, "R", 800f, 100f, true, true).second)
        assertEquals(GateAuto.Act.NONE, GateAuto.decide(GateAuto.Mem(lastGear = "P"), 0L, "R", null, 100f, true, true).second)
        val off = Saida(7_000_000L)
        off.step("P", 5f)
        assertEquals(GateAuto.Act.NONE, off.step("R", 5f, open = false))
        assertEquals(GateAuto.Act.ASK_CLOSE, off.step("D", 20f, open = false))
        val none = Saida(8_000_000L)
        none.step("P", 5f)
        none.step("R", 5f, close = false)
        assertEquals(GateAuto.Act.NONE, none.step("D", 20f, close = false))
    }

    /** Manobra na garagem: outra ré logo depois não pergunta de novo; a saída vale 5 minutos. */
    @Test
    fun portaoNaReManobraEPrazo() {
        val s = Saida(9_000_000L)
        s.step("P", 5f)
        assertEquals(GateAuto.Act.ASK_OPEN, s.step("R", 5f))
        assertEquals(GateAuto.Act.ASK_CLOSE, s.step("D", 8f))
        s.t += 60_000L
        assertEquals(GateAuto.Act.NONE, s.step("R", 6f))
        s.t += GateAuto.SESSION_MS + 1
        assertEquals(GateAuto.Act.NONE, s.step("D", 6f))
    }

    /** Ligou o carro e já engatou a ré: pergunta assim que a posição chega, sem desengatar (registro de 11/12, 21:33). */
    @Test
    fun reJaEngatadaAoLigar() {
        // a primeira leitura do app já é de ré
        assertEquals(GateAuto.Act.ASK_OPEN, Saida(20_000_000L).step("R", 8f))
        // o GPS ainda chegando: a ré não se perde
        val s = Saida(21_000_000L)
        assertEquals(GateAuto.Act.NONE, s.step("R", null))
        assertEquals(GateAuto.Act.NONE, s.step("R", null))
        assertEquals(GateAuto.Act.ASK_OPEN, s.step("R", 8f))
        assertEquals(GateAuto.Act.NONE, s.step("R", 9f))
        assertEquals(GateAuto.Act.ASK_CLOSE, s.step("D", 12f))
    }

    /** O ajudante lê só a luz alta, rápido (1 acesa, 0 apagada); a leitura completa traz os dois faróis. */
    @Test
    fun luzAltaPeloAjudante() {
        val b = bus()
        val off = b.handle(listOf("farol"))
        assertTrue(off.toString(), off.getBoolean("ok"))
        assertEquals(0, off.getInt("farol_alto"))
        FakeCar.highBeam = 1
        assertEquals(1, b.handle(listOf("farol")).getInt("farol_alto"))
        FakeCar.lowBeam = 1
        val r = b.read(full = true)
        assertEquals(1, r.getInt("farol_alto"))
        assertEquals(1, r.getInt("farol_baixo"))
    }

    /**
     * Sinal de luz alta = sim: só conta a luz que acende depois da pergunta; responde uma vez só (voz e luz juntas
     * não acionam duas vezes); depois de um "não" não vale; uma fala qualquer não apaga o sinal de luz.
     */
    @Test
    fun sinalDeLuzRespondeSim() {
        assertFalse(FlashYes.rising(null, 1)) // primeira leitura: só o ponto de partida
        assertFalse(FlashYes.rising(1, 1)) // já estava acesa
        assertFalse(FlashYes.rising(1, 0))
        assertFalse(FlashYes.rising(0, 0))
        assertTrue(FlashYes.rising(0, 1))

        Brain.reload(app)
        Brain.cfg.gateFlashYes = false // o teste não lê o carro: chama a resposta direto
        var ran = 0
        Brain.askConfirm("Quer que eu abra o portão?", close = false, flash = true) { ran++; "Abrindo o portão." }
        assertTrue(Brain.hasQuestion())
        val id = Brain.questionId()
        Brain.confirmByFlash(app, id)
        Brain.confirmByFlash(app, id)
        assertEquals(1, ran)
        assertFalse(Brain.hasQuestion())
        Brain.answer("sim") // um "sim" atrasado por voz não aciona de novo
        assertEquals(1, ran)

        Brain.askConfirm("Quer que eu feche o portão?", close = true, flash = true) { ran++; "Fechando." }
        val id2 = Brain.questionId()
        assertEquals("Tudo bem.", Brain.answer("não").text)
        Brain.confirmByFlash(app, id2)
        assertEquals(1, ran)

        Brain.askConfirm("Quer que eu abra o portão?", close = false, flash = true) { ran++; "Abrindo o portão." }
        val id3 = Brain.questionId()
        Brain.answer("como está o tempo")
        assertTrue(Brain.hasQuestion())
        Brain.confirmByFlash(app, id3)
        assertEquals(2, ran)
        Brain.cfg.gateFlashYes = true
    }

    /**
     * Dois sinais de luz alta seguidos chamam o Jarvis: cada sinal curto (até 1,2 s acesa), o segundo começando até
     * 1,5 s depois do primeiro. Luz alta de verdade (acesa por muito tempo), um sinal só ou sinais espaçados não contam.
     */
    @Test
    fun doisSinaisDeLuzAlta() {
        fun run(vararg steps: Pair<Long, Int>): Int {
            val d = DoubleFlash()
            var hits = 0
            d.feed(0, 0L)
            for ((t, v) in steps) if (d.feed(v, t)) hits++
            return hits
        }
        assertEquals(1, run(1000L to 1, 1300L to 0, 1800L to 1, 2100L to 0)) // dois sinais
        assertEquals(0, run(1000L to 1, 1300L to 0)) // um sinal só
        assertEquals(0, run(1000L to 1, 1300L to 0, 3500L to 1, 3800L to 0)) // espaçados demais
        assertEquals(0, run(1000L to 1, 9000L to 0, 9500L to 1, 9800L to 0)) // luz alta acesa de verdade, depois um sinal
        assertEquals(0, run(1000L to 1, 1300L to 0, 1800L to 1, 6000L to 0)) // sinal e depois liga a luz alta
        assertEquals(1, run(1000L to 1, 1300L to 0, 1800L to 1, 2100L to 0, 2600L to 1, 2900L to 0)) // três: conta uma vez
        // a primeira leitura já com a luz acesa não vale como sinal
        val d = DoubleFlash()
        assertFalse(d.feed(1, 0L))
        assertFalse(d.feed(0, 300L))
        assertFalse(d.feed(1, 800L))
        assertFalse(d.feed(0, 1100L))
    }

    /** O app de radar abre uma vez por partida, andando para a frente, nunca na ré nem com conversa aberta. */
    @Test
    fun appQueAbreComOCarro() {
        assertTrue(AutoApp.ready("radar", true, "D", 20.0, 0L, talking = false))
        assertFalse(AutoApp.ready("", true, "D", 20.0, 0L, talking = false)) // nenhum app escolhido
        assertFalse(AutoApp.ready("radar", true, "R", 20.0, 0L, talking = false)) // de ré: a câmera não some
        assertFalse(AutoApp.ready("radar", true, "D", 3.0, 0L, talking = false)) // ainda parado
        assertFalse(AutoApp.ready("radar", true, "D", 20.0, 123L, talking = false)) // já abriu nesta partida
        assertFalse(AutoApp.ready("radar", true, "D", 20.0, 0L, talking = true)) // janelinha ou pergunta aberta
        assertFalse(AutoApp.ready("radar", false, "D", 20.0, 0L, talking = false)) // carro desligado
    }

    /** O motor a combustão vem na leitura rápida (rotação; 0 = desligado), para a janelinha do carro. */
    @Test
    fun motorPelaRotacao() {
        val b = bus()
        val off = CarState(b.read(full = false))
        assertEquals(false, off.engineOn)
        FakeCar.engineRpm = 1500
        val on = CarState(b.read(full = false))
        assertEquals(true, on.engineOn)
        assertTrue(on.summary(), on.summary().contains("Motor a combustão ligado (1.500 rpm)."))
        assertNull(CarState(org.json.JSONObject()).engineOn)
    }

    /** Litros no tanque de 48 L do King, pela porcentagem que a central informa. */
    @Test
    fun litrosNoTanque() {
        assertEquals("30 L", CarState.liters(62)) // 29,76
        assertEquals("48 L", CarState.liters(100))
        assertEquals("10 L", CarState.liters(21)) // 10,08
        assertEquals("2,4 L", CarState.liters(5))
        assertEquals("0 L", CarState.liters(0))
        assertEquals("62% (30 L)", CarState.fuelText(62).toString())
    }

    /**
     * Portão marcado à mão na tela: vale até o sensor de fechado mudar; sem marcação, vale o sensor. E o desenho
     * basculante é o padrão (o portão de casa sobe).
     */
    @Test
    fun portaoMarcadoAMao() {
        assertEquals(GateManual.Result.NONE, GateManual.check("", "false", false))
        assertEquals(GateManual.Result.CLOSED, GateManual.check("fechado", "false", false))
        assertEquals(GateManual.Result.CLOSED, GateManual.check("fechado", "false", null)) // sem leitura agora
        assertEquals(GateManual.Result.CLEAR, GateManual.check("fechado", "false", true)) // o sensor mudou
        assertEquals(GateManual.Result.OPEN, GateManual.check("aberto", "", true)) // sem referência ainda
        assertEquals(GateManual.Result.CLEAR, GateManual.check("aberto", "true", false))

        assertEquals("basculante", Config(app).gateStyle)
        Brain.reload(app)
        val info = Brain.markGateByHand(closed = true)
        assertEquals(GateInfo.State.CLOSED, info.state)
        assertTrue(info.manual)
        assertEquals("fechado", Config(app).gateManualState)
    }

    /** As perguntas do portão ficam gravadas no aparelho (tocam na hora); frase que não é fixa não é gravada. */
    @Test
    fun perguntasDoPortaoGravadas() {
        assertTrue(GateAuto.ASK_OPEN in LocalTts.FIXED)
        assertTrue(GateAuto.ASK_CLOSE in LocalTts.FIXED)
        assertNull(LocalTts.cached(app, "Qualquer outra resposta do Claude."))
        val samples = floatArrayOf(0.1f, -0.2f, 0.3f, 0f)
        LocalTts.save(app, GateAuto.ASK_OPEN, LocalTts.Clip(22050, samples))
        val back = LocalTts.cached(app, GateAuto.ASK_OPEN)!!
        assertEquals(22050, back.rate)
        assertEquals(samples.toList(), back.samples.toList())
        val files = File(app.filesDir, "voz-frases").listFiles().orEmpty()
        assertEquals(1, files.count { it.name.endsWith(".pcm") })
        // o nome do arquivo não carrega o texto
        assertTrue(files.none { it.name.contains("portão") })
    }

    /** Anda o vigia de casa por uma lista de distâncias (1 s entre elas) e conta as perguntas. */
    private fun casa(ds: List<Float>, arrive: Float = 70f, start: Long = 50_000_000L, gapMs: Long = 1000L, accuracy: Float = 5f): List<HomeWatch.Event> {
        var w = HomeWatch.Watch()
        var t = start
        val out = mutableListOf<HomeWatch.Event>()
        for (d in ds) {
            val (n, e) = HomeWatch.step(w, d, accuracy, t, arrive)
            w = n
            if (e != HomeWatch.Event.NONE) out += e
            t += gapMs
        }
        return out
    }

    /** Chegando de longe, a pergunta sai uma vez, a 70 m (na v56, passar dos 100 m apagava a chegada). */
    @Test
    fun chegadaPergunta70m() {
        val chegada = listOf(1200f, 800f, 600f, 400f, 250f, 140f, 100f, 90f, 80f, 72f, 65f, 40f, 10f, 5f)
        assertEquals(listOf(HomeWatch.Event.ARRIVING), casa(chegada))
        // com a pergunta a 300 m, também uma vez só
        assertEquals(listOf(HomeWatch.Event.ARRIVING), casa(chegada, arrive = 300f))
        // ligou o carro em casa: nada de "chegando"
        assertEquals(emptyList<HomeWatch.Event>(), casa(listOf(5f, 6f, 4f, 8f)))
    }

    /** Casa salva um pouco longe da vaga: parado a 80 m, o GPS pulando para 65 m depois de 3 min não pergunta. */
    @Test
    fun chegadaParadoPertoNaoPerguntaDepois() {
        val ds = listOf(900f, 600f, 300f, 140f, 90f, 82f) + List(200) { 80f } + listOf(65f, 64f)
        assertEquals(emptyList<HomeWatch.Event>(), casa(ds))
    }

    /** Saindo de casa com GPS bom: avisa uma vez ao passar de 150 m. */
    @Test
    fun saidaAvisaUmaVez() {
        val ds = listOf(5f, 20f, 60f, 120f, 155f, 300f, 700f, 1500f)
        assertEquals(listOf(HomeWatch.Event.LEAVING), casa(ds))
        // GPS ruim (garagem): não "sai"
        assertEquals(emptyList<HomeWatch.Event>(), casa(listOf(5f, 160f, 5f), accuracy = 80f))
    }
}
