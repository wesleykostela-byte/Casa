import com.wesley.jarvisagente.Cmd
import com.wesley.jarvisagente.EarlyStart
import com.wesley.jarvisagente.VoiceSession.PartialGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O que o app faz com o que o reconhecedor de voz entrega: outras leituras da mesma fala e frase que chega em pedaços (v1.0.17). */
class OuvidoTest {
    private val apps = setOf("relógio", "nubank", "whatsapp")
    private val existe: (Cmd) -> Boolean = { c -> (c is Cmd.OpenApp && c.name.lowercase() in apps) || c is Cmd.Scroll }

    @Test
    fun usaAOutraLeituraQuandoElaExisteMesmo() {
        assertEquals("abre o relógio", EarlyStart.otherReading("abre o relóijo", listOf("abre o relógio", "abra o relógio"), existe))
        assertEquals("abre o Nubank", EarlyStart.otherReading("abre o nu banco", listOf("abre o Nubank"), existe))
        assertEquals("rola pra baixo", EarlyStart.otherReading("bola pra baixo", listOf("rola pra baixo"), existe))
    }

    @Test
    fun naoTrocaUmPedidoPorOutro() {
        assertNull(EarlyStart.otherReading("mostra a tela inicial do projeto", listOf("mostra a tela inicial"), { true }))
        assertNull(EarlyStart.otherReading("abre o relóijo", listOf("abre o telhado"), existe))
        assertNull(EarlyStart.otherReading("abre o relóijo", emptyList(), existe))
        assertNull(EarlyStart.otherReading("boa tarde", listOf("volta"), { true }))
    }

    @Test
    fun distancia() {
        assertEquals(0, EarlyStart.distance("volta", "volta"))
        assertEquals(1, EarlyStart.distance("volta", "vota"))
        assertEquals(5, EarlyStart.distance("", "volta"))
    }

    /** "aumenta o volume" já rodou quando chega o resto: a frase inteira é desfazer e fazer com o número. */
    @Test
    fun fraseQueChegaEmPedacos() {
        assertEquals("aumenta o volume em 20", PartialGate.whole("aumenta o volume", "aumenta o volume em 20"))
        assertEquals("aumenta o volume em 20", PartialGate.whole("aumenta o volume", "em 20"))
        assertEquals("diminui o brilho para 30", PartialGate.whole("diminui o brilho", "para 30"))
        assertEquals("aumenta o volume em 20%", PartialGate.whole("aumenta o volume", "em 20%"))
        assertNull(PartialGate.whole("aumenta o volume", "abre o whatsapp"))
        assertNull(PartialGate.whole("volta", "20"))
        assertNull(PartialGate.whole("aumenta o volume", "aumenta o volume"))
    }

    /** Volume/brilho sem número espera mais (a frase costuma continuar); o resto segue rápido. */
    @Test
    fun quantoEsperarNoParcial() {
        assertTrue(PartialGate.delayFor("aumenta o volume", 0, false)!! >= 700)
        assertTrue(PartialGate.delayFor("diminui o brilho", 0, false)!! >= 700)
        assertEquals(300L, PartialGate.delayFor("rola pra baixo", 0, false))
        assertEquals(450L, PartialGate.delayFor("volta", 0, false))
        assertNull(PartialGate.delayFor("abre o whatsapp", 0, false))
    }
}
