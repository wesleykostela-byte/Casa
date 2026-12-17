package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/** Versão 77: a trava do portão sem sinal de GPS (a posição guardada só vale se o carro não andou, pelo hodômetro). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V77Test {
    @Test
    fun posicaoGuardadaSoValeComOCarroParado() {
        // coordenadas de mentira (não é a casa de ninguém)
        val s = CarLocation.Saved(1.5, 2.5, 12f, 1_000L, 41_950)
        assertEquals(s, CarLocation.parseSaved(CarLocation.formatSaved(s)))
        assertTrue(CarLocation.trust(s, 41_950))
        // a leitura do hodômetro vem a cada minuto: até 2 km de folga
        assertTrue(CarLocation.trust(s, 41_952))
        assertFalse("andou 3 km sem GPS", CarLocation.trust(s, 41_953))
        assertFalse("hodômetro voltou", CarLocation.trust(s, 41_900))
        assertFalse("sem hodômetro agora", CarLocation.trust(s, null))
        assertFalse("posição sem hodômetro", CarLocation.trust(s.copy(odo = null), 41_950))
        assertFalse("nada guardado", CarLocation.trust(null, 41_950))
        assertNull(CarLocation.parseSaved(""))
        assertNull(CarLocation.parseSaved("lixo"))
        assertEquals(null, CarLocation.parseSaved(CarLocation.formatSaved(s.copy(odo = null)))?.odo)
    }
}
