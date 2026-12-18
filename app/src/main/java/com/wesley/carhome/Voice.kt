package com.wesley.carhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Voz do app. Procura, entre os motores de fala instalados na central, um que fale
 * português; se não houver nenhum, usa a voz embutida no próprio app (LocalTts).
 * `info` diz em português o que encontrou, para mostrar na tela.
 */
class Voice(
    private val ctx: Context,
    private val onDone: (utteranceId: String) -> Unit = {},
    private val onState: (ready: Boolean, info: String) -> Unit = { _, _ -> },
) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private val queue = mutableListOf<String?>(null)   // null = motor padrão do sistema
    private val tried = mutableListOf<String>()
    private var found: List<String> = emptyList()
    private var closed = false
    private var embedded = false

    @Volatile var ready = false
        private set
    @Volatile var info = "procurando a voz da central..."
        private set

    init {
        if (Config(ctx).embeddedVoice) useEmbedded() else tryNext()
    }

    /**
     * v117 (auditoria USO2-06): a voz embutida ainda não está no aparelho (instalação nova, dados apagados, download
     * falhando): a fala devolve "sem voz", para a tela avisar e mostrar a resposta escrita, e o download continua.
     */
    private fun embeddedReady(): Boolean {
        if (LocalTts.installed(ctx)) return true
        LocalTts.prepare(ctx)
        info = "A voz do Jarvis ainda está sendo baixada (uma vez só). Enquanto isso, as respostas aparecem só escritas."
        if (!warnedMute) {
            warnedMute = true
            Registro.w("voz", "a voz embutida ainda não está no aparelho: respondendo só por escrito até ela baixar")
        }
        return false
    }

    private var warnedMute = false

    private fun useEmbedded() {
        embedded = true
        ready = true
        info = "Usando a voz embutida do app."
        LocalTts.prepare(ctx)
        main.post { onState(true, info) }
    }

    private fun tryNext() {
        if (closed) return
        if (queue.isEmpty()) {
            // a central não tem motor de voz com português: usa a voz que vem dentro do app
            useEmbedded()
            return
        }
        val engine = queue.removeAt(0)
        val holder = arrayOfNulls<TextToSpeech>(1)
        val listener = TextToSpeech.OnInitListener { status -> main.post { handle(holder[0], engine, status) } }
        holder[0] = try {
            if (engine == null) TextToSpeech(ctx, listener) else TextToSpeech(ctx, listener, engine)
        } catch (e: Exception) {
            null
        }
        if (holder[0] == null) tryNext()
    }

    private fun handle(t: TextToSpeech?, engine: String?, status: Int) {
        if (closed || t == null) { t?.shutdown(); return }
        val name = engine ?: (try { t.defaultEngine } catch (e: Exception) { null }) ?: "padrão"

        // na primeira tentativa, descobre os outros motores instalados
        if (engine == null) {
            found = try { t.engines.map { it.name } } catch (e: Exception) { emptyList() }
            for (other in found) if (other != name && other !in queue) queue.add(other)
        }
        tried.add(name)

        if (status == TextToSpeech.SUCCESS && setPortuguese(t)) {
            tts = t
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { main.post { onDone(utteranceId.orEmpty()) } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { main.post { onDone(utteranceId.orEmpty()) } }
            })
            ready = true
            info = "Voz pronta (motor: $name)."
            onState(true, info)
        } else {
            try { t.shutdown() } catch (e: Exception) { }
            tryNext()
        }
    }

    private fun setPortuguese(t: TextToSpeech): Boolean {
        for (locale in listOf(Locale("pt", "BR"), Locale("pt"), Locale("pt", "PT"))) {
            val r = try { t.setLanguage(locale) } catch (e: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
            if (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED) return true
        }
        return false
    }

    /** Fala o texto. Devolve false se a central não tem voz (aí nada é falado). */
    fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        if (embedded) {
            if (!embeddedReady()) return false
            LocalTts.speak(ctx, text, flush) { main.post { if (!closed) onDone(utteranceId) } }
            return true
        }
        val t = tts
        if (!ready || t == null) return false
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return t.speak(text, mode, null, utteranceId) == TextToSpeech.SUCCESS
    }

    /** Fala que recebe as frases aos poucos. */
    interface SpeechStream {
        fun add(text: String)
        fun end()
    }

    /** Abre uma fala em fluxo; `onDone(utteranceId)` é chamado quando terminar. Null se não houver voz. */
    fun stream(utteranceId: String, flush: Boolean): SpeechStream? {
        if (embedded) {
            if (!embeddedReady()) return null
            val st = LocalTts.stream(ctx, flush) { main.post { if (!closed) onDone(utteranceId) } }
            return object : SpeechStream {
                override fun add(text: String) = st.add(text)
                override fun end() = st.end()
            }
        }
        val t = tts ?: return null
        if (!ready) return null
        if (flush) try { t.stop() } catch (e: Exception) { }
        return object : SpeechStream {
            private var pending: String? = null
            override fun add(text: String) {
                pending?.let { t.speak(it, TextToSpeech.QUEUE_ADD, null, "parcial") }
                pending = text
            }
            override fun end() {
                t.speak(pending ?: " ", TextToSpeech.QUEUE_ADD, null, utteranceId)
            }
        }
    }

    fun speaking(): Boolean = if (embedded) LocalTts.speaking() else (try { tts?.isSpeaking } catch (e: Exception) { false } == true)

    /** Texto de estado para mostrar na tela. */
    fun status(): String = if (embedded) LocalTts.state else info

    fun stop() {
        if (embedded) LocalTts.stop() else try { tts?.stop() } catch (e: Exception) { }
    }

    fun shutdown() {
        closed = true
        ready = false
        try { tts?.shutdown() } catch (e: Exception) { }
    }
}
