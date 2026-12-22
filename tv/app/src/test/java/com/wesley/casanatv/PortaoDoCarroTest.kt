package com.wesley.casanatv

import com.wesley.nuvem.PortaoCliente
import com.wesley.nuvem.PortaoFio
import com.wesley.nuvem.PortaoFio.Houve
import com.wesley.nuvem.PortaoServidor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * v17: o caminho inteiro do portão, do carro ao módulo: o lado do carro (PortaoCliente), o da TV (PortaoServidor), a ligação
 * direta (PortaoDireto) e um módulo de mentira que conta os comandos.
 */
class PortaoDoCarroTest {
    private fun ate(ms: Long = 10_000, f: () -> Boolean): Boolean {
        val fim = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < fim) { if (f()) return true; Thread.sleep(20) }
        return f()
    }

    private fun relogio() = System.nanoTime() / 1_000_000L

    /** O que o PortaoDoCarro faz com a ligação direta, sem o Android. */
    private class Casa(val d: PortaoDireto, val idades: PortaoDoCarro.Idades, val relogio: () -> Long) : PortaoServidor.Casa {
        override fun estado(fresco: Boolean): PortaoFio.Estado {
            if (fresco && !d.atualizar(800)) return PortaoFio.Estado(false, emptyMap(), motivo = d.motivo.ifBlank { "o módulo do portão não respondeu" })
            val st = d.estado() ?: return PortaoFio.Estado(false, emptyMap(), motivo = d.motivo)
            return PortaoFio.Estado(true, st, idades.agora(relogio()))
        }
        override fun mandar(codigo: String, valor: Boolean) = Portao.pulsar(d, codigo, valor)
    }

    private fun comTudo(f: (ModuloFalso, PortaoDireto, PortaoCliente, AtomicInteger) -> Unit) {
        val chave = PortaoFio.chave("id-falso", "segredo-falso", ModuloFalso.ID)
        ModuloFalso().use { mod ->
            val d = PortaoDireto(CasaFalsa(null), mod.porta.localPort)
            val idades = PortaoDoCarro.Idades()
            val tv = PortaoServidor(0, { chave }, Casa(d, idades, ::relogio), ::relogio)
            d.ouvir { idades.anotar(d.estado(), relogio()); tv.avisar() }
            d.ligar()
            tv.ligar()
            val mudancas = AtomicInteger()
            val carro = PortaoCliente({ "127.0.0.1" to tv.portaLocal }, { chave }, aoMudar = { mudancas.incrementAndGet() })
            carro.ligar()
            try {
                assertTrue(carro.motivo, ate { carro.pronto })
                f(mod, d, carro, mudancas)
            } finally {
                carro.desligar()
                tv.desligar()
                d.desligar()
            }
        }
    }

    @Test
    fun oCarroAbreEVeOPortaoAndar() = comTudo { mod, _, carro, mudancas ->
        val v = carro.perguntar()!!
        assertEquals(mapOf("gate1" to false, "gate1_fca" to true, "gate1_fcf" to false), v.valores)
        assertTrue("ninguém viu mudar: sem hora", v.mudou.isEmpty())
        assertEquals(Houve.CONFIRMOU, carro.mandar("gate1", true).houve)
        assertEquals(1, mod.comandos.get())
        // o portão sai do fechado: o carro sabe na hora, sem perguntar
        val antes = mudancas.get()
        mod.mudar(101, false)
        assertTrue(ate { carro.agora()?.valores?.get("gate1_fca") == false })
        assertTrue(mudancas.get() > antes)
        val quando = carro.agora()!!.mudou.getValue("gate1_fca")
        assertTrue("mudou agora há pouco", relogio() - quando in 0L..1_500L)
    }

    @Test
    fun alguemAcionouPeloControle() = comTudo { mod, _, carro, _ ->
        carro.perguntar()
        mod.valores[1] = true                                     // mexeram sem o módulo avisar
        assertEquals("a TV pergunta antes e não manda", Houve.MUDOU, carro.mandar("gate1", true).houve)
        assertEquals(0, mod.comandos.get())
    }

    @Test
    fun oModuloNaoConfirmaENinguemRepete() = comTudo { mod, d, carro, _ ->
        carro.perguntar()
        mod.responde = false
        assertEquals(Houve.SEM_CONFIRMAR, carro.mandar("gate1", true).houve)
        assertEquals(1, mod.comandos.get())
        mod.responde = true
        assertTrue("a TV religa sozinha", ate { d.vivo })
        assertTrue("e o carro volta a usar", ate { carro.pronto })
    }

    @Test
    fun moduloMudoVaiPorOutroCaminho() = comTudo { mod, _, carro, _ ->
        mod.mudo = true
        assertNull("sem resposta do módulo, o carro não confia no que viu antes", carro.perguntar())
        assertTrue(carro.mandar("gate1", true).naoFoi)
        assertEquals(0, mod.comandos.get())
    }

    @Test
    fun aTvPerdeOPortao() = comTudo { mod, d, carro, _ ->
        mod.close()
        assertTrue(ate(45_000) { !d.vivo })
        assertTrue(ate { !carro.pronto })
        assertTrue(carro.motivo, carro.motivo.contains("sem ligação com o portão"))
        assertFalse(carro.esperarPronto(300))
    }

    @Test
    fun oFimDeCursoQueNuncaVem() {
        val st = mapOf<String, Any?>("gate1" to false, "gate1_fca" to true)
        assertEquals(st + ("gate1_fcf" to false), Portao.completo("gate1", st, "invertido"))
        assertEquals("aqui ele é o de fechado: sem ele não se sabe", st, Portao.completo("gate1", st, "normal"))
        val inteiro = st + ("gate1_fcf" to true)
        assertEquals(inteiro, Portao.completo("gate1", inteiro, "invertido"))
    }

    @Test
    fun aHoraDaMudancaNuncaEInventada() {
        val i = PortaoDoCarro.Idades()
        i.anotar(mapOf("a" to true, "b" to false), 1_000)
        assertTrue(i.agora(2_000).isEmpty())
        i.anotar(mapOf("a" to false, "b" to false), 5_000)
        assertEquals(mapOf("a" to 3_000L), i.agora(8_000))
        // caiu e voltou igual: a hora continua valendo
        i.anotar(null, 9_000)
        i.anotar(mapOf("a" to false, "b" to false), 20_000)
        assertEquals(mapOf("a" to 16_000L), i.agora(21_000))
        // caiu e voltou diferente: mudou no escuro, não se sabe quando
        i.anotar(null, 22_000)
        i.anotar(mapOf("a" to true, "b" to false), 30_000)
        assertTrue(i.agora(31_000).isEmpty())
    }
}
