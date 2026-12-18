package com.wesley.jarviscelular

import android.app.Application
import com.wesley.nuvem.EstadoCarro
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config as RoboConfig

/** v117 (segunda auditoria): o aviso de segurança e as mudanças que não se perdem com a leitura velha. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [34], application = Application::class)
class V117Test {
    @Test
    fun avisoDeSegurancaChegaMesmoComLeituraVelha() {
        val now = System.currentTimeMillis()
        // a última leitura é de 8 horas atrás (depois do corte de 6 horas), e o aviso é de antes dela
        val em = now - 8 * 60 * 60_000L
        val e = EstadoCarro(
            em = em, ligado = false, desligadoEm = em, janelas = listOf(30, 0, 0, 0),
            segurancaEm = em - 60_000L, seguranca = "o PIN do portão foi digitado errado 3 vezes seguidas",
            portaoMudouEm = em - 120_000L, portaoMudou = "a casa",
        )
        val avisos = Avisos.check(e, now, emptySet())
        assertTrue(avisos.toString(), avisos.any { it.titulo == "Segurança do carro" })
        assertTrue(avisos.any { it.titulo == "Mudança nas Configurações do carro" })
        // o "ficou aberto" de 8 horas atrás não vale mais
        assertTrue(avisos.none { it.key.startsWith("aberto-") })
        // o aviso vai e volta pelo JSON
        val back = EstadoCarro.fromJson(JSONObject(e.toJson().toString()))
        assertEquals(e.seguranca, back.seguranca)
        assertEquals(e.segurancaEm, back.segurancaEm)
    }
}
