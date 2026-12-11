package com.wesley.carhome

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tela cheia do app: botões grandes, conversa e configurações. A lógica fica em [Brain]. */
class MainActivity : AppCompatActivity() {

    private lateinit var voice: Voice
    private var voiceWarned = false

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var resumed = false
    private var firstOpen = true
    private var listenRequested = false

    private var gateArmed = false
    private val handler = Handler(Looper.getMainLooper())
    private val disarmGate = Runnable { setGateArmed(false) }

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var statusView: TextView
    private lateinit var input: EditText
    private lateinit var lightsContainer: LinearLayout
    private lateinit var btnGate: Button
    private lateinit var btnMic: Button

    /** Reserva: janela de voz do Google, para centrais sem o reconhecedor embutido. */
    private val speechDialog =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val text = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                if (!text.isNullOrBlank()) ask(text)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Brain.reload(this)

        logView = findViewById(R.id.log)
        logScroll = findViewById(R.id.logScroll)
        statusView = findViewById(R.id.status)
        input = findViewById(R.id.input)
        lightsContainer = findViewById(R.id.lightsContainer)
        btnGate = findViewById(R.id.btnGate)
        btnMic = findViewById(R.id.btnMic)

        voice = Voice(
            this,
            onDone = { id -> if (id == UTT_REOPEN) reopenMicIfWanted() },
            onState = { ready, info -> if (!ready) warnNoVoice(info) },
        )

        if (intent?.getBooleanExtra(EXTRA_LISTEN, false) == true) listenRequested = true
        btnGate.setOnClickListener { onGateClick() }
        // toque longo no botão do portão = fechar
        btnGate.setOnLongClickListener {
            handler.removeCallbacks(disarmGate)
            setGateArmed(false)
            runAction("Fechando o portão") { Brain.doGate(close = true) }
            true
        }
        btnMic.setOnClickListener { if (listening) stopListening() else listen() }
        findViewById<Button>(R.id.btnAllOn).setOnClickListener {
            runAction("Ligando todas") { Brain.doAllLights(true) }
        }
        findViewById<Button>(R.id.btnAllOff).setOnClickListener {
            runAction("Desligando todas") { Brain.doAllLights(false) }
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            Brain.claude?.reset()
            logView.text = ""
            statusView.text = "Conversa apagada."
        }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendTyped() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }

        // quando o Jarvis responde: mostra na tela e para de ouvir enquanto o carro fala
        JarvisListener.onReply = { text, line ->
            if (listening) stopListening()
            appendLog("Jarvis do trabalho: $text")
            statusView.text = "Resposta do Jarvis do trabalho."
            if (!voice.speak(line, UTT_PLAIN, flush = false)) warnNoVoice(voice.info)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_LISTEN, false)) {
            listenRequested = true
            if (resumed) startRequestedListen()
        }
    }

    private fun startRequestedListen() {
        listenRequested = false
        voice.stop()
        handler.postDelayed({ if (resumed && !listening) listen() }, 350)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        KeepAlive.screenVisible = true
        Brain.reload(this)
        buildLightButtons()
        statusView.text = Brain.statusLine()
        KeepAlive.start(this, "app aberto")
        if (listenRequested) { firstOpen = false; startRequestedListen() }
        if (firstOpen) {
            firstOpen = false
            if (Brain.cfg.listenOnOpen && Brain.claude != null) handler.postDelayed({ if (resumed) listen() }, 900)
        }
    }

    override fun onPause() {
        resumed = false
        KeepAlive.screenVisible = false
        if (listening) stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        JarvisListener.onReply = null
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        voice.shutdown()
        super.onDestroy()
    }

    private fun buildLightButtons() {
        lightsContainer.removeAllViews()
        val lights = Brain.lights
        if (lights.isEmpty()) {
            lightsContainer.addView(TextView(this).apply {
                text = "Nenhuma luz cadastrada."
                textSize = 18f
            })
            return
        }
        for (light in lights) {
            val b = Button(this).apply {
                text = light.name
                textSize = 22f
                isAllCaps = false
                minHeight = dp(80)
                minimumHeight = dp(80)
                setOnClickListener { runAction(light.name) { Brain.doToggleLight(light) } }
            }
            lightsContainer.addView(
                b,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6) }
            )
        }
    }

    // ---------- portão pelo botão (toque duplo de segurança) ----------

    private fun onGateClick() {
        if (!gateArmed) {
            setGateArmed(true)
            handler.postDelayed(disarmGate, 3000)
            return
        }
        handler.removeCallbacks(disarmGate)
        setGateArmed(false)
        runAction("Abrindo o portão") { Brain.doOpenGate() }
    }

    private fun setGateArmed(armed: Boolean) {
        gateArmed = armed
        btnGate.text = if (armed) "Toque de novo para abrir" else "Abrir portão"
    }

    private fun runAction(label: String, block: () -> String) {
        statusView.text = "$label..."
        lifecycleScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                "Erro: ${e.message}"
            }
            statusView.text = msg
        }
    }

    // ---------- ouvir ----------

    private fun listen() {
        voice.stop()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            listenWithDialog()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(recognitionListener)
            recognizer = it
        }
        try {
            rec.startListening(speechIntent(this))
            setListening(true)
        } catch (e: Exception) {
            setListening(false)
            statusView.text = "Não consegui ligar o microfone: ${e.message}"
        }
    }

    private fun stopListening() {
        recognizer?.cancel()
        setListening(false)
    }

    private fun setListening(on: Boolean) {
        listening = on
        btnMic.text = if (on) "Ouvindo... (toque para parar)" else "🎤  Falar"
        if (on) statusView.text = "Pode falar."
    }

    private fun listenWithDialog() {
        val intent = speechIntent(this).putExtra(RecognizerIntent.EXTRA_PROMPT, "Pode falar")
        try {
            speechDialog.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Esta central não tem reconhecimento de voz. Instale o app Google ou use o teclado.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen()
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            setListening(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) statusView.text = "Não entendi. Toque no microfone para tentar de novo."
            else ask(text)
        }

        override fun onError(error: Int) {
            setListening(false)
            statusView.text = speechError(error)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // ---------- entender e responder ----------

    private fun sendTyped() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        ask(text)
    }

    private fun ask(text: String) {
        appendLog("Você: $text")
        btnMic.isEnabled = false
        statusView.text = "Pensando..."
        Brain.overlayMode = false
        lifecycleScope.launch {
            val answer = withContext(Dispatchers.IO) {
                try { Brain.answer(text) } catch (e: Throwable) { Brain.Answer(Brain.friendlyError(e), false) }
            }
            appendLog("Jarvis: ${answer.screen.let { if (it != answer.text) answer.text + "\n" + it else it }}")
            statusView.text = "Pronto."
            btnMic.isEnabled = true
            speak(answer.text, reopenMic = !answer.leftApp)
        }
    }

    // ---------- falar ----------

    /** Fala a resposta; no modo conversa, volta a ouvir quando terminar de falar. */
    private fun speak(text: String, reopenMic: Boolean) {
        val spoke = voice.speak(text, if (reopenMic) UTT_REOPEN else UTT_PLAIN, flush = true)
        if (!spoke) warnNoVoice(voice.info)
    }

    /** Avisa uma vez, na tela, que a central não tem voz e o que fazer. */
    private fun warnNoVoice(info: String) {
        if (voiceWarned || voice.ready) return
        voiceWarned = true
        appendLog("⚠ Sem voz: $info As respostas ficam só na tela. Veja Configurações > Voz.")
    }

    /** Só reabre o microfone se o modo conversa estiver ligado E a resposta tiver sido falada. */
    private fun reopenMicIfWanted() {
        if (Brain.cfg.conversationMode && resumed && !listening && voice.ready) listen()
    }

    private fun appendLog(line: String) {
        logView.append(line + "\n\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_LISTEN = "ouvir"
        private const val REQ_MIC = 7
        private const val UTT_REOPEN = "resposta_reabrir"
        private const val UTT_PLAIN = "resposta"

        fun speechIntent(ctx: android.content.Context): Intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            }

        fun speechError(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "Não ouvi nada. Toque no microfone quando quiser falar."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Sem internet para o reconhecimento de voz."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta a permissão do microfone."
            else -> "O microfone parou (código $error)."
        }
    }
}
