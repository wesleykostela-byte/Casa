import com.wesley.jarvisagente.*
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * Roda no CI (`gradle testReleaseUnitTest`, antes de gerar o APK) os MESMOS casos de tests/ParserTest.kt:
 * as frases (`cases`), as sequências (`seqs`) e o `main()` dele (que também confere as respostas sim/não).
 * Não copie casos para cá: acrescente no ParserTest.kt, que continua rodando à mão com o kotlinc.
 * Fica no pacote raiz, como o ParserTest.kt, para enxergar `cases`, `seqs` e `d()`.
 */
class CommandParserJUnitTest {

    @Test
    fun frases() {
        val falhas = cases.mapNotNull { (frase, esperado) ->
            val obtido = d(CommandParser.parse(frase))
            if (obtido != esperado) "\"$frase\"\n    esperado: $esperado\n    obtido:   $obtido" else null
        }
        if (falhas.isNotEmpty()) fail("${falhas.size} de ${cases.size} frases falharam:\n" + falhas.joinToString("\n"))
    }

    @Test
    fun sequencias() {
        val falhas = seqs.mapNotNull { (frase, esperado) ->
            val obtido = CommandParser.parseSequence(frase)?.joinToString(" | ") { d(it.second) } ?: "-"
            if (obtido != esperado) "\"$frase\"\n    esperado: $esperado\n    obtido:   $obtido" else null
        }
        if (falhas.isNotEmpty()) fail("${falhas.size} de ${seqs.size} sequências falharam:\n" + falhas.joinToString("\n"))
    }

    /** O main() do ParserTest.kt imprime "N casos, X falhas"; exige 0 (pega também as respostas sim/não). */
    @Test
    fun mainDoParserTest() {
        val buf = ByteArrayOutputStream()
        val antes = System.out
        System.setOut(PrintStream(buf, true, "UTF-8"))
        try { main() } finally { System.setOut(antes) }
        val saida = buf.toString("UTF-8")
        assertTrue("ParserTest.main() acusou falhas:\n$saida", Regex("""\b0 falhas""").containsMatchIn(saida))
    }
}
