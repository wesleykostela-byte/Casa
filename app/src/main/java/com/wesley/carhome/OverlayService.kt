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
 * Janelinha de voz por cima de qualquer app (Waze, música...), aberta pelos dois toques no mudo.
 *
 * Modo live (padrão): a conversa fica aberta. Você fala, a resposta começa a ser falada assim que
 * a primeira frase chega, e depois ela volta a ouvir sozinha. Se você falar enquanto ela fala,
 * ela se cala e ouve. A conversa termina depois de alguns segundos de silêncio, com "tchau",
 * tocando na janelinha ou com dois toques no mudo enquanto ela ouve.
 */
class OverlayService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var wm: WindowManager? = null
    private var card: LinearLayout? = null
    private var title: TextView? = null
    private var body: TextView? = null
    /** v100: a bolinha animada (ouvindo, pensando, falando), à esquerda do texto. */
    private var orb: JarvisOrbView? = null
    private var recognizer: SpeechRecognizer? = null
    private var voice: Voice? = null
    private var gate: VoiceGate? = null
    @Volatile private var busy = false
    @Volatile private var speakingNow = false
    @Volatile private var listeningNow = false
    @Volatile private var thinkingNow = false
    /**
     * Falas que chegaram com a janelinha aberta, para falar na vez certa: respostas do Jarvis do
     * trabalho e perguntas do próprio app (título, fala; [Ext.question] = pergunta que espera resposta).
     */
    private class Ext(val head: String, val line: String, val question: Boolean)
    private val external = ArrayDeque<Ext>()
    @Volatile private var turn = 0
    private var lastActivity = 0L
    private var lastSpoken = ""
    private var closeAfterSpeech = false
    /** A última resposta terminou com pergunta: depois de falar, ouve a resposta (e insiste até [FOLLOW_UP_MS]). */
    private var followUp = false
    private var followUpUntil = 0L
    private var retries = 0
    /** v92: o "fechar" ouvido sozinho, esperando o resto da frase ("portão"); null = nada esperando. */
    private var pendingClose: String? = null
    private var pendingCloseUntil = 0L
    /** Até quando ela insiste em ouvir a resposta de uma pergunta do app (o apito do sensor atrapalha). */
    private var questionUntil = 0L
    private var focus: android.media.AudioFocusRequest? = null
    private val hide = Runnable { finish() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
        try { startForeground(NOTIFICATION_ID, notification()) } catch (e: Exception) {
            Config(this).lastWake = "a janelinha não conseguiu ficar em primeiro plano: ${e.message}"
        }
        gate = VoiceGate(this)
        voice = Voice(this, onDone = { id -> if (id == UTT) onSpeechDone() })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v85: antes de tudo (no caminho do aviso, antes, o Brain nem era carregado: dois toques durante um aviso de
        // pneu num processo novo davam "configure a chave" ou um erro)
        try { Brain.reload(this) } catch (e: Throwable) { Falhas.anota("janelinha: recarregar", e) }
        val question = intent?.getStringExtra(EXTRA_ASK)
        val result = intent?.getStringExtra(EXTRA_SAY)
        if (result != null) {
            // resultado de uma resposta que não foi por voz (ex.: sinal de luz alta): fala e fecha
            if (busy) { sayResult(result); return START_NOT_STICKY }
            if (!showCard()) {
                Registro.w("janelinha", "não pude aparecer por cima para dizer: $result")
                finish()
                return START_NOT_STICKY
            }
            busy = true
            holdAudio()
            sayResult(result)
            main.postDelayed(hide, 60_000L)
            return START_NOT_STICKY
        }
        if (busy && question != null) {
            sayExternal("Jarvis", question, isQuestion = true)
            return START_NOT_STICKY
        }
        if (busy) {
            // dois toques enquanto ela fala = interrompe e já ouve; enquanto ouve = encerra
            if (speakingNow || voice?.speaking() == true) interruptAndListen() else finish()
            return START_NOT_STICKY
        }
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
        if (!showCard()) {
            if (question != null) {
                Registro.w("janelinha", "não pude aparecer por cima para perguntar: $question")
                finish()
                return START_NOT_STICKY
            }
            Config(this).lastWake = "às $time: a janelinha NÃO pôde aparecer por cima (permissão: ${Settings.canDrawOverlays(this)}); tentei abrir a tela cheia"
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_LISTEN, true).putExtra(MainActivity.EXTRA_LISTEN_TOKEN, MainActivity.LISTEN_TOKEN)
            )
            finish()
            return START_NOT_STICKY
        }
        Config(this).lastWake = if (question != null) "às $time: janelinha mostrada para perguntar" else "às $time: janelinha mostrada, ouvindo"
        busy = true
        lastActivity = System.currentTimeMillis()
        holdAudio()
        if (question != null) {
            // o app pergunta (ex.: chegando em casa): fala a pergunta e depois ouve a resposta
            external.addLast(Ext("Jarvis", question, question = true))
            speakExternal()
        } else {
            listen()
        }
        // rede de segurança: nenhuma conversa fica aberta mais de 10 minutos
        main.postDelayed(hide, 10 * 60_000L)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (e: Exception) { }
        gate?.stop()
        releaseAudio()
        voice?.shutdown()
        removeCard()
        io.shutdownNow()
        running = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun finish() {
        if (busy) Registro.i("janelinha", "conversa encerrada")
        busy = false
        pendingClose = null
        speakingNow = false
        listeningNow = false
        thinkingNow = false
        external.clear()
        turn++
        gate?.stop()
        releaseAudio()
        main.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (e: Exception) { }
        voice?.stop()
        Brain.claude?.cancel()
        removeCard()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private val live: Boolean get() = Config(this).liveMode

    // ---------- ouvir ----------

    private fun listen() {
        // v85: nunca por cima de uma fala ou de uma resposta pensando (um listen() atrasado cortava um aviso e deixava a
        // janelinha presa em "falando": nada mais era ouvido nem falado até fechar sozinha em 10 minutos)
        if (!busy || speakingNow || thinkingNow) return
        // chegou resposta do Jarvis do trabalho enquanto ela falava ou pensava: fala antes de ouvir (v93: menos com uma
        // pergunta do app esperando a resposta: aí ouve a resposta primeiro)
        if (externalReady()) { speakExternal(); return }
        // v100: "Ouvindo" com a bolinha (antes "🎤 Pode falar"); o "fechar" sozinho continua perguntando "fechar o quê?"
        show(
            if (pendingClose != null) "Fechar o quê?" else "Ouvindo",
            if (pendingClose != null) "Fale o resto, ou fique em silêncio para encerrar."
            else if (askingNow()) answerHint() else if (live) "Toque aqui para encerrar." else if (System.currentTimeMillis() < followUpUntil) "Pode responder." else "",
            OrbArt.Mode.LISTENING,
        )
        voice?.stop()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            show("Sem reconhecimento de voz", "Esta central não tem reconhecimento de voz.", OrbArt.Mode.IDLE)
            main.postDelayed(hide, 3000)
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        try {
            // v100: com o que você vai falando aparecendo na janelinha, como no vídeo
            rec.startListening(MainActivity.speechIntent(this).putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
            listeningNow = true
        } catch (e: Exception) {
            show("Microfone", "Não consegui ligar o microfone: ${e.message}", OrbArt.Mode.IDLE)
            main.postDelayed(hide, 3000)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            listeningNow = false
            if (!busy || speakingNow) return
            retries = 0
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (text.isNullOrBlank()) {
                Registro.i("janelinha", "reconhecimento de voz: voltou sem texto")
                keepListeningOrClose(SpeechRecognizer.ERROR_NO_MATCH)
                return
            }
            lastActivity = System.currentTimeMillis()
            // v92: o "fechar" que ficou esperando o resto ("fechar" + pausa + "portão" chega em duas vezes): junta
            val start = pendingClose?.takeIf { System.currentTimeMillis() < pendingCloseUntil }
            pendingClose = null
            if (start != null && isGoodbye(text)) {
                Registro.i("janelinha", "despedida: \"$start\" e depois \"$text\"")
                if (Brain.hasQuestion()) Brain.cancelPending("despedida")
                sayAndClose("Até mais.")
                return
            }
            val said = if (start != null) joinAfterClose(start, text) else text
            if (start != null) Registro.i("janelinha", "juntou \"$start\" com \"$text\": \"$said\"")
            // v85: com uma pergunta do app no ar, "pode fechar", "fecha" ou "deixa" são a resposta, não despedida
            val answersQuestion = askingNow() && Brain.repliesToQuestion(said)
            if (!answersQuestion && isGoodbye(said)) {
                // v92: "fechar" sozinho pode ser o começo de "fechar portão" (a pausa depois do verbo encerrou a vez, em
                // 14/12 19:45): ouve mais uma vez antes de se despedir; com silêncio, aí sim encerra
                if (start == null && bareClose(said)) {
                    pendingClose = said
                    pendingCloseUntil = System.currentTimeMillis() + CLOSE_WAIT_MS
                    Registro.i("janelinha", "ouviu só \"$said\": espera o resto (ex.: \"portão\") antes de encerrar")
                    show("Fechar o quê?", "Fale o resto, ou fique em silêncio para encerrar.")
                    main.postDelayed({ if (canListen()) listen() }, 150)
                    return
                }
                Registro.i("janelinha", "despedida: \"$said\"")
                if (Brain.hasQuestion()) Brain.cancelPending("despedida")
                sayAndClose("Até mais.")
                return
            }
            Bipe.heard(this@OverlayService)
            think(said)
        }

        override fun onError(error: Int) {
            listeningNow = false
            Registro.i("janelinha", "reconhecimento de voz: ${errorName(error)}")
            // cancelado para a voz falar (resposta do Jarvis do trabalho): não é erro
            if (!busy || speakingNow) return
            if (externalReady()) { speakExternal(); return }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> keepListeningOrClose(error)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                    // o reconhecedor ainda estava fechando a vez anterior: tenta de novo daqui a pouco
                    if (retries++ < 4) main.postDelayed({ if (canListen()) listen() }, 500) else keepListeningOrClose(error)
                }
                else -> {
                    show("Microfone", MainActivity.speechError(error).replace("Toque no microfone quando quiser falar.", "Chame de novo quando quiser."), OrbArt.Mode.IDLE)
                    main.postDelayed(hide, 2200)
                }
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() { lastActivity = System.currentTimeMillis() }
        // v100: a bolinha cresce com a sua voz
        override fun onRmsChanged(rmsdB: Float) { orb?.setLevel(rmsdB) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            // fica na tela o que já foi ouvido (as dicas de "toque para encerrar" saem)
            show("Entendendo...", body?.text?.toString().orEmpty().takeIf { it.startsWith("“") }.orEmpty(), OrbArt.Mode.THINKING)
        }
        // v100: o que você está falando aparece enquanto fala
        override fun onPartialResults(partialResults: Bundle?) {
            if (!listeningNow || !busy) return
            val heard = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (!heard.isNullOrBlank()) body?.let { it.text = "“$heard”"; it.visibility = android.view.View.VISIBLE }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    /**
     * Uma pergunta do app ainda espera resposta por voz (e ainda está no tempo de insistir)? v85: pela voz, não pelo
     * minuto do sinal de luz (depois de uma fala qualquer a pergunta é gasta e um "sim" já não faz nada).
     */
    private fun askingNow(): Boolean = System.currentTimeMillis() < questionUntil && Brain.voicePending()

    /**
     * v93: há fala na fila para falar agora? Com uma pergunta do app esperando a resposta, os avisos (e as respostas do
     * Jarvis do trabalho) esperam por ela; outra pergunta na fila vai do jeito de antes.
     */
    private fun externalReady(): Boolean = external.isNotEmpty() && !(askingNow() && external.none { it.question })

    /** Pode começar a ouvir agora (nada falando, pensando ou já ouvindo)? Para as tentativas marcadas para depois. */
    private fun canListen(): Boolean = busy && !speakingNow && !thinkingNow && !listeningNow

    private fun answerHint(): String =
        if (Config(this).gateFlashYes) "Diga sim ou não, ou dê um sinal de luz alta para sim." else "Diga sim ou não."

    /**
     * Ninguém falou (ou não deu para entender): numa pergunta do app, continua ouvindo por até 30 s (na ré o
     * sensor de estacionamento apita alto: registro de 11/12, 21:31, a janelinha fechou na primeira falha);
     * no modo live, até dar o tempo de silêncio; senão fecha. A tela diz qual dos dois foi (v70).
     */
    private fun keepListeningOrClose(error: Int = SpeechRecognizer.ERROR_NO_MATCH) {
        // v92: "fechar" e depois silêncio: era despedida mesmo
        pendingClose?.let { start ->
            pendingClose = null
            Registro.i("janelinha", "despedida: \"$start\" e depois silêncio")
            if (Brain.hasQuestion()) Brain.cancelPending("despedida")
            sayAndClose("Até mais.")
            return
        }
        val limit = Config(this).liveSilenceSeconds * 1000L
        if (askingNow()) {
            show(if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "Não ouvi nada" else "Não entendi", answerHint())
            main.postDelayed({ if (canListen()) listen() }, 400)
        } else if (external.isNotEmpty()) {
            // v93: o tempo da pergunta acabou sem resposta: fala os avisos que esperaram por ela antes de fechar
            speakExternal()
        } else if (live && System.currentTimeMillis() - lastActivity < limit) {
            main.postDelayed({ if (canListen()) listen() }, 250)
        } else if (System.currentTimeMillis() < followUpUntil) {
            // v80: o Jarvis perguntou algo (ex.: qual dos lugares): continua ouvindo a resposta por até 20 s
            show(if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "Não ouvi nada" else "Não entendi", "Pode responder, ou toque para encerrar.")
            main.postDelayed({ if (canListen()) listen() }, 400)
        } else {
            show("Até mais", "", OrbArt.Mode.IDLE)
            main.postDelayed(hide, 700)
        }
    }


    /**
     * A frase inteira é uma despedida? ("fecha o portão" não é; "fecha" sozinho, "valeu Jarvis" e "tchau" são.) v85: "fecha a
     * janela" é a janela do carro (vai para o Claude); a desta tela é "a janelinha".
     */
    private fun isGoodbye(text: String): Boolean = goodbye(text)

    // ---------- pensar e falar (em fluxo) ----------

    private fun think(text: String) {
        val myTurn = ++turn
        thinkingNow = true
        show("Pensando...", "Você: $text", OrbArt.Mode.THINKING)
        lastSpoken = ""
        closeAfterSpeech = false
        followUp = false
        followUpUntil = 0L
        var stream: Voice.SpeechStream? = null
        val shown = StringBuilder()
        val feeder = SentenceFeeder { sentence ->
            if (turn != myTurn || !busy) return@SentenceFeeder
            if (stream == null) {
                stream = voice?.stream(UTT, flush = true)
                if (stream != null) startSpeaking()
            }
            lastSpoken += " $sentence"
            stream?.add(sentence)
        }
        io.execute {
            Brain.overlayMode = true
            val answer = try {
                Brain.answer(text, stop = { turn != myTurn || !busy }) { delta ->
                    main.post {
                        if (turn != myTurn || !busy) return@post
                        feeder.add(delta)
                        shown.append(delta)
                        show("Jarvis", SentenceFeeder.forScreen(shown.toString()))
                    }
                }
            } catch (e: Throwable) {
                Brain.Answer("Erro: ${e.message}", false)
            }
            main.post {
                if (turn == myTurn) thinkingNow = false
                if (turn != myTurn || !busy) return@post
                lastActivity = System.currentTimeMillis()
                // v80: terminou com pergunta ("Qual você quer?"): ouve a resposta, mesmo sem o modo live
                followUp = Brain.asksBack(answer.text)
                closeAfterSpeech = !followUp && (answer.leftApp || !live)
                show("Jarvis", answer.screen)
                feeder.finish()
                val st = stream
                if (st != null) {
                    st.end()
                } else {
                    // nada veio em fluxo (ex.: pedido ao Jarvis pelo WhatsApp): fala a resposta inteira
                    lastSpoken = answer.text
                    val spoke = voice?.speak(answer.text, UTT, flush = true) == true
                    if (spoke) startSpeaking()
                    else main.postDelayed({ onSpeechDone() }, (2500 + answer.text.length * 50L).coerceAtMost(12_000))
                }
            }
        }
    }

    /** A voz começou: no modo live, liga o filtro de voz para você poder interromper falando. */
    private fun startSpeaking() {
        speakingNow = true
        orb?.mode = OrbArt.Mode.SPEAKING
        if (title?.text?.toString() == "Jarvis") title?.text = "Falando"
        val cfg = Config(this)
        if (live && cfg.bargeIn) {
            gate?.start(echoGuard = true) {
                main.post { if (speakingNow && busy) interruptAndListen() }
            }
        }
    }

    private fun onSpeechDone() {
        speakingNow = false
        gate?.stop()
        if (!busy) return
        orb?.mode = OrbArt.Mode.IDLE
        lastActivity = System.currentTimeMillis()
        // v93: logo depois de falar uma pergunta do app, ouve a resposta antes dos avisos que chegaram no meio
        if (externalReady()) { speakExternal(); return }
        if (followUp) {
            followUp = false
            followUpUntil = System.currentTimeMillis() + FOLLOW_UP_MS
        }
        // v85: uma pergunta do app que chegou no meio (ex.: o portão na chegada) é ouvida, mesmo numa vez que ia fechar
        if (closeAfterSpeech && !askingNow()) main.postDelayed(hide, 1200)
        else main.postDelayed({ if (canListen()) listen() }, 150)
    }

    /** Você falou por cima (ou deu dois toques): a voz para, a resposta em andamento é cancelada, e ela ouve. */
    private fun interruptAndListen() {
        Registro.i("janelinha", "interrompida para ouvir de novo")
        speakingNow = false
        thinkingNow = false
        turn++
        gate?.stop()
        voice?.stop()
        Brain.claude?.cancel()
        lastActivity = System.currentTimeMillis()
        listen()
    }

    /** Fala que chegou com a janelinha aberta: se ela está ouvindo, para de ouvir e fala. */
    private fun sayExternal(head: String, line: String, isQuestion: Boolean = false) {
        if (!busy) return
        external.addLast(Ext(head, line, isQuestion))
        // pensando ou falando: fala quando a vez atual terminar
        if (speakingNow || thinkingNow) return
        // v93: ouvindo a resposta de uma pergunta do app, o aviso espera a resposta ou o fim do tempo dela. Em 15/12 o bom
        // dia cortou o "quer que eu feche o portão?" e só deu para responder com o sinal de luz alta.
        if (!isQuestion && askingNow()) {
            Registro.i("janelinha", "fala de \"$head\" esperando a resposta da pergunta (sem cortar quem responde)")
            main.removeCallbacks(hide)
            main.postDelayed(hide, 10 * 60_000L)
            return
        }
        if (listeningNow) {
            listeningNow = false
            try { recognizer?.cancel() } catch (e: Exception) { }
        }
        // se ela ia se fechar (ex.: acabou de mandar o recado), espera esta mensagem
        main.removeCallbacks(hide)
        main.postDelayed(hide, 10 * 60_000L)
        speakExternal()
    }

    private fun speakExternal() {
        val item = external.removeFirstOrNull() ?: return
        val line = item.line
        show(item.head, line.removePrefix(JarvisListener.SPOKEN_PREFIX), OrbArt.Mode.SPEAKING)
        lastActivity = System.currentTimeMillis()
        if (item.question) {
            // v85: o tempo de insistir conta de quando a pergunta é falada (antes, de quando chegou: uma resposta longa
            // na frente gastava quase todo o tempo), e depois dela a janelinha ouve, mesmo numa vez que ia fechar
            questionUntil = System.currentTimeMillis() + QUESTION_MS
            closeAfterSpeech = false
        }
        if (voice?.speak(line, UTT, flush = true) == true) speakingNow = true
        else main.postDelayed({ onSpeechDone() }, (2000 + line.length * 50L).coerceAtMost(12_000))
    }

    /** Para o que estiver fazendo (ouvindo, falando a pergunta), fala [text] e fecha. */
    private fun sayResult(text: String) {
        questionUntil = 0L
        turn++
        thinkingNow = false
        // v85: as perguntas na fila já não valem; uma resposta do Jarvis do trabalho que já chegou é falada depois do resultado
        external.removeAll { it.question }
        if (listeningNow) {
            listeningNow = false
            try { recognizer?.cancel() } catch (e: Exception) { }
        }
        gate?.stop()
        main.removeCallbacks(hide)
        main.postDelayed(hide, 60_000L)
        sayAndClose(text)
    }

    private fun sayAndClose(text: String) {
        show("Jarvis", text, OrbArt.Mode.SPEAKING)
        closeAfterSpeech = true
        val spoke = voice?.speak(text, UTT, flush = true) == true
        // v85: marcada como falando (antes não era: um erro atrasado do reconhecedor cortava o resultado e voltava a ouvir)
        if (spoke) speakingNow = true
        else main.postDelayed(hide, 900)
    }

    // ---------- música ----------

    /**
     * Música enquanto a janelinha está aberta (ouvindo, pensando e falando), conforme Configurações >
     * Voz: com "baixar" (o padrão) ela fica baixinha, como quando o Waze fala; com "pausar", para e volta
     * quando a janelinha some. Até a 49 a janelinha sempre pausava, mesmo com "baixar" marcado; da 50 à 53,
     * com "baixar", a música continuava alta enquanto ouvia (a BYD só abaixa com som de navegação tocando:
     * agora toca um som de navegação mudo, veja [MusicDip]).
     */
    private fun holdAudio() {
        if (focus != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val snd = LocalTts.sound(this)
            val duck = snd.focusGain == android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            val req = android.media.AudioFocusRequest.Builder(snd.focusGain)
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(snd.usage)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                // se outro app (por exemplo o reconhecimento de voz) tomar o som, fica no registro
                .setOnAudioFocusChangeListener { change -> Registro.i("janelinha", "som: a vez mudou ($change)") }
                .build()
            val r = am.requestAudioFocus(req)
            focus = req
            // com "baixar", a central só abaixa a música enquanto um som de navegação toca de verdade
            val dip = when {
                !duck -> null
                snd.usage == android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> MusicDip.start("janelinha")
                else -> "a voz não sai como navegação (Configurações > Voz), então a central não abaixa a música enquanto ouve"
            }
            Registro.i(
                "janelinha",
                "música ${if (duck) "abaixada" else "pausada"} enquanto a janelinha está aberta; foco " +
                    (if (r == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "concedido" else "negado ($r)") +
                    (dip?.let { "; $it" } ?: ""),
            )
        } catch (e: Throwable) { }
    }

    private fun releaseAudio() {
        if (MusicDip.stop("janelinha")) Registro.i("janelinha", "som de navegação mudo parado: a música volta")
        val f = focus ?: return
        focus = null
        try { (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager).abandonAudioFocusRequest(f) } catch (e: Throwable) { }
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
            maxLines = 8
            setLineSpacing(0f, 1.15f)
        }
        val box = buildCard(this, t, b).also { orb = it.second }.first
        box.setOnClickListener { finish() }   // tocar na janelinha encerra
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
            // v106: de ré, a janelinha some (continua falando e ouvindo) e a câmera de ré fica livre
            cardShowing = true
            parte("janelinha: leitura do carro") { CarLive.poke(this) }
            main.removeCallbacks(reverseWatch)
            main.post(reverseWatch)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** v106: confere a marcha a cada 300 ms com a janelinha aberta: de ré ela fica invisível; fora da ré, volta. */
    private val reverseWatch = object : Runnable {
        override fun run() {
            val c = card ?: return
            val r = CarNow.reversing()
            val want = if (r) android.view.View.INVISIBLE else android.view.View.VISIBLE
            if (c.visibility != want) {
                c.visibility = want
                if (r) Registro.i("janelinha", "de ré: a janelinha some da tela (a câmera de ré fica livre) e volta ao sair da ré")
            }
            main.postDelayed(this, 300L)
        }
    }

    /**
     * O título e o texto da janelinha. [mode] (v100) = o jeito da bolinha (null = continua como está). Com a bolinha
     * falando, o título "Jarvis" vira "Falando", como no vídeo; quem fala de fora (o Jarvis do trabalho) fica com o nome.
     */
    private fun show(head: String, text: String, mode: OrbArt.Mode? = null) {
        if (mode != null) orb?.mode = mode
        val m = mode ?: orb?.mode
        title?.text = if (head == "Jarvis" && m == OrbArt.Mode.SPEAKING) "Falando" else head
        title?.setTextColor(titleColor(m))
        body?.text = text
        body?.visibility = if (text.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun removeCard() {
        main.removeCallbacks(reverseWatch)
        cardShowing = false
        val c = card ?: return
        try { wm?.removeView(c) } catch (e: Exception) { }
        card = null; title = null; body = null; orb = null
    }

    private fun notification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Voz do Jarvis", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("Jarvis")
            .setContentText("Conversando")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        /** true enquanto a janelinha de voz está aberta. */
        @Volatile var running = false
        @Volatile private var instance: OverlayService? = null

        /** v106: a janelinha de voz está na tela (o painel lê a marcha rápido para ela sumir na ré). */
        @Volatile var cardShowing = false
            private set
        private const val CHANNEL = "voz"
        private const val NOTIFICATION_ID = 41
        private const val UTT = "janelinha"
        private const val EXTRA_ASK = "pergunta"
        private const val EXTRA_SAY = "dizer"
        /** Quanto tempo ela insiste em ouvir a resposta de uma pergunta do app. */
        private const val QUESTION_MS = 30_000L
        /** Depois de uma resposta que termina com pergunta, quanto tempo a janelinha insiste em ouvir (v80). */
        private const val FOLLOW_UP_MS = 20_000L

        private val GOODBYE = Regex(
            "^(?:(?:ok|tá|ta|beleza|certo)\\s+)?(?:tchau(?:\\s+tchau)?|at[eé]\\s+(?:mais|logo)|valeu|" +
                "(?:muito\\s+)?obrigad[oa]|brigad[oa]|pode\\s+fechar|fecha(?:r)?(?:\\s+a\\s+janelinha)?|" +
                "encerra(?:r)?(?:\\s+a\\s+conversa)?|s[oó]\\s+isso|[eé]\\s+s[oó]\\s+isso|por\\s+enquanto\\s+[eé]\\s+s[oó]|" +
                "nada(?:\\s+n[aã]o)?|deixa(?:\\s+pra\\s+l[aá])?|cancela(?:r)?|para|pare|chega)$"
        )

        /** v100: o tamanho da bolinha na janelinha. */
        const val ORB_DP = 104

        /**
         * v100: a janelinha montada: a bolinha à esquerda, o título e o texto à direita (separada para o teste da tela).
         * Devolve a caixa e a bolinha.
         */
        internal fun buildCard(ctx: Context, t: TextView, b: TextView): Pair<LinearLayout, JarvisOrbView> {
            fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()
            val orb = JarvisOrbView(ctx)
            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(t)
                addView(b)
            }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(24), dp(12))
                background = GradientDrawable().apply {
                    setColor(0xF00D1620.toInt())
                    cornerRadius = dp(22).toFloat()
                    setStroke(dp(2), 0xFF29B6F6.toInt())
                }
                addView(orb, LinearLayout.LayoutParams(dp(ORB_DP), dp(ORB_DP)))
                addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            }
            return box to orb
        }

        /** v100: a cor do título pelo jeito da bolinha: ciano ouvindo, um ciano apagado pensando, branco falando. */
        internal fun titleColor(m: OrbArt.Mode?): Int = when (m) {
            OrbArt.Mode.LISTENING -> 0xFF3ED6EA.toInt()
            OrbArt.Mode.THINKING -> 0xFF8FCFE0.toInt()
            else -> 0xFFFFFFFF.toInt()
        }

        /** v92: o verbo sozinho, que pode ser o começo de "fechar portão" (ou só a despedida). */
        private val BARE_CLOSE = Regex("^(?:fecha|fechar)$")

        /** v92: quanto tempo o "fechar" sozinho espera o resto da frase. */
        private const val CLOSE_WAIT_MS = 8_000L

        /** A frase sem pontuação, sem o "Jarvis" e com um espaço só entre as palavras, em minúsculas. */
        internal fun normalized(text: String): String = text.lowercase()
            .replace(Regex("[.,!?;:]"), " ")
            .replace(Regex("\\bj[aá]rvis\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        /** A frase inteira é uma despedida? */
        internal fun goodbye(text: String): Boolean = GOODBYE.matches(normalized(text))

        /** v92: a frase é só "fechar" ou "fecha" (talvez o começo de "fechar portão")? */
        internal fun bareClose(text: String): Boolean = BARE_CLOSE.matches(normalized(text))

        /** v92: o "fechar" que esperou e o resto que veio depois, numa frase só ("fechar" + "portão" = "fechar portão"). */
        internal fun joinAfterClose(start: String, rest: String): String = "${start.trim().trimEnd('.', ',', '!')} ${rest.trim()}"

        /** O erro do reconhecimento de voz em palavras, para o registro ("ninguém falou" é diferente de "não entendeu"). */
        fun errorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH -> "não entendeu (falaram, mas sem correspondência)"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ninguém falou (tempo esgotado)"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "sem internet para reconhecer a voz (código $code)"
            SpeechRecognizer.ERROR_AUDIO -> "erro no microfone"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "reconhecedor ocupado"
            SpeechRecognizer.ERROR_CLIENT -> "cancelado (cliente)"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "sem permissão de microfone"
            SpeechRecognizer.ERROR_SERVER -> "erro no servidor de reconhecimento"
            else -> "erro $code"
        }

        /**
         * Um aviso do próprio app (tanque, pneu): com uma conversa aberta, entra na vez certa sem cortar ninguém;
         * senão a janelinha aparece, fala e fecha.
         */
        fun notice(ctx: Context, text: String) {
            val s = instance
            if (s != null && s.busy) {
                s.main.post { s.sayExternal("Jarvis", text) }
                return
            }
            say(ctx, text)
        }

        /**
         * Entrega uma resposta do Jarvis do trabalho para a janelinha falar, se ela estiver numa conversa.
         * Devolve false se não houver conversa aberta (aí quem fala é quem chamou). Chame na thread da tela.
         */
        fun deliverExternal(line: String): Boolean {
            val s = instance ?: return false
            if (!s.busy) return false
            s.main.post { s.sayExternal("Jarvis do trabalho", line) }
            return true
        }

        /**
         * O app pergunta algo por conta própria (ex.: chegando em casa): a janelinha aparece, fala a
         * pergunta e já ouve a resposta. Com uma conversa aberta, a pergunta entra na vez certa.
         */
        fun ask(ctx: Context, question: String) {
            val s = instance
            if (s != null && s.busy) {
                s.main.post { s.sayExternal("Jarvis", question, isQuestion = true) }
                return
            }
            val intent = Intent(ctx, OverlayService::class.java).putExtra(EXTRA_ASK, question)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
            } catch (e: Exception) {
                Registro.w("janelinha", "não abriu para perguntar: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        /**
         * Fala um resultado e fecha (ex.: "Abrindo o portão." depois do sinal de luz alta). Com a janelinha
         * aberta, ela para de ouvir ou de falar a pergunta e diz o resultado. Chame na thread da tela.
         */
        fun say(ctx: Context, text: String) {
            val s = instance
            if (s != null && s.busy) {
                s.main.post { s.sayResult(text) }
                return
            }
            val intent = Intent(ctx, OverlayService::class.java).putExtra(EXTRA_SAY, text)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
            } catch (e: Exception) {
                Registro.w("janelinha", "não abriu para dizer o resultado: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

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
                            .putExtra(MainActivity.EXTRA_LISTEN, true).putExtra(MainActivity.EXTRA_LISTEN_TOKEN, MainActivity.LISTEN_TOKEN)
                    )
                } catch (e2: Exception) { }
            }
        }
    }
}

/**
 * Recebe o texto da resposta aos pedaços e entrega frases completas para a voz.
 * Tira o rótulo "FALA:" e não fala nada a partir de "TELA:" (essa parte é só para ler na tela).
 */
class SentenceFeeder(private val emit: (String) -> Unit) {
    private val all = StringBuilder()
    private var done = 0          // até onde (no texto falável) já foi entregue
    private var stopped = false

    fun add(delta: String) {
        if (stopped) return
        all.append(delta)
        val speech = speakable(all.toString())
        // só entrega até o último fim de frase seguido de espaço ou quebra de linha
        val m = Regex("[.!?…:;](?=\\s)|\\n").findAll(speech).lastOrNull() ?: return
        val end = m.range.last + 1
        if (end > done) {
            val piece = clean(speech.substring(done, end))
            done = end
            if (piece.isNotBlank()) emit(piece)
        }
    }

    fun finish() {
        if (stopped) return
        stopped = true
        val speech = speakable(all.toString())
        if (speech.length > done) {
            val piece = clean(speech.substring(done))
            if (piece.isNotBlank()) emit(piece)
        }
    }

    private fun speakable(raw: String): String {
        var t = raw
        val lead = t.trimStart()
        if (lead.length < 5 && "FALA:".startsWith(lead.uppercase())) return ""
        if (lead.uppercase().startsWith("FALA:")) t = lead.substring(5)
        val tela = Regex("(?i)\\bTELA:").find(t)
        if (tela != null) t = t.substring(0, tela.range.first)
        return t
    }

    private fun clean(s: String): String = s
        .replace(ClaudeClient.SEARCH_MARK, "")
        .replace(Regex("\\[ações executadas:[^\\]]*\\]"), "")
        .replace(Regex("[*_#`]"), "")
        .trim()

    companion object {
        /** Texto para mostrar na janelinha enquanto chega: sem os rótulos e com a lista em linhas. */
        fun forScreen(raw: String): String = raw
            .replace(Regex("(?i)^\\s*FALA:\\s*"), "")
            .replace(Regex("(?i)\\s*TELA:\\s*"), "\n")
            .replace(ClaudeClient.SEARCH_MARK, "")
            .trim()
    }
}
