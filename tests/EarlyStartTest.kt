import com.wesley.jarvisagente.EarlyStart
import com.wesley.jarvisagente.KeyGrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Início antecipado (EarlyStart) e grade de teclas (KeyGrid): Kotlin puro, roda no CI antes de gerar o APK. */
class EarlyStartTest {

    @Test
    fun appQueDaParaAbrirNoMeioDaFrase() {
        assertEquals("whatsapp", EarlyStart.appHead("abre o WhatsApp e manda mensagem pro João"))
        assertEquals("youtube", EarlyStart.appHead("Abre o YouTube e pesquisa vídeos de gato"))
        assertEquals("spotify", EarlyStart.appHead("abre o Spotify pra tocar rock"))
        assertEquals("instagram", EarlyStart.appHead("abrir o instagram e depois vai nas mensagens"))
        // nome ainda pode continuar ("Google Fotos"), conectivo sem nada depois, ou 1ª parte é outro comando
        assertEquals(null, EarlyStart.appHead("abre o Google"))
        assertEquals(null, EarlyStart.appHead("abre o Google e"))
        assertEquals(null, EarlyStart.appHead("abre o Google e o"))
        assertEquals(null, EarlyStart.appHead("volta e abre o WhatsApp e manda oi"))
        assertEquals(null, EarlyStart.appHead("manda mensagem pro João dizendo oi"))
        assertEquals(null, EarlyStart.appHead("abre o app de e-mail"))
        assertEquals(null, EarlyStart.appHead("qual é a previsão do tempo e da chuva"))
    }

    @Test
    fun fraseQueValeComecarAntes() {
        assertTrue(EarlyStart.speculable("pesquisa no YouTube vídeos de gatos"))
        assertTrue(EarlyStart.speculable("qual a previsão do tempo amanhã"))
        assertTrue(EarlyStart.speculable("Jarvis, mostra onde fica o modo avião"))
        assertFalse(EarlyStart.speculable("manda pro"))
        assertFalse(EarlyStart.speculable("pesquisa vídeos de"))
        assertFalse(EarlyStart.speculable("abre"))
        assertFalse(EarlyStart.speculable("sim"))
        assertFalse(EarlyStart.speculable("pode mandar"))
        assertFalse(EarlyStart.speculable("não"))
        assertFalse(EarlyStart.speculable("para"))
        assertFalse(EarlyStart.speculable("tchau Jarvis"))
    }

    @Test
    fun mesmaFrase() {
        assertTrue(EarlyStart.same("Abre o Maps.", "abre o maps"))
        assertTrue(EarlyStart.same("Jarvis, qual a previsão", "qual a previsão"))
        assertFalse(EarlyStart.same("pesquisa gatos", "pesquisa gatos fofos"))
        assertFalse(EarlyStart.same("", ""))
    }

    @Test
    fun alvoNoFimDaFraseEspera() {
        assertTrue(EarlyStart.endsWithName("abre o google", "Google"))
        assertTrue(EarlyStart.endsWithName("toca em configurações", "Configurações"))
        assertTrue(EarlyStart.endsWithName("abre o goo", "Google Fotos"))
        assertFalse(EarlyStart.endsWithName("abre o google e pesquisa gatos", "Google"))
        assertFalse(EarlyStart.endsWithName("vai em bateria e desliga a economia", "Bateria"))
    }

    private fun grid(cols: Int, rows: Int, w: Int, h: Int, x0: Int, y0: Int, labels: List<String>): List<KeyGrid.Item> {
        val out = ArrayList<KeyGrid.Item>()
        var k = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            val x = x0 + c * (w + 8); val y = y0 + r * (h + 8)
            out.add(KeyGrid.Item(labels[k++ % labels.size], x, y, x + w, y + h))
        }
        return out
    }

    @Test
    fun gradeDeTeclas() {
        val calc = grid(4, 5, 260, 180, 20, 900,
            listOf("AC", "( )", "%", "÷", "7", "8", "9", "×", "4", "5", "6", "−", "1", "2", "3", "+", "+/−", "0", ",", "="))
        val display = KeyGrid.Item("12×12", 20, 200, 1060, 500)       // visor (não é tecla)
        val items: List<KeyGrid.Item?> = listOf(display) + calc
        val keys = KeyGrid.keys(items)
        assertEquals(20, keys.size)
        assertFalse(0 in keys)

        // Discador do Samsung (rótulos por extenso) com uma tecla de rótulo comprido no meio
        val dial = grid(3, 4, 300, 200, 40, 800, listOf("um", "dois", "três", "quatro", "cinco", "seis", "sete", "oito", "nove", "asterisco", "zero", "cerquilha"))
        assertEquals(12, KeyGrid.keys(dial).size)

        // Tela inicial: ícones do mesmo tamanho, mas com nomes de apps → não é teclado
        val home = grid(5, 4, 200, 240, 0, 300, listOf("WhatsApp", "Gmail", "Fotos", "Câmera", "Relógio", "Agenda", "Maps", "Chrome", "Play Store", "YouTube"))
        assertTrue(KeyGrid.keys(home).isEmpty())

        // Lista de uma coluna (mesmo tamanho, rótulos curtos) → não é grade
        val list = grid(1, 8, 1000, 120, 0, 300, listOf("A", "B", "C", "D", "E", "F", "G", "H"))
        assertTrue(KeyGrid.keys(list).isEmpty())

        // Poucas teclas (4) → não conta
        assertTrue(KeyGrid.keys(grid(2, 2, 200, 200, 0, 0, listOf("1", "2", "3", "4"))).isEmpty())
    }
}
