package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** v14: o botão do portão na TV quando a tela está atrasada, e os motivos que a Tuya dá. */
class PortaoTest {
    private val f = Portao.Pos.FECHADO
    private val a = Portao.Pos.ABERTO

    @Test fun telaAtrasadaNaoMexeNoPortao() {
        assertTrue(Portao.discorda(f, a)!!.contains("já está aberto"))
        assertTrue(Portao.discorda(a, f)!!.contains("já está fechado"))
    }

    @Test fun telaCertaOuSemLeituraMexe() {
        assertNull(Portao.discorda(f, f))
        assertNull(Portao.discorda(a, a))
        assertNull(Portao.discorda(null, a))
        assertNull(Portao.discorda(f, Portao.Pos.ANDANDO))
        assertNull(Portao.discorda(f, Portao.Pos.DESCONHECIDO))
        assertNull(Portao.discorda(Portao.Pos.DESCONHECIDO, a))
    }

    @Test fun planoECotaDaTuya() {
        val venceu = Portao.motivo(IOException("Tuya: No permissions. Your subscription to cloud development plan has expired. (código 28841002)"))
        assertTrue(venceu, venceu.contains("venceu"))
        val cota = Portao.motivo(IOException("Tuya: Your Quota of trial Edition is used up. (código 28841004)"))
        assertTrue(cota, cota.contains("consultas grátis"))
        val permissao = Portao.motivo(IOException("Tuya: permission deny (código 1106)"))
        assertTrue(permissao, permissao.contains("permissão"))
        assertEquals("O módulo do portão está sem internet.", Portao.motivo(IOException("Tuya: device is offline (código 2001)")))
    }
}
