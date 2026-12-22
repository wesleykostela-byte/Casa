package com.wesley.casanatv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/**
 * v15: a conversa com o módulo do portão pela rede de casa. Os vetores foram montados pela biblioteca tinytuya (com chaves
 * inventadas); a conversa inteira nas três versões foi testada contra um módulo de mentira feito com ela.
 */
class TuyaLocalTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val chave = CHAVE.toByteArray()
    private val sessao = "fedcba9876543210".toByteArray()
    private val iv = "0123456789ab".toByteArray()
    private fun cab(v: String) = v.toByteArray() + ByteArray(12)

    @Test
    fun montaIgualATinytuya() {
        val pergunta = """{"gwId":"$ID","devId":"$ID","uid":"$ID","t":"1798000000"}""".toByteArray()
        assertArrayEquals(hex(PERGUNTA_33), TuyaQuadro.montar55(7, TuyaQuadro.CONSULTA, TuyaQuadro.ecb(true, chave, pergunta)))
        val comando = """{"devId":"$ID","uid":"$ID","t":"1798000000","dps":{"1":true}}""".toByteArray()
        assertArrayEquals(hex(COMANDO_33), TuyaQuadro.montar55(8, TuyaQuadro.CONTROLE, cab("3.3") + TuyaQuadro.ecb(true, chave, comando)))
        val novo = """{"protocol":5,"t":1798000000,"data":{"dps":{"1":true}}}""".toByteArray()
        assertArrayEquals(hex(COMANDO_34), TuyaQuadro.montar55(9, TuyaQuadro.CONTROLE_NOVO, TuyaQuadro.ecb(true, sessao, cab("3.4") + novo), sessao))
        assertArrayEquals(hex(COMANDO_35), TuyaQuadro.montar99(10, TuyaQuadro.CONTROLE_NOVO, cab("3.5") + novo, sessao, iv))
    }

    @Test
    fun abreOQueATinytuyaMonta() {
        val a = TuyaQuadro.abrir(hex(ESTADO_33), null)
        assertEquals(TuyaQuadro.ESTADO, a.cmd)
        assertEquals(0, a.retorno)
        val t = String(TuyaQuadro.ecb(false, chave, a.corpo.copyOfRange(15, a.corpo.size)))
        assertEquals(mapOf<Int, Any?>(101 to false, 1 to true), TuyaQuadro.dps(t))
        val b = TuyaQuadro.abrir(hex(ESTADO_34), sessao)
        assertEquals(mapOf<Int, Any?>(101 to false), TuyaQuadro.dps(String(TuyaQuadro.ecb(false, sessao, b.corpo)).substring(15)))
        val c = TuyaQuadro.abrir(hex(ESTADO_35), sessao)
        assertEquals(77, c.seq)
        assertEquals(mapOf<Int, Any?>(101 to false), TuyaQuadro.dps(String(c.corpo).substring(15)))
        // com outra chave, ou um byte trocado, não abre
        for ((m, k) in listOf(ESTADO_34 to chave, ESTADO_35 to chave)) assertEstragada { TuyaQuadro.abrir(hex(m), k) }
        for ((m, k) in listOf(ESTADO_33 to null, ESTADO_34 to sessao, ESTADO_35 to sessao)) assertEstragada {
            TuyaQuadro.abrir(hex(m).also { it[40] = (it[40] + 1).toByte() }, k)
        }
    }

    private fun assertEstragada(f: () -> Unit) {
        try {
            f()
        } catch (e: TuyaQuadro.Estragada) {
            return
        }
        throw AssertionError("abriu uma mensagem que não devia")
    }

    @Test
    fun separaAsMensagensQueChegamEmPedacos() {
        val a = hex(ESTADO_33)
        val b = hex(ESTADO_35)
        val tudo = byteArrayOf(1, 2, 3) + a + b
        val c = TuyaQuadro.cortar(tudo, tudo.size)
        assertEquals(3, c.de)
        assertEquals(3 + a.size, c.ate)
        val resto = tudo.copyOfRange(c.ate, tudo.size)
        assertEquals(resto.size, TuyaQuadro.cortar(resto, resto.size).ate)
        for (n in 0 until a.size) assertEquals("com $n bytes", -1, TuyaQuadro.cortar(a, n).ate)
    }

    @Test
    fun osAnunciosDaRede() {
        for ((m, v) in listOf(ANUNCIO_31 to "3.1", ANUNCIO_33 to "3.3", ANUNCIO_35 to "3.5")) {
            val a = TuyaAchar.ler(hex(m))
            assertNotNull(v, a)
            assertEquals(ID, a!!.id)
            assertEquals("192.168.1.7", a.ip)
            assertEquals(v, a.versao)
        }
        // a pergunta de outro app e o que não é da Tuya não contam
        assertNull(TuyaAchar.ler(TuyaAchar.pergunta("192.168.1.9")))
        assertNull(TuyaAchar.ler("oi".toByteArray()))
        assertNull(TuyaAchar.ler(ByteArray(0)))
    }

    // ---------- a ligação que fica de pé ----------

    /** Um módulo de mentira da versão 3.3: guarda os valores, confirma os comandos e avisa as mudanças. */
    private inner class Modulo : AutoCloseable {
        val porta = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val valores = java.util.concurrent.ConcurrentHashMap<Int, Boolean>(mapOf(1 to false, 101 to true, 102 to false))
        val comandos = AtomicInteger()
        @Volatile var responde = true
        @Volatile private var cliente: Socket? = null

        init {
            Thread {
                try {
                    while (true) porta.accept().let { s -> cliente = s; Thread { atender(s) }.apply { isDaemon = true }.start() }
                } catch (e: IOException) { }
            }.apply { isDaemon = true }.start()
        }

        private fun json(d: Map<Int, Boolean>) = """{"devId":"$ID","dps":{${d.entries.joinToString(",") { "\"${it.key}\":${it.value}" }}}}"""
        private fun mandar(s: Socket, seq: Int, cmd: Int, corpo: ByteArray) = synchronized(this) {
            s.getOutputStream().write(TuyaQuadro.montar55(seq, cmd, ByteArray(4) + corpo))
        }

        fun mudar(dp: Int, v: Boolean) {
            valores[dp] = v
            cliente?.let { mandar(it, 0, TuyaQuadro.ESTADO, cab("3.3") + TuyaQuadro.ecb(true, chave, json(mapOf(dp to v)).toByteArray())) }
        }

        private fun atender(s: Socket) {
            try {
                val e = DataInputStream(s.getInputStream())
                while (true) {
                    val cabeca = ByteArray(16).also { e.readFully(it) }
                    val corpo = ByteArray(java.nio.ByteBuffer.wrap(cabeca).getInt(12)).also { e.readFully(it) }
                    val m = TuyaQuadro.abrir(cabeca + corpo, null)
                    when (m.cmd) {
                        TuyaQuadro.CONSULTA -> mandar(s, m.seq, m.cmd, TuyaQuadro.ecb(true, chave, json(valores).toByteArray()))
                        TuyaQuadro.SINAL -> mandar(s, m.seq, m.cmd, ByteArray(0))
                        TuyaQuadro.CONTROLE -> {
                            comandos.incrementAndGet()
                            if (!responde) continue
                            mandar(s, m.seq, m.cmd, ByteArray(0))
                            TuyaQuadro.dps(String(TuyaQuadro.ecb(false, chave, m.corpo.copyOfRange(15, m.corpo.size)))).forEach { (k, v) -> mudar(k, v as Boolean) }
                        }
                    }
                }
            } catch (e: Exception) { }
        }

        fun derrubar() = cliente?.close()
        override fun close() {
            porta.close()
            cliente?.close()
        }
    }

    private class CasaFalsa(var m: PortaoDireto.Modulo?) : PortaoDireto.Casa {
        val perguntas = AtomicInteger()
        override fun guardado() = m
        override fun guardar(m: PortaoDireto.Modulo) {
            this.m = m
        }
        override fun perguntar(): PortaoDireto.Modulo {
            perguntas.incrementAndGet()
            return PortaoDireto.Modulo(ID, CHAVE, mapOf("gate1" to 1, "gate1_fca" to 101, "gate1_fcf" to 102))
        }
        override fun escutar(id: String) = TuyaAchar.Anuncio(id, "127.0.0.1", "3.3")
        override fun varrer() = emptyList<String>()
    }

    private fun ate(f: () -> Boolean): Boolean {
        val fim = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < fim) {
            if (f()) return true
            Thread.sleep(20)
        }
        return f()
    }

    @Test
    fun aLigacaoFicaDePeEOComandoNuncaVaiDuasVezes() {
        Modulo().use { mod ->
            val casa = CasaFalsa(null)
            val d = PortaoDireto(casa, mod.porta.localPort)
            val mudancas = AtomicInteger()
            d.ouvir { mudancas.incrementAndGet() }
            d.ligar()
            try {
                assertTrue(d.motivo, ate { d.vivo })
                assertEquals(1, casa.perguntas.get())
                assertEquals("127.0.0.1", casa.m?.ip)
                assertEquals(true, d.estado()?.get("gate1_fca"))
                // alguém abriu pelo controle: chega sem perguntar
                val antes = mudancas.get()
                mod.mudar(101, false)
                assertTrue(ate { d.estado()?.get("gate1_fca") == false })
                assertTrue(mudancas.get() > antes)
                // o comando com resposta
                assertTrue(d.mandar("gate1", true))
                assertEquals(1, mod.comandos.get())
                // sem resposta: diz que não confirmou, não repete, e a ligação volta sozinha sem perguntar à nuvem
                mod.responde = false
                assertFalse(d.mandar("gate1", false, 500))
                assertEquals(2, mod.comandos.get())
                assertFalse(d.vivo)
                mod.responde = true
                assertTrue(ate { d.vivo })
                assertEquals(1, casa.perguntas.get())
                mod.derrubar()
                assertTrue(ate { !d.vivo })
                assertTrue(ate { d.vivo })
            } finally {
                d.desligar()
            }
            assertTrue(ate { !d.vivo })
            assertNull(d.estado())
            try {
                d.mandar("gate1", true)
                throw AssertionError("mandou desligado")
            } catch (e: IOException) { }
            assertEquals(2, mod.comandos.get())
        }
    }

    companion object {
        private const val CHAVE = "0123456789abcdef"
        private const val ID = "bf0123456789abcdefghij"
        private const val PERGUNTA_33 = "000055aa000000070000000a00000088a582c52e5a14f42dc57e6b4371d0f789b02174601734b32067a7df69e7fdae03e064714545cf35869d3f50aa92d975720a426a5d54a482ce0e3fbd3bdbec4614e6abde0238b0d61fa0fb89beb937e431b02174601734b32067a7df69e7fdae0326a2faeb0707bc7681afe61becf0e9910efea48a0091daa595a3a780fe13bd0e72ea8f030000aa55"
        private const val COMANDO_33 = "000055aa000000080000000700000087332e33000000000000000000000000cf86245f80a43fd581e9f874f8bade170a426a5d54a482ce0e3fbd3bdbec4614e6abde0238b0d61fa0fb89beb937e431b02174601734b32067a7df69e7fdae0326a2faeb0707bc7681afe61becf0e9912125e1846bd4f824d1b2e468c239926631836d84bd28cb4b20619eb84882ca2adf28fd080000aa55"
        private const val COMANDO_34 = "000055aa000000090000000d000000746a2f4275da435008b5b5d1f2e19bf95d9fabc506b104548101bafb6638e0886b111a31a6bca5d2ed3f4dd5db46a47ad3472563a0fe8ddb6914321529740d6ae08e7ce1dafdf623cb20c0a8df8172887a1c0cb4e45eaae8351ec853f093923ec61290d7c4973db7227b699f53881469200000aa55"
        private const val COMANDO_35 = "0000669900000000000a0000000d00000062303132333435363738396162815793229b4d663c1e26091ec375accb31d593f1cfc41eff3c7f1388ff7b639708337c15015d1b4c7068e7c46967721d48dee67c4a726d988f04a5d48670fc218b6c9af796f1c143409a620286e54b9b9d9dd4d637c700009966"
        private const val ESTADO_33 = "000055aa00000000000000080000006b00000000332e33000000000000000000000000cf86245f80a43fd581e9f874f8bade170a426a5d54a482ce0e3fbd3bdbec4614cc475a83774c73d7f89bc200306ecbac59a58df781b0f1a246b5306de0575280b87e6a474ee1944be57ec41d4d7c1655de55b8d60000aa55"
        private const val ESTADO_34 = "000055aa000000000000000800000078000000006a2f4275da435008b5b5d1f2e19bf95d6d837854a31136400ba9ed031078e980d60186fd464f8046d067309cab014b0c4c3a178c2758f8dc1a1f119faa15033ef2fd9fe4d7b720a5a8393d132e6b5741e706054140f928a564a5666d775b8797f384fe8c7c3f23121e3fb177f4640ce20000aa55"
        private const val ESTADO_35 = "0000669900000000004d0000000800000069303132333435363738396162b279a622a863533c1e26091ec375acb013a5e1e599db0fff24324ad2bf7b2d811e203f0e035c1c457868e7d87b3322450b98bd73093427908f5aae859568bd77c829cea8d1eacec93003abab9800237d209e436dbb32d75bf0114de5ef00009966"
        private const val ANUNCIO_31 = "000055aa00000000000000000000007d000000007b226970223a223139322e3136382e312e37222c2267774964223a226266303132333435363738396162636465666768696a222c22616374697665223a322c22656e6372797074223a747275652c2270726f647563744b6579223a22616263222c2276657273696f6e223a22332e31227d57d5ab6b0000aa55"
        private const val ANUNCIO_33 = "000055aa00000000000000130000008c00000000d09766676f3369eb10b5e9f132fd802abad4684cc31fa26541b08ebc13a7ee4e1897c582ae990baea742a38417e9ffe014a9787fdf6226723de6e76d17c373ef4dc7fe823e307927fb0a44b0dfae2c8d219ada552d3605e663a77e0235c749a8a12cca4d6fbacc176ce6a40154ed7232627f2c3d9c4744585e471b6a2fc479ca20f0ea7b0000aa55"
        private const val ANUNCIO_35 = "000066990000000000000000001300000091303132333435363738396162042ce52c1986e9abb3bec8436999f733293fda25acbf9f052614f6d930e617cd5b5cd2a62c662b3511813b0447cca0e2bdc250e49a5429e48a7be0a1286c11d76f5bd923e7214ea58edd2f518dda64aca43484d57f61c70e22de551d17ee74a805a7e913120415ecd293ba05255ebfd60e7a3538b95ca899eefe58ca6dd0ef250cf9e7fc5900009966"
    }
}
