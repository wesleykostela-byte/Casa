package com.wesley.carhome

import android.app.Application
import com.wesley.nuvem.PortaoFio
import com.wesley.nuvem.PortaoServidor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.robolectric.annotation.Config as RoboConfig

/**
 * v128: o portão pela TV de casa, com a nuvem da Tuya de reserva. A TV aqui é o lado de verdade da conversa (PortaoServidor) com
 * um portão de mentira que conta os pulsos: um pedido nunca pode virar dois, venha por onde vier. Chaves e endereços inventados.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V128Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** O portão da casa, do lado da TV. */
    private class Casa : PortaoServidor.Casa {
        @Volatile var gate1 = false
        @Volatile var fechado = true
        @Volatile var vivo = true
        /** O que acontece com o próximo comando (null = confirma). */
        @Volatile var resposta: PortaoFio.Resposta? = null
        val pulsos = AtomicInteger()

        override fun estado(fresco: Boolean) =
            if (vivo) PortaoFio.Estado(true, mapOf("gate1" to gate1, "gate1_fca" to fechado, "gate1_fcf" to false), mapOf("gate1_fca" to 60_000L))
            else PortaoFio.Estado(false, emptyMap(), motivo = "o módulo parou de responder")

        @Synchronized
        override fun mandar(codigo: String, valor: Boolean): PortaoFio.Resposta {
            val r = resposta ?: PortaoFio.Resposta(PortaoFio.Houve.CONFIRMOU)
            if (!r.naoFoi) { gate1 = valor; pulsos.incrementAndGet() }
            return r
        }
    }

    private val casa = Casa()
    private var tv: PortaoServidor? = null

    @Before
    fun up() {
        PortaoCasa.clock = { System.nanoTime() / 1_000_000L }
        PortaoCasa.vpnOn = { true }
    }

    @After
    fun down() {
        tv?.desligar()
        Brain.gateListener = null
        Config(app).cameraBridge = ""
        PortaoCasa.ensure(app, Config(app))
    }

    /** O carro com a Tuya [t] e a TV de casa ligada (ou não), liberado de longe: aqui não há GPS. */
    private fun ready(t: TuyaDeMentira, tvOn: Boolean = true): Config {
        val cfg = Config(app)
        cfg.tuyaBaseUrl = t.url
        cfg.tuyaClientId = "id-${t.url.substringAfterLast(':')}"
        cfg.tuyaSecret = "segredo-de-mentira"
        cfg.gateDeviceId = "portao-de-mentira"
        cfg.gateSensor = "invertido"
        cfg.setHome(1.5, 2.5)
        cfg.gateRemoteUntil = System.currentTimeMillis() + 4 * 60_000L
        cfg.gateRemoteLeft = 2
        cfg.cameraBridge = "127.0.0.1:8554"
        if (tvOn) turnOnTv(cfg)
        Brain.reload(app)
        field("lastCommandAt").setLong(null, 0L)
        field("lastRefusal").set(null, null)
        // o acompanhamento de um comando de outro teste (dura um minuto) para aqui
        field("watchSeq").setInt(null, field("watchSeq").getInt(null) + 1)
        field("watching").setBoolean(null, false)
        if (tvOn) assertTrue("a TV de casa responde", PortaoCasa.waitReady(5_000L))
        return cfg
    }

    private fun field(name: String) = Brain::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun turnOnTv(cfg: Config, port: Int = 0) {
        val key = PortaoFio.chave(cfg.tuyaClientId, cfg.tuyaSecret, cfg.gateDeviceId)
        tv = PortaoServidor(port, { key }, casa, relogio = { System.nanoTime() / 1_000_000L }).also { it.ligar(); PortaoCasa.port = it.portaLocal }
    }

    private fun ate(ms: Long = 5_000L, f: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < end) { if (f()) return true; Thread.sleep(20) }
        return f()
    }

    @Test
    fun oPortaoAbrePelaTvSemTocarNaNuvem() = TuyaDeMentira().use { t ->
        ready(t)
        assertEquals("Abrindo o portão.", Brain.doGate(close = false))
        assertEquals(1, casa.pulsos.get())
        assertEquals("nenhuma consulta à Tuya", 0, t.requests)
        // o sinal de luz, que abre e fecha com o mesmo toque
        assertEquals("Portão acionado.", Brain.doGateRemote())
        assertEquals(2, casa.pulsos.get())
        assertEquals(0, t.pulses)
    }

    @Test
    fun aTelaMostraOPortaoPelaTv() = TuyaDeMentira().use { t ->
        ready(t)
        val i = Brain.gateInfo()
        assertEquals(GateInfo.State.CLOSED, i.state)
        assertTrue("desde há um minuto", System.currentTimeMillis() - i.since!! in 55_000L..75_000L)
        assertEquals("O portão está fechado.", Brain.doGateStatus())
        // alguém abre pelo controle: a TV avisa e a tela muda, sem ninguém perguntar
        val shown = CopyOnWriteArrayList<GateInfo.State>()
        Brain.gateListener = { shown += it.state }
        casa.fechado = false
        tv!!.avisar()
        assertTrue(shown.toString(), ate { shown.any { it == GateInfo.State.OPEN || it == GateInfo.State.OPENING } })
        assertEquals(0, t.requests)
    }

    @Test
    fun semATvVaiPelaNuvem() = TuyaDeMentira().use { t ->
        ready(t, tvOn = false)
        assertFalse(PortaoCasa.ready)
        assertEquals("Abrindo o portão.", Brain.doGate(close = false))
        assertEquals(1, t.pulses)
        assertEquals(0, casa.pulsos.get())
    }

    /** A TV responde, mas o comando não sai de lá: com certeza não foi, então a nuvem manda, uma vez só. */
    @Test
    fun aTvNaoMandouENuvemManda() = TuyaDeMentira().use { t ->
        ready(t)
        casa.resposta = PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "o módulo do portão não respondeu")
        assertEquals("Abrindo o portão.", Brain.doGate(close = false))
        assertEquals(0, casa.pulsos.get())
        assertEquals(1, t.pulses)
    }

    /** O comando saiu e ninguém confirmou: pode ter acionado, então nem a nuvem nem a TV mandam de novo. */
    @Test
    fun semConfirmacaoNinguemRepete() = TuyaDeMentira().use { t ->
        ready(t)
        casa.resposta = PortaoFio.Resposta(PortaoFio.Houve.SEM_CONFIRMAR, "o módulo não respondeu ao comando")
        val r = Brain.doGate(close = false)
        assertTrue(r, r.contains("não veio a confirmação"))
        assertEquals(1, casa.pulsos.get())
        assertEquals(0, t.pulses)
        // conta como comando: um "abre" logo em seguida não aperta de novo
        casa.resposta = null
        val again = Brain.doGate(close = false)
        assertTrue(again, again.contains("já está abrindo"))
        assertEquals(1, casa.pulsos.get())
    }

    /** Alguém apertou o controle entre a leitura e o comando: não aciona por lado nenhum. */
    @Test
    fun oPortaoMudouNaHora() = TuyaDeMentira().use { t ->
        ready(t)
        casa.resposta = PortaoFio.Resposta(PortaoFio.Houve.MUDOU)
        for (r in listOf(Brain.doGate(close = false), Brain.doGateRemote())) assertTrue(r, r.contains("outro controle"))
        assertEquals(0, casa.pulsos.get())
        assertEquals(0, t.pulses)
    }

    /** O plano grátis da Tuya venceu: com a TV de casa, o portão obedece do mesmo jeito. */
    @Test
    fun oPlanoVencidoNaoFazFalta() = TuyaDeMentira().use { t ->
        ready(t)
        t.refuse = 28841002 to "No permissions. Your subscription to cloud development plan has expired."
        assertEquals("Abrindo o portão.", Brain.doGate(close = false))
        assertEquals(1, casa.pulsos.get())
        // e a tela acompanha o portão pela TV
        casa.fechado = false
        tv!!.avisar()
        assertTrue(ate { Brain.gateInfo().state == GateInfo.State.OPENING })
    }

    /** A TV estava fora, a nuvem falhou antes de o comando sair e a TV voltou em seguida: vai por ela. */
    @Test
    fun aTvVoltaEnquantoANuvemFalha() = TuyaDeMentira().use { t ->
        val cfg = ready(t)
        val port = PortaoCasa.port
        tv!!.desligar()
        assertTrue(ate { !PortaoCasa.ready })
        t.refuse = 28841002 to "No permissions. Your subscription to cloud development plan has expired."
        Thread { Thread.sleep(500); turnOnTv(cfg, port) }.start()
        assertEquals("Portão acionado.", Brain.doGateRemote())
        assertEquals(1, casa.pulsos.get())
        assertEquals(0, t.pulses)
    }

    /** A Tuya acionou o portão e respondeu "system error": não dá para saber, então a TV (que voltou) não aciona de novo. */
    @Test
    fun aDuvidaDaNuvemNaoViraSegundoPulso() = TuyaDeMentira().use { t ->
        val cfg = ready(t, tvOn = false)
        t.failAfterIssue = true
        val port = java.net.ServerSocket(0).use { it.localPort }
        PortaoCasa.port = port
        Brain.reload(app)
        Thread { Thread.sleep(700); turnOnTv(cfg, port) }.start()
        val r = Brain.doGate(close = false)
        assertTrue(r, r.contains("não veio a confirmação"))
        assertTrue("a TV voltou", PortaoCasa.waitReady(8_000L))
        Thread.sleep(500)
        assertEquals(1, t.pulses)
        assertEquals("nenhum pulso pela TV", 0, casa.pulsos.get())
        // o que é recusa com certeza e o que é dúvida
        for (c in listOf(1010, 1106, 2001, 2008, 28841002, 28841105)) assertTrue("$c", TuyaClient.TuyaException(c, "x").refused)
        for (c in listOf(500, 1103, 1110, 1111, 40000302, 40000999, 0)) assertFalse("$c", TuyaClient.TuyaException(c, "x").refused)
    }

    /** Sem internet até a Tuya (o endereço dela nem existe): o comando com certeza não saiu, e a TV de casa resolve. */
    @Test
    fun semInternetAteATuya() = TuyaDeMentira().use { t ->
        val cfg = ready(t, tvOn = false)
        cfg.tuyaBaseUrl = "http://127.0.0.1:1"
        turnOnTv(cfg)
        Brain.reload(app)
        assertEquals("Abrindo o portão.", Brain.doGate(close = false))
        assertEquals(1, casa.pulsos.get())
    }

    /** Longe de casa e sem liberar: nem pela TV. A trava é do carro e vem antes de tudo. */
    @Test
    fun aTravaDeDistanciaValeParaATv() = TuyaDeMentira().use { t ->
        val cfg = ready(t)
        cfg.gateRemoteUntil = 0L
        cfg.gateRemoteLeft = 0
        val r = Brain.doGate(close = false)
        assertTrue(r, r.startsWith("Não abri o portão"))
        assertEquals(0, casa.pulsos.get())
        assertEquals(0, t.pulses)
    }

    @Test
    fun oEnderecoEADescricao() = TuyaDeMentira().use { t ->
        val cfg = ready(t)
        cfg.cameraBridge = "100.101.102.103:8554"
        assertEquals("100.101.102.103", PortaoCasa.host(cfg))
        cfg.cameraBridge = "100.101.102.103"
        assertEquals("100.101.102.103", PortaoCasa.host(cfg))
        cfg.cameraBridge = ""
        assertNull(PortaoCasa.host(cfg))
        assertTrue(PortaoCasa.text(cfg).contains("falta a ponte"))
        cfg.cameraBridge = "127.0.0.1"
        assertTrue(PortaoCasa.text(cfg), PortaoCasa.text(cfg).contains("ligado"))
        // desligado em Configurações: a conversa para e vale a nuvem
        cfg.gateByHouse = false
        PortaoCasa.ensure(app, cfg)
        assertFalse(PortaoCasa.configured)
        assertNull(PortaoCasa.timed())
        cfg.gateByHouse = true
    }
}
