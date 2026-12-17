package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.robolectric.annotation.Config as RoboConfig

/** v111 (auditoria COD-06): a voz fora do APK, baixada uma vez, conferida e aberta numa pasta à parte. */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V111Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun zip(f: File, vararg entries: Pair<String, String>) {
        ZipOutputStream(f.outputStream()).use { z ->
            for ((name, text) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray())
                z.closeEntry()
            }
        }
    }

    @Test
    fun abreSoAVozSemOPrefixo() {
        val dir = File(app.filesDir, "teste-voz").apply { deleteRecursively(); mkdirs() }
        val z = File(dir, "voz.zip")
        zip(z, "voz/modelo.onnx" to "modelo", "voz/tokens.txt" to "tokens", "voz/espeak-ng-data/pt_dict" to "dict", "outro.txt" to "fora")
        val dest = File(dir, "voz")
        VozBaixar.extract(z, dest)
        assertEquals("modelo", File(dest, "modelo.onnx").readText())
        assertEquals("dict", File(dest, "espeak-ng-data/pt_dict").readText())
        assertFalse(File(dest, "outro.txt").exists())
        assertFalse(File(dir, "outro.txt").exists())
    }

    @Test
    fun recusaNomeQueSaiDaPasta() {
        val dir = File(app.filesDir, "teste-voz2").apply { deleteRecursively(); mkdirs() }
        val z = File(dir, "voz.zip")
        zip(z, "voz/modelo.onnx" to "modelo", "voz/../../fora.txt" to "invasor")
        try {
            VozBaixar.extract(z, File(dir, "voz"))
            fail("devia recusar")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("nome inválido"))
        }
        assertFalse(File(dir, "fora.txt").exists())
        assertFalse(File(app.filesDir, "fora.txt").exists())
    }

    @Test
    fun confereOSha256EAVersao() {
        val f = File(app.filesDir, "conteudo.bin").apply { writeText("a voz") }
        val sha = MessageDigest.getInstance("SHA-256").digest("a voz".toByteArray()).joinToString("") { "%02x".format(it) }
        assertTrue(VozBaixar.matches(f, sha))
        assertFalse(VozBaixar.matches(f, VozBaixar.SHA256))
        val dir = File(app.filesDir, "voz-teste").apply { deleteRecursively(); mkdirs() }
        assertFalse(VozBaixar.installed(app, dir, "3"))
        File(dir, "modelo.onnx").writeText("m")
        File(dir, ".versao").writeText("3")
        assertTrue(VozBaixar.installed(app, dir, "3"))
        assertFalse(VozBaixar.installed(app, dir, "4"))
    }

    /** v112 (auditoria COD-11): as regras da conversa num lugar só, iguais para a janelinha e a tela principal. */
    @Test
    fun regrasDaConversaNumLugarSo() {
        assertTrue(Conversa.goodbye("Valeu, Jarvis!"))
        assertTrue(Conversa.goodbye("tchau tchau"))
        assertFalse(Conversa.goodbye("fecha o portão"))
        assertTrue(Conversa.bareClose("Jarvis, fecha."))
        assertEquals("fechar portão", Conversa.joinAfterClose("fechar.", "portão"))
        // a janelinha usa as mesmas
        assertEquals(Conversa.goodbye("pode fechar"), OverlayService.goodbye("pode fechar"))
    }
}
