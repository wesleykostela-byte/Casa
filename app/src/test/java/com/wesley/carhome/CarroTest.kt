package com.wesley.carhome

import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.pm.PackageInfoCompat
import com.wesley.carhome.fakecar.FakeCar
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
@RoboConfig(sdk = [34], application = Application::class)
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
        Brain.cfg.gatePinLockUntil = 0L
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
        assertTrue(Brain.unlockRemoteGate("4321").startsWith("O liberar de longe está bloqueado"))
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

    /** Anda um passo do portão automático e devolve o que ele faria. */
    private class Saida(var t: Long) {
        var m = GateAuto.Mem()
        fun step(gear: String?, speed: Double?, d: Float?, open: Boolean = true, close: Boolean = true): GateAuto.Act {
            val (n, a) = GateAuto.decide(m, t, gear, speed, d, 100f, open, close)
            m = n
            t += 1000
            return a
        }
    }

    /** Ré em casa abre; no D pergunta; sem resposta e indo embora, fecha uma vez só. */
    @Test
    fun portaoAutomaticoNaRe() {
        val s = Saida(1_000_000L)
        assertEquals(GateAuto.Act.NONE, s.step("P", 0.0, 10f))
        assertEquals(GateAuto.Act.OPEN, s.step("R", 0.0, 10f))
        assertEquals(GateAuto.Act.NONE, s.step("R", 3.0, 15f)) // continua de ré: não abre de novo
        assertEquals(GateAuto.Act.ASK, s.step("D", 0.0, 25f))
        assertEquals(GateAuto.Act.NONE, s.step("D", 8.0, 30f)) // devagar e perto: nada
        assertEquals(GateAuto.Act.NONE, s.step("D", 20.0, 30f)) // rápido, mas ainda perto do portão: nada
        assertEquals(GateAuto.Act.CLOSE, s.step("D", 18.0, 60f))
        assertEquals(GateAuto.Act.NONE, s.step("D", 30.0, 120f))
    }

    /** "Não" na pergunta: não fecha nem indo embora. Longe de casa ou sem posição, a ré não abre nada. */
    @Test
    fun portaoAutomaticoRespeitaONao() {
        val s = Saida(5_000_000L)
        s.step("P", 0.0, 5f)
        assertEquals(GateAuto.Act.OPEN, s.step("R", 0.0, 5f))
        assertEquals(GateAuto.Act.ASK, s.step("D", 0.0, 20f))
        s.m = s.m.copy(declined = true)
        assertEquals(GateAuto.Act.NONE, s.step("D", 20.0, 80f))
        assertEquals(GateAuto.Act.NONE, GateAuto.decide(GateAuto.Mem(lastGear = "D"), 0L, "R", 0.0, 800f, 100f, true, true).second)
        assertEquals(GateAuto.Act.NONE, GateAuto.decide(GateAuto.Mem(lastGear = "P"), 0L, "R", 0.0, null, 100f, true, true).second)
        // com a opção de abrir desligada, a ré não abre, mas o D ainda pergunta
        val off = Saida(7_000_000L)
        off.step("P", 0.0, 5f)
        assertEquals(GateAuto.Act.NONE, off.step("R", 0.0, 5f, open = false))
        assertEquals(GateAuto.Act.ASK, off.step("D", 0.0, 20f, open = false))
    }

    /** Manobra na garagem: outra ré logo depois não abre de novo; a saída vale 5 minutos. */
    @Test
    fun portaoAutomaticoManobraEPrazo() {
        val s = Saida(9_000_000L)
        s.step("P", 0.0, 5f)
        assertEquals(GateAuto.Act.OPEN, s.step("R", 0.0, 5f))
        assertEquals(GateAuto.Act.ASK, s.step("D", 0.0, 8f))
        s.t += 60_000L
        assertEquals(GateAuto.Act.NONE, s.step("R", 0.0, 6f))
        s.t += GateAuto.SESSION_MS + 1
        assertEquals(GateAuto.Act.NONE, s.step("D", 0.0, 6f))
        assertEquals(GateAuto.Act.NONE, s.step("D", 25.0, 90f))
    }
}
