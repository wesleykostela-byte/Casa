package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** Versão 82: o mapa de velocidades de Rondônia e Mato Grosso guardado inteiro no aparelho. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V82Test {
    @Test
    fun regiaoDeRondoniaEMatoGrosso() {
        // Cuiabá e os dois quadradinhos a leste dela, o de baixo, e um em São Paulo (fora da região)
        val a = MapaLimites.tileId(-15.60, -56.10)
        val below = MapaLimites.tileId(-15.85, -56.10)
        val sp = MapaLimites.tileId(-23.50, -46.60)
        val ids = listOf(sp, below, a, a + 1, a + 2).sorted()
        var off = 100L
        val entries = ids.associateWith { MapaLimites.Entry(off, 10).also { off += 10 } }
        val idx = MapaLimites.Index(1797200000000L, entries)

        val region = MapaLimites.regionTiles(idx)
        assertEquals(listOf(below, a, a + 1, a + 2), region)
        // um atrás do outro no arquivo: um pedido só
        assertEquals(listOf(listOf(below, a, a + 1, a + 2)), MapaLimites.groups(idx, region))
        // com um buraco no meio (o do meio já está no aparelho): dois pedidos
        assertEquals(listOf(listOf(below), listOf(a + 1)), MapaLimites.groups(idx, listOf(below, a + 1)))

        // a situação na tela de Configurações: sem índice nem nada baixado
        MapaLimites.setForTest(null, emptyMap())
        val status = MapaLimites.regionStatus(RuntimeEnvironment.getApplication())
        assertTrue(status, status.startsWith("Rondônia e Mato Grosso: ainda não baixados"))
    }
}
