import com.wesley.jarvisagente.CommandParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "toca em pesquisar", "toca na lupa": cada app chama a busca de um jeito e o Jarvis tem de reconhecer todos. */
class NomesNaTelaTest {
    private fun nota(dito: String, rotulo: String) = CommandParser.matchScore(CommandParser.cleanTarget(dito), rotulo)

    @Test fun buscaComOutroNome() {
        for (r in listOf("Pesquise configurações", "Pesquisar nas configurações", "Pesquisar", "Buscar", "Busque aqui", "Procurar", "Pesquisa", "Buscar produtos"))
            for (d in listOf("pesquisar", "a pesquisa", "a busca", "buscar", "a lupa", "a barra de pesquisa"))
                assertTrue("“$d” × “$r” = ${nota(d, r)}", nota(d, r) >= 75)
    }

    @Test fun oNomeExatoGanha() {
        assertEquals(100, nota("pesquisar", "Pesquisar"))
        assertTrue(nota("pesquisar", "Pesquisar") > nota("pesquisar", "Buscar"))
        assertTrue(nota("buscar", "Buscar") > nota("buscar", "Pesquisa por voz"))
    }

    @Test fun naoConfundeComOutroBotao() {
        for (r in listOf("Compartilhar", "Histórico", "Limpar pesquisa", "Excluir histórico de busca", "Minha lista"))
            assertTrue("“pesquisar” × “$r” = ${nota("pesquisar", r)}", nota("pesquisar", r) < nota("pesquisar", "Buscar"))
        assertTrue(nota("pesquisar", "Compartilhar") < 60)
    }
}
