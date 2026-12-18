package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Coração do app: serviço de acessibilidade que mostra a bolha,
 * ouve o comando, tenta resolver localmente e, se precisar, chama o Claude.
 */
class AgentService : AccessibilityService(), ClaudeAgent.Ui {

    private lateinit var prefs: Prefs
    private lateinit var overlay: Overlay
    private lateinit var speaker: Speaker
    private lateinit var reader: ScreenReader
    private lateinit var actions: Actions
    private lateinit var router: LocalRouter
    private lateinit var agent: ClaudeAgent

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Future<*>? = null
    @Volatile private var busy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        prefs = Prefs(this)
        speaker = Speaker(this)
        reader = ScreenReader(this)
        actions = Actions(this)
        router = LocalRouter(actions)
        agent = ClaudeAgent(prefs, reader, actions, this)
        overlay = Overlay(this, onTap = { onBubbleTap() }, onLongPress = { stopAll("Parado.") })
        overlay.show()
        overlay.status("Jarvis pronto. Toque na bolha e fale.", 3500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        try { agent.cancelled.set(true) } catch (_: Exception) {}
        try { overlay.hide() } catch (_: Exception) {}
        try { speaker.shutdown() } catch (_: Exception) {}
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------- fluxo ----------

    private fun onBubbleTap() {
        if (busy) { stopAll("Parei. Pode falar."); }
        speaker.stop()
        overlay.setState("listening")
        ListenActivity.listen(this, null) { text ->
            overlay.setState("idle")
            if (!text.isNullOrBlank()) runCommand(text)
        }
    }

    /** Também pode ser chamado pela tela principal (botão "testar"). */
    fun runCommand(text: String) {
        if (LocalRouter.isStop(text)) { stopAll("Parado."); return }
        current?.cancel(true)
        agent.cancelled.set(true)
        current = worker.submit {
            busy = true
            overlay.setState("working")
            overlay.status("“$text”")
            try {
                // Espera a tela de escuta sumir antes de ler a tela.
                Thread.sleep(350)
                val local = try { router.handle(text) } catch (_: Exception) { null }
                val answer = if (local != null) {
                    local
                } else {
                    agent.run(text)
                }
                if (answer.isNotBlank()) {
                    overlay.status(answer, 6000)
                    if (prefs.speak) speaker.say(answer)
                } else overlay.hideStatus()
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                overlay.status("Erro: ${e.message}", 6000)
            } finally {
                busy = false
                overlay.setState("idle")
            }
        }
    }

    private fun stopAll(msg: String) {
        agent.cancelled.set(true)
        current?.cancel(true)
        speaker.stop()
        overlay.clearHighlight()
        overlay.setState("idle")
        overlay.status(msg, 2500)
        busy = false
    }

    // ---------- ClaudeAgent.Ui ----------

    override fun status(text: String) { overlay.status(text) }

    override fun say(text: String, wait: Boolean) {
        overlay.status(text)
        if (prefs.speak) speaker.say(text, wait)
    }

    override fun highlight(r: Rect, label: String?) = overlay.highlight(r, label).let { }
    override fun clearHighlight() = overlay.clearHighlight().let { }
    override fun tapPulse(x: Float, y: Float) = overlay.tapPulse(x, y).let { }

    override fun ask(question: String): String? {
        overlay.status(question)
        speaker.say(question, wait = true)
        val latch = CountDownLatch(1)
        var answer: String? = null
        main.post {
            overlay.setState("listening")
            ListenActivity.listen(this, question) { t ->
                answer = t
                latch.countDown()
            }
        }
        latch.await(60, TimeUnit.SECONDS)
        overlay.setState("working")
        Thread.sleep(300)
        return answer
    }

    companion object {
        @Volatile var instance: AgentService? = null
            private set
    }
}
