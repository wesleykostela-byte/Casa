package com.wesley.casanatv

import org.junit.Assert.assertEquals
import org.junit.Test

/** v6: o fluxo de eventos do Firebase lido linha a linha. */
class SseTest {
    @Test
    fun leOsEventosDoFirebase() {
        val vistos = mutableListOf<Pair<String, String>>()
        val l = LeitorSse { t, d -> vistos += t to d }
        val texto = "event: put\ndata: {\"path\":\"/\",\"data\":{\"agora\":1}}\n\n" +
            "event: keep-alive\ndata: null\n\n" +
            ": comentário\n" +
            "event: patch\ndata: {\"path\":\"/perguntas\",\n" + "data: \"data\":{}}\n\n" +
            "event: auth_revoked\ndata: credential is no longer valid\n\n"
        texto.split('\n').forEach { l.linha(it) }
        assertEquals(4, vistos.size)
        assertEquals("put" to "{\"path\":\"/\",\"data\":{\"agora\":1}}", vistos[0])
        assertEquals("keep-alive", vistos[1].first)
        assertEquals("patch" to "{\"path\":\"/perguntas\",\n\"data\":{}}", vistos[2])
        assertEquals("auth_revoked", vistos[3].first)
    }
}
