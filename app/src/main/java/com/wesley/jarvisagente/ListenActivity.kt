package com.wesley.jarvisagente

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Tela transparente que ouve um comando (ou uma resposta, como "sim"/"não").
 * Usa o reconhecimento de voz do aparelho, preferindo o modo offline.
 * Também aceita digitar, para lugares barulhentos.
 */
class ListenActivity : Activity() {

    private var recognizer: SpeechRecognizer? = null
    private var delivered = false
    private var cancelAt = 0L          // cancelamento nosso: o ERROR_CLIENT que vem depois não é erro de verdade
    private var busyRetries = 0
    private lateinit var title: TextView
    private lateinit var heard: TextView
    private lateinit var input: EditText

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prompt = intent.getStringExtra(EXTRA_PROMPT)
        val textOnly = intent.getBooleanExtra(EXTRA_TEXT_ONLY, false)

        val root = FrameLayout(this)
        root.setOnClickListener { deliver(null) }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
            background = GradientDrawable().apply {
                cornerRadius = dp(24f).toFloat()
                setColor(Color.rgb(16, 20, 30))
                setStroke(dp(1f), Color.argb(140, 79, 195, 247))
            }
            isClickable = true
        }
        title = TextView(this).apply {
            setTextColor(Color.rgb(129, 212, 250)); textSize = 15f
            text = prompt ?: "Ouvindo…"
        }
        heard = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 20f
            setPadding(0, dp(8f), 0, dp(12f))
            text = ""
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        input = EditText(this).apply {
            hint = "ou digite aqui"
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            imeOptions = EditorInfo.IME_ACTION_SEND
            isSingleLine = true
            setOnEditorActionListener { _, actionId, ev ->
                if (actionId == EditorInfo.IME_ACTION_SEND || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    sendTyped(); true
                } else false
            }
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_DOWN && recognizer != null) {
                    cancelAt = SystemClock.elapsedRealtime(); recognizer?.cancel()
                    title.text = "Digite e toque em Enviar"
                }
                false
            }
        }
        val send = Button(this).apply { text = "Enviar"; setOnClickListener { sendTyped() } }
        val mic = Button(this).apply { text = "🎤"; setOnClickListener { startListening() } }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(mic)
        row.addView(send)

        card.addView(title); card.addView(heard); card.addView(row)
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        lp.setMargins(dp(12f), 0, dp(12f), dp(24f))
        root.addView(card, lp)
        setContentView(root)

        if (textOnly) {
            input.hint = "digite o comando e toque em Enviar"
            input.requestFocus()
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        } else startListening()
    }

    private fun sendTyped() {
        val t = input.text.toString().trim()
        if (t.isNotEmpty()) deliver(t)
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            title.text = "Sem permissão de microfone. Digite o comando ou libere no app Jarvis Agente."
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            title.text = "Reconhecimento de voz indisponível. Digite o comando."
            return
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { title.text = intent.getStringExtra(EXTRA_PROMPT) ?: "Ouvindo… pode falar" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { title.text = "Entendendo…" }
            override fun onError(error: Int) {
                if (delivered) return
                if (error == SpeechRecognizer.ERROR_CLIENT && SystemClock.elapsedRealtime() - cancelAt < 800) return
                // Reconhecedor ainda ocupado (ex.: a escuta contínua acabou de soltar o microfone): tenta de novo sozinho.
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && busyRetries < 2) {
                    busyRetries++; title.postDelayed({ if (!delivered) startListening() }, 350L * busyRetries); return
                }
                title.text = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Não ouvi nada. Toque em 🎤 ou digite."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                        "Sem internet para a voz. Digite o comando."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Sem permissão de microfone."
                    SpeechRecognizer.ERROR_AUDIO -> "O microfone está ocupado (ligação ou outro app). Digite o comando."
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "Português indisponível no reconhecimento de voz agora. Digite o comando."
                    else -> "Erro na voz ($error). Toque em 🎤 ou digite."
                }
            }
            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val t = list?.firstOrNull()?.trim().orEmpty()
                if (t.isNotEmpty()) { heard.text = t; deliver(t) } else title.text = "Não entendi. Toque em 🎤 ou digite."
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard.text = it }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            // Respostas curtas de confirmação: o reconhecedor prefere estas palavras (API 33+).
            if (Build.VERSION.SDK_INT >= 33) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS,
                arrayListOf("sim", "não", "cancela", "pode mandar", "Jarvis"))
        }
        heard.text = ""
        r.startListening(i)
    }

    private fun deliver(text: String?) {
        if (delivered) return
        delivered = true
        cancelAt = SystemClock.elapsedRealtime()
        recognizer?.cancel()
        val cb = callback
        callback = null
        finish()
        overridePendingTransition(0, 0)
        cb?.invoke(text)
    }

    override fun onPause() {
        super.onPause()
        // Se o usuário sair da tela sem responder, conta como cancelado.
        if (isFinishing) return
        deliver(null)
    }

    override fun onDestroy() {
        recognizer?.destroy(); recognizer = null
        if (!delivered) { delivered = true; val cb = callback; callback = null; cb?.invoke(null) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROMPT = "prompt"
        const val EXTRA_TEXT_ONLY = "text_only"

        @Volatile private var callback: ((String?) -> Unit)? = null

        /** Abre a escuta. O resultado chega no callback (texto ou null se cancelado). */
        fun listen(ctx: Context, prompt: String?, textOnly: Boolean = false, cb: (String?) -> Unit) {
            callback?.invoke(null)
            callback = cb
            val i = Intent(ctx, ListenActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            if (prompt != null) i.putExtra(EXTRA_PROMPT, prompt)
            if (textOnly) i.putExtra(EXTRA_TEXT_ONLY, true)
            ctx.startActivity(i)
        }
    }
}
