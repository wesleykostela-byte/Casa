import com.wesley.jarvisagente.IconNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Botões sem texto: o nome interno vira pista para o Claude, nome em português e rótulo para a trava (v1.0.17). */
class IconNamesTest {
    @Test
    fun nomeEmPortugues() {
        val casos = mapOf(
            "com.whatsapp:id/send" to "enviar",
            "com.app:id/btn_share" to "compartilhar",
            "com.app:id/ivSearch" to "pesquisar",
            "com.app:id/action_bar_overflow_button" to "mais opções",
            "com.app:id/fab_add" to "adicionar",
            "com.app:id/btnSendMessage" to "enviar mensagem",
            "com.app:id/img_delete" to "excluir",
            "com.app:id/toolbar_back_button" to "voltar",
            "com.app:id/pay_now" to "pagar",
        )
        for ((id, certo) in casos) assertEquals(id, certo, IconNames.label(id))
    }

    @Test
    fun nomeQueNaoDizNada() {
        for (id in listOf(null, "", "com.google.android.youtube:id/0_resource_name_obfuscated", "com.app:id/image_view", "com.app:id/btn1",
            "com.app:id/container", "com.app:id/fl_root", "com.app:id/a", "com.app:id/xkz")) {
            assertNull("$id", IconNames.label(id))
            assertNull("$id", IconNames.hint(id))
        }
    }

    /** Palavra que o app não conhece ainda serve de pista para o Claude, mas não vira nome em português. */
    @Test
    fun palavraDesconhecidaSoViraPista() {
        assertEquals("btn_leaderboard", IconNames.hint("com.app:id/btn_leaderboard"))
        assertNull(IconNames.label("com.app:id/btn_leaderboard"))
    }
}
