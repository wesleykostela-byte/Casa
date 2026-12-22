package com.wesley.nuvem

import com.wesley.nuvem.PortaoFio.Houve
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * O portão do carro até o Fire Stick, com os dois lados de verdade e um portão de mentira que conta os pulsos: o que importa é
 * que um pedido nunca vire dois pulsos (o mesmo botão abre, para e fecha) e que ninguém sem a chave mexa no portão. Entre os dois
 * há um "túnel" que perde o sinal na hora que o teste manda.
 */
class PortaoFioTest {
    private val chave = PortaoFio.chave("id-falso", "segredo-falso", "portao-falso")!!

    /** O portão: um botão (cada mudança é um pulso) e os dois fins de curso. */
    private class PortaoDeMentira : PortaoServidor.Casa {
        @Volatile var vivo = true
        @Volatile var gate1 = false
        @Volatile var fechado = true
        @Volatile var demora = 0L
        @Volatile var confirma = true
        val pulsos = AtomicInteger()
        val perguntas = AtomicInteger()

        override fun estado(fresco: Boolean): PortaoFio.Estado {
            if (fresco) perguntas.incrementAndGet()
            if (!vivo) return PortaoFio.Estado(false, emptyMap(), motivo = "o módulo parou de responder")
            return PortaoFio.Estado(true, mapOf("gate1" to gate1, "gate1_fca" to fechado, "gate1_fcf" to false, "gate1_status" to 3), mapOf("gate1_fca" to 1500L))
        }

        @Synchronized
        override fun mandar(codigo: String, valor: Boolean): PortaoFio.Resposta {
            if (codigo != "gate1" || gate1 == valor) return PortaoFio.Resposta(Houve.MUDOU)
            Thread.sleep(demora)
            gate1 = valor
            pulsos.incrementAndGet()
            fechado = !fechado
            return if (confirma) PortaoFio.Resposta(Houve.CONFIRMOU) else PortaoFio.Resposta(Houve.SEM_CONFIRMAR, "sem resposta do módulo")
        }
    }

    /** O túnel: repassa os bytes, e segura os de um lado (sem sinal) quando o teste manda; depois pode entregar atrasado. */
    private class Tunel(private val para: Int) {
        private val s = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val porta: Int get() = s.localPort
        @Volatile var prendeIda = false
        @Volatile var prendeVolta = false
        @Volatile var estragaIda = false
        @Volatile var recusaNovas = false
        val gravado = java.io.ByteArrayOutputStream()
        private val abertos = CopyOnWriteArrayList<Socket>()

        init {
            Thread({
                while (!s.isClosed) {
                    val c = try { s.accept() } catch (e: IOException) { break }
                    if (recusaNovas) { c.close(); continue }
                    val d = try { Socket(InetAddress.getLoopbackAddress(), para) } catch (e: IOException) { c.close(); continue }
                    abertos += c; abertos += d
                    passa(c, d, true); passa(d, c, false)
                }
            }).apply { isDaemon = true }.start()
        }

        private fun passa(de: Socket, para: Socket, ida: Boolean) = Thread({
            try {
                val b = ByteArray(4096)
                while (true) {
                    val n = de.getInputStream().read(b)
                    if (n < 0) break
                    while (if (ida) prendeIda else prendeVolta) Thread.sleep(10)
                    if (ida) synchronized(gravado) { gravado.write(b, 0, n) }
                    if (ida && estragaIda) b[n / 2] = (b[n / 2].toInt() xor 1).toByte()
                    para.getOutputStream().write(b, 0, n)
                }
            } catch (e: IOException) { }
            // como no túnel de verdade: o que estava preso é entregue antes de o fechamento chegar
            try { para.shutdownOutput() } catch (e: IOException) { }
        }).apply { isDaemon = true }.start()

        fun derruba() = abertos.forEach { it.close() }
        fun fecha() { s.close(); derruba() }
    }

    private val portao = PortaoDeMentira()
    private val dizTv = CopyOnWriteArrayList<String>()
    private var servidor = PortaoServidor(0, { chave }, portao, diz = { dizTv += it }).also { it.ligar() }
    private var tunel = Tunel(servidor.portaLocal)
    private val mudancas = AtomicInteger()
    private val dizCarro = CopyOnWriteArrayList<String>()
    private var carro: PortaoCliente? = null

    /** Sem [porta], vai pelo túnel de agora (o teste pode trocar de túnel no meio). */
    private fun ligaCarro(k: ByteArray? = chave, porta: Int? = null): PortaoCliente =
        PortaoCliente({ "127.0.0.1" to (porta ?: tunel.porta) }, { k }, aoMudar = { mudancas.incrementAndGet() }, diz = { dizCarro += it }).also { carro = it; it.ligar() }

    @After
    fun fecha() {
        carro?.desligar()
        tunel.prendeIda = false
        tunel.prendeVolta = false
        tunel.fecha()
        servidor.desligar()
    }

    private fun ate(ms: Long, f: () -> Boolean): Boolean {
        val fim = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < fim) { if (f()) return true; Thread.sleep(10) }
        return f()
    }

    @Test
    fun leMandaEConfirma() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        val v = c.perguntar()!!
        assertEquals(mapOf("gate1" to false, "gate1_fca" to true, "gate1_fcf" to false, "gate1_status" to 3L), v.valores)
        assertTrue("há quanto tempo o sensor mudou", v.em - v.mudou.getValue("gate1_fca") in 1400L..1700L)
        assertEquals(1, portao.perguntas.get())
        assertEquals(Houve.CONFIRMOU, c.mandar("gate1", true).houve)
        assertEquals(1, portao.pulsos.get())
        assertEquals("", c.motivo)
    }

    @Test
    fun aMudancaChegaSozinha() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        val antes = mudancas.get()
        portao.fechado = false
        servidor.avisar()
        assertTrue(ate(2_000) { c.agora()?.valores?.get("gate1_fca") == false })
        assertTrue(mudancas.get() > antes)
        assertEquals("sem perguntar ao módulo", 0, portao.perguntas.get())
    }

    @Test
    fun semAChaveNaoEntra() {
        val c = ligaCarro(PortaoFio.chave("id-falso", "outro-segredo", "portao-falso"))
        assertFalse(c.esperarPronto(1_500))
        assertTrue(c.motivo, c.motivo.contains("não é a mesma"))
        assertTrue(c.mandar("gate1", true).naoFoi)
        assertEquals(0, portao.pulsos.get())
        assertTrue(dizTv.toString(), dizTv.any { it.contains("a chave não confere") })
    }

    @Test
    fun quemNaoVemDoTailscaleNaoEntra() {
        assertTrue(PortaoFio.doTailscale(InetAddress.getByName("100.101.102.103")))
        assertTrue(PortaoFio.doTailscale(InetAddress.getByName("fd7a:115c:a1e0::1234")))
        for (a in listOf("192.168.1.50", "10.0.0.2", "100.128.0.1", "100.63.255.255", "8.8.8.8", "fd7a:115c:a1e1::1", "2001:db8::1"))
            assertFalse(a, PortaoFio.doTailscale(InetAddress.getByName(a)))
        val s = PortaoServidor(0, { chave }, portao, pode = { false }).also { it.ligar() }
        val c = ligaCarro(porta = s.portaLocal)
        assertFalse(c.esperarPronto(1_000))
        s.desligar()
    }

    @Test
    fun aTvFalsaNaoEnganaOCarro() {
        // alguém no lugar da TV, sem a chave: o carro não acredita no que ele diz
        val s = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        Thread({
            while (!s.isClosed) try {
                s.accept().use { x ->
                    x.getOutputStream().write("PORTAO1 ${"0".repeat(32)}\n".toByteArray())
                    x.getInputStream().bufferedReader().readLine()
                    x.getOutputStream().write("OK ${"0".repeat(64)}\n".toByteArray())
                    Thread.sleep(300)
                }
            } catch (e: IOException) { }
        }).apply { isDaemon = true }.start()
        val c = ligaCarro(porta = s.localPort)
        assertFalse(c.esperarPronto(1_200))
        assertTrue(c.motivo, c.motivo.contains("não provou"))
        s.close()
    }

    /** Uma ligação crua, para mandar o que o app nunca mandaria. */
    private fun cru(porta: Int = servidor.portaLocal): PortaoFio.Linha {
        val s = Socket()
        s.connect(InetSocketAddress("127.0.0.1", porta), 1_000)
        return PortaoFio.entrar(s, chave).also { it.espera(3_000) }
    }

    private fun relogioDaTv(l: PortaoFio.Linha): Long {
        l.mandar(mapOf("f" to "oi"))
        return l.receber()!!["h"]!!.toLong()
    }

    @Test
    fun oMesmoPedidoDuasVezesEUmPulsoSo() {
        val l = cru()
        val ate = relogioDaTv(l) + 4_000
        val m = mapOf("f" to "mandar", "n" to "1", "id" to "pedido-numero-0001", "cod" to "gate1", "valor" to "1", "ate" to "$ate")
        l.mandar(m)
        assertEquals("CONFIRMOU", l.receber()!!["r"])
        // de novo, com o valor contrário (se fosse executado, seria o segundo pulso)
        l.mandar(m + ("valor" to "0"))
        assertEquals("CONFIRMOU", l.receber()!!["r"])
        assertEquals(1, portao.pulsos.get())
        l.close()
    }

    @Test
    fun pedidoVelhoOuEsquisitoNaoVale() {
        val l = cru()
        val agora = relogioDaTv(l)
        fun manda(vararg troca: Pair<String, String>): String {
            l.mandar(mapOf("f" to "mandar", "n" to "1", "id" to "pedido-${System.nanoTime()}", "cod" to "gate1", "valor" to "1", "ate" to "${agora + 4_000}") + troca)
            return l.receber()!!["r"]!!
        }
        assertEquals("chegou tarde", "NAO_SAIU", manda("ate" to "${agora - 1}"))
        assertEquals("relógio de outro aparelho", "NAO_SAIU", manda("ate" to "${agora + 3_600_000}"))
        assertEquals("sem hora", "NAO_SAIU", manda("ate" to ""))
        assertEquals("outro comando do módulo", "NAO_SAIU", manda("cod" to "gate1_config"))
        assertEquals("sem número", "NAO_SAIU", manda("id" to "x"))
        assertEquals(0, portao.pulsos.get())
        assertEquals("e um certo vale", "CONFIRMOU", manda())
        l.close()
    }

    @Test
    fun oPortaoMudouAntesDoComando() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertEquals(Houve.MUDOU, c.mandar("gate1", false).houve)      // já está em false: não seria um pulso
        assertEquals(0, portao.pulsos.get())
    }

    @Test
    fun aRespostaSePerdeuMasOCarroDescobreQueAcionou() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertNotNull(c.perguntar())
        tunel.prendeVolta = true
        val solta = Thread { ate(20_000) { portao.pulsos.get() == 1 }; Thread.sleep(6_300); tunel.prendeVolta = false }.apply { start() }
        val r = c.mandar("gate1", true)
        solta.join()
        assertEquals(r.toString(), Houve.CONFIRMOU, r.houve)
        assertEquals(1, portao.pulsos.get())
    }

    @Test
    fun oComandoPresoNoTunelNaoValeDepois() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertNotNull(c.perguntar())
        // o comando fica preso; a ligação nova (para perguntar) passa por fora
        val velha = tunel
        velha.prendeIda = true
        val novo = Tunel(servidor.portaLocal)
        tunel = novo
        val r = c.mandar("gate1", true)                                // pergunta pela ligação nova
        assertEquals(r.toString(), Houve.NAO_SAIU, r.houve)
        assertEquals(0, portao.pulsos.get())
        // o sinal volta e o comando velho chega: não vale mais
        velha.prendeIda = false
        Thread.sleep(700)
        assertEquals(0, portao.pulsos.get())
        velha.fecha()
    }

    @Test
    fun ninguemRespondeu() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertNotNull(c.perguntar())
        tunel.prendeVolta = true
        tunel.recusaNovas = true
        val t0 = System.nanoTime()
        val r = c.mandar("gate1", true)
        assertEquals(Houve.SUMIU, r.houve)
        assertFalse("não dá para dizer que não foi", r.naoFoi)
        assertTrue("em até 15 s", (System.nanoTime() - t0) / 1_000_000 < 15_000)
        assertEquals(1, portao.pulsos.get())
    }

    @Test
    fun oModuloNaoConfirmou() {
        portao.confirma = false
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertEquals(Houve.SEM_CONFIRMAR, c.mandar("gate1", true).houve)
        assertEquals(1, portao.pulsos.get())
    }

    @Test
    fun mensagemEstragadaDerrubaALigacao() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertNotNull(c.perguntar())
        tunel.estragaIda = true
        c.mandar("gate1", true)
        assertEquals(0, portao.pulsos.get())
    }

    @Test
    fun conversaGravadaNaoServeDepois() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        assertEquals(Houve.CONFIRMOU, c.mandar("gate1", true).houve)
        c.desligar()
        val gravado = synchronized(tunel.gravado) { tunel.gravado.toByteArray() }
        assertTrue(gravado.size > 200)
        Socket("127.0.0.1", servidor.portaLocal).use { s ->
            s.soTimeout = 2_000
            s.getOutputStream().write(gravado)
            s.getInputStream().bufferedReader().readLines()            // até a TV fechar
        }
        assertEquals("só o pulso de verdade", 1, portao.pulsos.get())
    }

    @Test
    fun aTvSemOModuloNaoServe() {
        portao.vivo = false
        val c = ligaCarro()
        assertFalse(c.esperarPronto(1_000))
        assertTrue(c.motivo, c.motivo.contains("sem ligação com o portão") && c.motivo.contains("parou de responder"))
        assertNull(c.agora())
        // o módulo volta: a TV avisa e o carro passa a usar
        portao.vivo = true
        servidor.avisar()
        assertTrue(c.esperarPronto(2_000))
    }

    @Test
    fun aTvReiniciaEOCarroVolta() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        servidor.desligar()
        tunel.derruba()
        assertTrue(ate(3_000) { !c.pronto })
        servidor = PortaoServidor(0, { chave }, portao).also { it.ligar() }
        tunel = Tunel(servidor.portaLocal)
        assertTrue("liga de novo sozinho", c.esperarPronto(6_000))
        assertEquals(Houve.CONFIRMOU, c.mandar("gate1", true).houve)
    }

    /** Alguém está esperando o portão e a TV está voltando: tenta de novo sem cessar, em vez de dormir 8 ou 20 s entre duas vezes. */
    @Test
    fun quemEsperaNaoDorme() {
        val c = ligaCarro()
        assertTrue(c.esperarPronto(3_000))
        val porta = servidor.portaLocal
        servidor.desligar()
        tunel.fecha()
        assertTrue(ate(3_000) { !c.pronto })
        val so = PortaoCliente({ "127.0.0.1" to porta }, { chave }).also { it.ligar() }
        Thread.sleep(4_500)                                             // já falhou algumas vezes: a próxima ia demorar
        Thread { Thread.sleep(800); servidor = PortaoServidor(porta, { chave }, portao).also { it.ligar() } }.start()
        val t0 = System.nanoTime()
        assertTrue(so.esperarPronto(4_000))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_500)
        so.desligar()
    }

    @Test
    fun asMensagensVaoEVoltam() {
        val v = mapOf("gate1" to true, "gate1_fca" to false, "status" to 7L, "texto" to "a&b=c; é ç\n2", "vazio" to "")
        assertEquals(v, PortaoFio.valoresDoTexto(PortaoFio.valoresEmTexto(v)))
        assertEquals(emptyMap<String, Any?>(), PortaoFio.valoresDoTexto(""))
        assertNull(PortaoFio.chave("", "x", "y"))
        assertNull(PortaoFio.chave("x", " ", "y"))
        assertFalse(PortaoFio.chave("a", "b", "c")!!.contentEquals(PortaoFio.chave("a", "b", "d")!!))
    }
}
