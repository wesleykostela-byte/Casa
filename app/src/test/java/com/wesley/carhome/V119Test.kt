package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v119 (pedido do Wesley em 18/12): o portão é só pelos dois sinais de luz a até 200 m de casa, sem pergunta de abrir. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V119Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** A única regra de lugar: até 200 m de casa, com posição boa de até 2 minutos. */
    @Test
    fun doisSinaisAteDuzentosMetros() {
        assertTrue(GateFlash.near(true, 20f, 1_000L))
        assertTrue(GateFlash.near(true, 199f, 60_000L))
        assertFalse(GateFlash.near(true, 250f, 1_000L))
        assertFalse(GateFlash.near(true, 50f, 3 * 60_000L))   // posição velha
        assertFalse(GateFlash.near(false, 50f, 1_000L))       // desligado em Configurações
    }

    /**
     * v120 (registro de 18/12, 13:23): abriu pelo sinal, entrou e deu dois sinais 24 s depois para fechar: vale (eram 30 s
     * de espera); dois pares seguidos do mesmo sinal (até 10 s) continuam sem apertar de novo.
     */
    @Test
    fun abreEntraEFecha() {
        assertTrue(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = 24_000L))
        assertTrue(GateFlash.quiet(busy = false, doneAt = 76_000L, now = 100_000L))
        assertFalse(GateFlash.quiet(busy = false, doneAt = 0L, now = 100_000L, commandAgoMs = 4_000L))
        assertFalse(GateFlash.quiet(busy = false, doneAt = 96_000L, now = 100_000L))
    }

    /** v120: o registro diz que identificação a notificação do Jarvis trouxe, sem os números. */
    @Test
    fun identificacaoDaNotificacao() {
        assertEquals("com o telefone de outra conversa", JarvisListener.idKind(listOf("0|5500987654321@s.whatsapp.net")))
        assertEquals("só com um identificador sem telefone, o @lid do WhatsApp", JarvisListener.idKind(listOf("0|123456789012345@lid", null)))
        assertEquals("sem identificação da conversa", JarvisListener.idKind(listOf(null, "0|com.whatsapp.w4b|1")))
    }

    /** v120: o pedido do resumo guardado para a parada em P fica gravado (o app recomeçar não o apaga mais). */
    @Test
    fun pedidoDaSaidaSobreviveAoAppRecomecar() {
        Config(app).put("saida_jarvis_pendente", SaidaDeCasa.today(System.currentTimeMillis()))
        SaidaDeCasa.onParked(app)
        assertEquals("", Config(app).s("saida_jarvis_pendente"))
    }

    /** As perguntas de abrir por voz saem uma vez; religadas em Configurações, continuam ligadas. */
    @Test
    fun perguntasDeAbrirSaemUmaVez() {
        val cfg = Config(app)
        assertTrue(cfg.gateFlash)
        assertTrue(cfg.gateAskOnArrival)
        cfg.migrateGateFlash()
        assertFalse(cfg.gateAskOnArrival)
        assertFalse(cfg.gateAskReverse)
        assertTrue(cfg.gateWarnOnLeave)   // o aviso de portão aberto ao sair continua
        cfg.gateAskOnArrival = true
        cfg.migrateGateFlash()
        assertTrue(cfg.gateAskOnArrival)
    }
}
