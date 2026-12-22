package com.wesley.carhome

import android.app.Application
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v126: o modo voz mais tolerante (registro de 21/12: metade das tentativas voltava "não entendeu" e a janelinha fechava). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V126Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** Não entendeu: pede para repetir 2 vezes; ninguém falou: 1 vez; depois se despede. */
    @Test
    fun pedeParaRepetir() {
        assertEquals("Não entendi. Pode repetir?", OverlayService.retryPrompt(SpeechRecognizer.ERROR_NO_MATCH, 0))
        assertEquals("Não entendi. Pode repetir?", OverlayService.retryPrompt(SpeechRecognizer.ERROR_NO_MATCH, 1))
        assertNull(OverlayService.retryPrompt(SpeechRecognizer.ERROR_NO_MATCH, 2))
        assertEquals("Não ouvi. Pode falar.", OverlayService.retryPrompt(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, 0))
        assertNull(OverlayService.retryPrompt(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, 1))
    }

    /** O que apareceu no meio vale como pedido quando tem pelo menos 3 letras. */
    @Test
    fun oQueOuviuNoMeio() {
        assertEquals("abre o portão", OverlayService.usablePartial(" abre o portão "))
        assertNull(OverlayService.usablePartial(""))
        assertNull(OverlayService.usablePartial("é"))
        assertNull(OverlayService.usablePartial(null))
    }

    /** A linha do microfone no registro diz se o começo se perdeu e o pico da voz. */
    @Test
    fun linhaDoMicrofone() {
        val perdido = OverlayService.micLine("não entendeu", 1_000L, 1_400L, 1_450L, 6.5f)
        assertTrue(perdido, perdido.contains("pronto em 400 ms") && perdido.contains("o começo pode ter se perdido") && perdido.contains("6.5 dB"))
        val ok = OverlayService.micLine("entendeu", 1_000L, 1_300L, 2_100L, 8.0f)
        assertTrue(ok, ok.contains("a fala começou 800 ms depois de pronto"))
        assertTrue(OverlayService.micLine("não entendeu", 1_000L, 0L, 0L, -100f).contains("a fala não começou"))
    }

    /** As pausas: o pedido ao reconhecedor espera 1,5 s de silêncio. */
    @Test
    fun pausas() {
        val i = MainActivity.speechIntent(app)
        assertEquals(1_500L, i.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0L))
        assertEquals("pt-BR", i.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    /** A câmera também abre por "imagens da garagem", "câmera do portão", "mostra o portão"; o portão continua sendo o portão. */
    @Test
    fun frasesDaCamera() {
        for (f in listOf("imagens da garagem", "imagem do portão", "câmera do portão", "mostra o portão", "quero ver a garagem", "abre a câmera", "vídeo da garagem")) {
            assertTrue(f, CameraJanela.VOICE.containsMatchIn(f))
        }
        for (f in listOf("abre o portão", "fecha o portão", "ver se o portão fechou", "câmera de ré", "liga a câmera de ré", "abre a câmera 360")) {
            assertFalse(f, CameraJanela.VOICE.containsMatchIn(f))
        }
        val cfg = Config(app)
        cfg.cameraLogin = "fulano"
        cfg.cameraPassword = "s3nh4-falsa"
        Brain.reload(app)
        assertEquals("Abrindo a câmera da garagem.", Brain.answer("imagens da garagem").text)
    }

    /** O Claude também abre a câmera (a ferramenta nova). */
    @Test
    fun ferramentaDaCamera() {
        Brain.reload(app)
        assertEquals(CameraJanela.SAY_NOT_SET, Brain.execTool("camera_da_garagem", org.json.JSONObject()))
    }
}
