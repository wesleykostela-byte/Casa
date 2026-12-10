package com.wesley.carhome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Janelinha de voz que aparece POR CIMA de qualquer app (Waze, música...).
 * Ouve um pedido, responde em voz alta e some. Não abre a tela cheia do app.
 */
class OverlayService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var wm: WindowManager? = null
    private var card: LinearLayout? = null
    private var title: TextView? = null
    private var body: TextView? = null
    private var recognizer: SpeechRecognizer? = null
    private var voice: Voice? = null
    private var busy = false
    private var followUps = 0
    @Volatile private var speakingNow = false
    private var bargeIn: SpeechRecognizer? = null
    private var lastSpoken = ""
    private var focus: android.media.AudioFocusRequest? = null

    /** Pausa a música (ou o rádio) enquanto a janelinha ouve e fala; ela volta quando a janelinha some. */
    private fun holdAudio() {
        if (focus != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { }
                .build()
            am.requestAudioFocus(req)
            focus = req
        } catch (e: Throwable) { }
    }

    private fun releaseAudio() {
        val f = focus ?: return
        focus = null
        try { (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).abandonAudioFocusRequest(f) } catch (e: Throwable) { }
    }
    private val hide = Runnable { finish() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification())
        voice = Voice(this, onDone = { id ->
            speakingNow = false
            stopBargeIn()
            when (id) {
                UTT_ASK -> if (busy && followUps < 3) { followUps++; listen() } else main.postDelayed(hide, 1200)
                UTT -> main.postDelayed(hide, 1200)
            }
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (busy) {
            // dois toques enquanto ele fala = interrompe e já ouve; enquanto ouve = cancela
            if (voice?.speaking() == true || speakingNow) {
                speakingNow = false
                voice?.stop()
                main.removeCallbacks(hide)
                stopBargeIn()
                listen()
            } else {
                finish()
            }
            return START_NOT_STICKY
        }
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
        if (!showCard()) {
            Config(this).lastWake = "às $time: a janelinha NÃO pôde aparecer por cima (permissão: ${Settings.canDrawOverlays(this)}); tentei abrir a tela cheia"
            // sem permissão para aparecer por cima: abre a tela cheia, como antes
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_LISTEN, true)
            )
            finish()
            return START_NOT_STICKY
        }
        Config(this).lastWake = "às $time: janelinha mostrada, ouvindo"
        busy = true
        followUps = 0
        holdAudio()
        Brain.reload(this)
        listen()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (e: Exception) { }
        stopBargeIn()
        releaseAudio()
        voice?.shutdown()
        removeCard()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun finish() {
        busy = false
        speakingNow = false
        stopBargeIn()
        releaseAudio()
        main.removeCallbacks(hide)
        try { recognizer?.cancel() } catch (e: Exception) { }
        voice?.stop()
        removeCard()
        stopForeground(true)
        stopSelf()
    }

    // ---------- ouvir, pensar, falar ----------

    private fun listen() {
        show("🎤  Ouvindo...", "Pode falar.")
        voice?.stop()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            show("Sem reconhecimento de voz", "Esta central não tem reconhecimento de voz.")
            main.postDelayed(hide, 3000)
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        try {
            rec.startListening(MainActivity.speechIntent(this))
        } catch (e: Exception) {
            show("Microfone", "Não consegui ligar o microfone: ${e.message}")
            main.postDelayed(hide, 3000)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) {
                show("Não entendi", "Chame de novo quando quiser.")
                main.postDelayed(hide, 2000)
            } else {
                think(text)
            }
        }

        override fun onError(error: Int) {
            show("Microfone", MainActivity.speechError(error).replace("Toque no microfone quando quiser falar.", "Chame de novo quando quiser."))
            main.postDelayed(hide, 2200)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { show("Entendendo...", "") }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun think(text: String) {
        show("Pensando...", "Você: $text")
        io.execute {
            Brain.overlayMode = true
            val answer = try { Brain.answer(text) } catch (e: Throwable) { Brain.Answer("Erro: ${e.message}", false) }
            main.post {
                if (!busy) return@post
                show("Claude", answer.screen)
                lastSpoken = answer.text
                // resposta que termina em pergunta (ex.: "quer que eu leve?"): volta a ouvir
                val asks = answer.text.trim().endsWith("?") && !answer.leftApp
                main.removeCallbacks(hide)
                val spoke = voice?.speak(answer.text, if (asks) UTT_ASK else UTT, flush = true) == true
                if (spoke) {
                    speakingNow = true
                    if (asks && Config(this).bargeIn) startBargeIn()
                }
                // sem voz: deixa o texto na tela por um tempo proporcional ao tamanho
                if (!spoke) main.postDelayed(hide, (3000 + answer.text.length * 60L).coerceAtMost(15000))
                // rede de segurança: nunca fica preso na tela
                main.postDelayed(hide, 90_000)
            }
        }
    }

    // ---------- responder por cima da fala (experimental) ----------

    /**
     * Enquanto a voz lê as opções, o microfone também ouve. Se você falar a escolha, a voz para
     * e o pedido segue. Pode confundir a própria voz do carro com a sua; por isso só é usado
     * quando a resposta termina em pergunta, e frases iguais ao que o carro está falando são ignoradas.
     */
    private fun startBargeIn() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        stopBargeIn()
        val rec = try { SpeechRecognizer.createSpeechRecognizer(this) } catch (e: Exception) { return }
        bargeIn = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val heard = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (heard.isNotEmpty() && !isEcho(heard) && speakingNow) {
                    speakingNow = false
                    voice?.stop()
                    stopBargeIn()
                    think(heard)
                } else if (speakingNow) {
                    main.postDelayed({ if (speakingNow) startBargeIn() }, 200)
                }
            }
            override fun onError(error: Int) {
                if (speakingNow) main.postDelayed({ if (speakingNow) startBargeIn() }, 300)
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        try { rec.startListening(MainActivity.speechIntent(this)) } catch (e: Exception) { }
    }

    private fun stopBargeIn() {
        val r = bargeIn ?: return
        bargeIn = null
        try { r.cancel(); r.destroy() } catch (e: Exception) { }
    }

    /** O microfone ouviu a própria voz do carro? (palavras quase todas iguais ao que ela está dizendo) */
    private fun isEcho(heard: String): Boolean {
        fun words(x: String) = x.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.toSet()
        val h = words(heard)
        if (h.isEmpty()) return true
        val said = words(lastSpoken)
        return h.count { it in said }.toFloat() / h.size >= 0.7f
    }

    // ---------- a janelinha ----------

    private fun showCard(): Boolean {
        if (card != null) return true
        if (!Settings.canDrawOverlays(this)) return false
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val t = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val b = TextView(this).apply {
            setTextColor(0xFFE6E9EC.toInt())
            textSize = 20f
            maxLines = 9
            setLineSpacing(0f, 1.15f)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(18))
            background = GradientDrawable().apply {
                setColor(0xF0182028.toInt())
                cornerRadius = dp(22).toFloat()
                setStroke(dp(2), 0xFF3A5BA0.toInt())
            }
            addView(t)
            addView(b)
            setOnClickListener { finish() }   // tocar na janelinha cancela
        }
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val width = (resources.displayMetrics.widthPixels * 0.6f).toInt()
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(110)
        }
        return try {
            manager.addView(box, params)
            wm = manager; card = box; title = t; body = b
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun show(head: String, text: String) {
        title?.text = head
        body?.text = text
        body?.visibility = if (text.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun removeCard() {
        val c = card ?: return
        try { wm?.removeView(c) } catch (e: Exception) { }
        card = null; title = null; body = null
    }

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Voz do Casa no Carro", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("Casa no Carro")
            .setContentText("Ouvindo o seu pedido")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val CHANNEL = "voz"
        private const val NOTIFICATION_ID = 41
        private const val UTT = "janelinha"
        private const val UTT_ASK = "janelinha_pergunta"

        /** Chama a janelinha de voz por cima do app que estiver na tela. */
        fun start(ctx: Context) {
            val intent = Intent(ctx, OverlayService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
            } catch (e: Exception) {
                Config(ctx).lastWake = "o serviço da janelinha não iniciou: ${e.javaClass.simpleName}: ${e.message}"
                try {
                    ctx.startActivity(
                        Intent(ctx, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            .putExtra(MainActivity.EXTRA_LISTEN, true)
                    )
                } catch (e2: Exception) { }
            }
        }
    }
}
