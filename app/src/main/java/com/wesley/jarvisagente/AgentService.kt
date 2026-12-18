package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Coração do app: serviço de acessibilidade que mostra a bolha e mantém a conversa contínua.
 * Toque na bolha = liga/desliga a escuta. Cada frase vira um comando: primeiro tenta resolver
 * no aparelho; se não der, o Claude vê a tela e age.
 */
class AgentService : AccessibilityService(), ClaudeAgent.Ui, VoiceSession.Callbacks {

    private lateinit var prefs: Prefs
    private lateinit var overlay: Overlay
    private lateinit var speaker: Speaker
    private lateinit var reader: ScreenReader
    private lateinit var actions: Actions
    private lateinit var router: LocalRouter
    private lateinit var agent: ClaudeAgent
    private lateinit var voice: VoiceSession

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Future<*>? = null
    @Volatile private var busy = false
    @Volatile private var pendingAnswer: CountDownLatch? = null
    @Volatile private var answerText: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        JLog.init(this)
        JLog.i("SERVICO", "Agente ativado")
        instance = this
        prefs = Prefs(this)
        speaker = Speaker(this)
        reader = ScreenReader(this)
        actions = Actions(this)
        router = LocalRouter(actions)
        agent = ClaudeAgent(prefs, reader, actions, this)
        voice = VoiceSession(this, this)
        overlay = Overlay(this, onTap = { onBubbleTap() }, onLongPress = { stopSession("Escuta desligada.") })
        overlay.show()
        overlay.status("Jarvis pronto. Toque na bolha para conversar.", 3500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        try { agent.cancelled.set(true) } catch (_: Exception) {}
        try { voice.stop() } catch (_: Exception) {}
        MicService.stop(this)
        try { overlay.hide() } catch (_: Exception) {}
        try { speaker.shutdown() } catch (_: Exception) {}
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------- sessão de voz ----------

    private fun onBubbleTap() {
        if (voice.active) { stopSession("Escuta desligada."); return }
        speaker.stop()
        overlay.status("Ligando o microfone…")
        if (MicService.running) { onMicReady(); return }
        try {
            startActivity(Intent(this, SessionStarterActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (e: Exception) {
            onMicFailed(e.javaClass.simpleName)
        }
    }

    /** Chamado pelo MicService quando o microfone foi liberado. */
    fun onMicReady() = main.post {
        voice.start()
        refreshBubble()
        overlay.status("Ouvindo… pode falar.", 2500)
    }

    fun onMicFailed(reason: String) = main.post {
        JLog.e("VOZ", "Microfone não liberado: $reason")
        overlay.setState("idle")
        overlay.status("Não consegui ligar o microfone ($reason). Confira a permissão no app.", 6000)
    }

    fun stopSession(msg: String) = main.post {
        agent.cancelled.set(true)
        current?.cancel(true)
        speaker.stop()
        voice.stop()
        MicService.stop(this)
        pendingAnswer?.countDown()
        overlay.clearHighlight()
        busy = false
        overlay.setState("idle")
        overlay.status(msg, 2500)
    }

    private fun refreshBubble() {
        overlay.setState(when {
            busy -> "working"
            voice.active -> "listening"
            else -> "idle"
        })
    }

    // VoiceSession.Callbacks (thread principal)

    override fun onPartial(text: String) { overlay.status("🎤 $text") }

    override fun onFinal(text: String) {
        // Resposta a uma pergunta do agente (ex.: confirmação)?
        pendingAnswer?.let { latch ->
            answerText = text
            latch.countDown()
            return
        }
        if (LocalRouter.isStop(text)) {
            if (busy) { agent.cancelled.set(true); current?.cancel(true); speaker.stop(); overlay.status("Parei.", 2000); busy = false; refreshBubble() }
            else stopSession("Escuta desligada.")
            return
        }
        if (LocalRouter.isEndSession(text)) { stopSession("Até mais."); return }
        runCommand(text)
    }

    override fun onIdleTimeout() { stopSession("Desliguei a escuta por inatividade.") }

    override fun onFatal(message: String) {
        JLog.e("VOZ", "Escuta parou: $message")
        voice.stop(); MicService.stop(this)
        overlay.setState("idle")
        overlay.status(message, 7000)
    }

    // ---------- execução ----------

    /** Também é chamado pela tela principal (botão "Executar"). */
    fun runCommand(text: String) {
        JLog.i("COMANDO", "Ouvido: \"$text\"")
        current?.cancel(true)
        agent.cancelled.set(true)
        overlay.status("“$text”")
        current = worker.submit {
            busy = true
            main.post { refreshBubble() }
            try {
                Thread.sleep(80)
                val local = try { router.handle(text) } catch (_: Exception) { null }
                if (local != null) JLog.i("LOCAL", "Resolvido no aparelho: ${local.first}")
                val (answer, speak) = local ?: agent.run(text)
                if (answer.isNotBlank()) {
                    overlay.status(answer, if (speak) 9000 else 3500)
                    if (speak && prefs.speak) speakBlocking(answer)
                } else overlay.hideStatus()
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                JLog.e("COMANDO", "Erro ao executar \"$text\"", e)
                overlay.status("Erro: ${e.message}", 6000)
            } finally {
                busy = false
                voice.touch()
                main.post { refreshBubble() }
            }
        }
    }

    /** Fala sem o microfone ouvir a própria voz. Só fora da thread principal. */
    private fun speakBlocking(text: String) {
        val wasListening = voice.active
        if (wasListening) { voice.pause(); Thread.sleep(180) }
        speaker.say(text, wait = true)
        if (wasListening) Thread.sleep(250)
        if (wasListening) voice.resume()
    }

    // ---------- ClaudeAgent.Ui ----------

    override fun status(text: String) { overlay.status(text) }

    override fun say(text: String, wait: Boolean) {
        overlay.status(text)
        if (prefs.speak) speakBlocking(text)
    }

    override fun highlight(r: Rect, label: String?) { overlay.highlight(r, label) }
    override fun clearHighlight() { overlay.clearHighlight() }
    override fun tapPulse(x: Float, y: Float) { overlay.tapPulse(x, y) }

    override fun ask(question: String): String? {
        overlay.status(question)
        if (voice.active) {
            val latch = CountDownLatch(1)
            answerText = null
            pendingAnswer = latch
            speakBlocking(question)
            latch.await(30, TimeUnit.SECONDS)
            pendingAnswer = null
            return answerText
        }
        // Sem escuta contínua: abre a janela de escuta só para a resposta.
        speaker.say(question, wait = true)
        val latch = CountDownLatch(1)
        var answer: String? = null
        main.post {
            ListenActivity.listen(this, question) { t -> answer = t; latch.countDown() }
        }
        latch.await(60, TimeUnit.SECONDS)
        Thread.sleep(250)
        return answer
    }

    companion object {
        @Volatile var instance: AgentService? = null
            private set
    }
}
