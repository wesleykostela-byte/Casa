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
class AgentService : AccessibilityService(), ClaudeAgent.Ui, VoiceSession.Callbacks, GeminiLive.Callbacks {

    private lateinit var prefs: Prefs
    private lateinit var overlay: Overlay
    private lateinit var speaker: Speaker
    private lateinit var reader: ScreenReader
    private lateinit var actions: Actions
    private lateinit var router: LocalRouter
    private lateinit var agent: ClaudeAgent
    private lateinit var voice: VoiceSession
    private lateinit var live: GeminiLive

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Future<*>? = null
    @Volatile private var busy = false
    @Volatile private var pendingAnswer: CountDownLatch? = null
    @Volatile private var answerText: String? = null
    @Volatile private var lastCommand: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        JLog.init(this)
        JLog.i("SERVICO", "Agente ativado")
        instance = this
        prefs = Prefs(this)
        speaker = Speaker(this)
        reader = ScreenReader(this)
        actions = Actions(this)
        router = LocalRouter(this, actions, prefs, this) { overlay.hideStatus(); overlay.clearHighlight() }
        agent = ClaudeAgent(prefs, reader, actions, this)
        agent.quick = { router.handle(it, fromAgent = true) }
        voice = VoiceSession(this, this)
        live = GeminiLive(this, prefs, this)
        overlay = Overlay(this, onTap = { onBubbleTap() }, onLongPress = { openTextInput() })
        overlay.show()
        overlay.status("Jarvis pronto. Toque na bolha para conversar.", 3500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        try { agent.cancel() } catch (_: Exception) {}
        try { voice.stop() } catch (_: Exception) {}
        try { live.stop() } catch (_: Exception) {}
        MicService.stop(this)
        try { overlay.hide() } catch (_: Exception) {}
        try { speaker.shutdown() } catch (_: Exception) {}
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------- sessão de voz ----------

    private fun onBubbleTap() {
        if (voice.active || live.isActive) { stopSession("Escuta desligada."); return }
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

    /** Toque longo na bolha: caixa para digitar um comando (sem desligar a escuta). */
    private fun openTextInput() = main.post {
        ListenActivity.listen(this, "Digite um comando", textOnly = true) { t ->
            if (!t.isNullOrBlank()) runCommand(t, typed = true)
        }
    }

    /** Atalho do sistema (tecla lateral / assistente padrão): liga ou desliga a escuta. */
    fun toggleFromAssist() = main.post { onBubbleTap() }

    /** "de novo" → repete o último comando. Guarda o comando atual (menos respostas sim/não). */
    private fun resolveAgain(text: String): String? {
        if (LocalRouter.isAgain(text)) return lastCommand
        if (CommandParser.answer(text) == null) lastCommand = text
        return text
    }

    /** Chamado pelo MicService quando o microfone foi liberado. */
    private val realtime: Boolean get() = prefs.voiceMode == "gemini" && prefs.geminiKey.isNotBlank()

    fun onMicReady() = main.post {
        if (realtime) {
            JLog.i("VOZ", "Modo voz em tempo real (Gemini Live)")
            live.start()
            overlay.status("Conectando a voz em tempo real…", 4000)
        } else {
            voice.start()
            overlay.status("Ouvindo… pode falar.", 2500)
        }
        refreshBubble()
    }

    fun onMicFailed(reason: String) = main.post {
        JLog.e("VOZ", "Microfone não liberado: $reason")
        overlay.setState("idle")
        overlay.status("Não consegui ligar o microfone ($reason). Confira a permissão no app.", 6000)
    }

    fun stopSession(msg: String) = main.post {
        agent.cancel()
        current?.cancel(true)
        speaker.stop()
        voice.stop()
        live.stop(msg)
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
            voice.active || live.isActive -> "listening"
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
            router.clearPending()
            if (busy) { agent.cancel(); current?.cancel(true); speaker.stop(); overlay.status("Parei.", 2000); busy = false; refreshBubble() }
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
    fun runCommand(heard: String, typed: Boolean = false) {
        JLog.i("COMANDO", (if (typed) "Digitado" else "Ouvido") + ": \"$heard\"")
        val text = resolveAgain(heard) ?: run { overlay.status("Não tenho comando para repetir.", 2500); return }
        if (text != heard) JLog.i("COMANDO", "Repetindo: \"$text\"")
        current?.cancel(true)
        agent.cancel()
        overlay.status("“$text”")
        current = worker.submit {
            busy = true
            main.post { refreshBubble() }
            try {
                Thread.sleep(if (typed) 300 else 80)
                val local = try { router.handle(text) } catch (e: Exception) { JLog.e("LOCAL", "Falha no comando local", e); null }
                if (local != null) agent.remember(text, local.first.ifBlank { "feito" })
                val (answer, speak) = local ?: agent.run(text)
                if (answer.isNotBlank()) {
                    overlay.status(answer, if (speak) 9000 else 3500)
                    if (speak && prefs.speak && !live.isActive) speakBlocking(answer)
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
        if (prefs.speak && !live.isActive) speakBlocking(text)
    }

    override fun highlight(r: Rect, label: String?) { overlay.highlight(r, label) }
    override fun clearHighlight() { overlay.clearHighlight() }
    override fun tapPulse(x: Float, y: Float) { overlay.tapPulse(x, y) }

    override fun ask(question: String): String? {
        overlay.status(question)
        // Na voz em tempo real, quem pergunta é o Gemini: devolve a pergunta para ele.
        if (live.isActive) throw ClaudeAgent.NeedsUser(question)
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

    // ---------- GeminiLive.Callbacks ----------

    override fun runTask(request: String): Pair<String, Boolean> {
        JLog.i("COMANDO", "Pedido do Gemini: \"$request\"")
        val text = resolveAgain(request) ?: return "Não tenho comando para repetir." to true
        overlay.status("“$text”")
        main.post { busy = true; refreshBubble() }
        try {
            val local = try { router.handle(text) } catch (e: Exception) { JLog.e("LOCAL", "Falha no comando local", e); null }
            if (local != null) { agent.remember(text, local.first.ifBlank { "feito" }); return local }
            return agent.run(text)
        } finally {
            main.post { busy = false; refreshBubble() }
        }
    }

    override fun cancelTask() {
        JLog.i("AGENTE", "Cancelado: o usuário fez outro pedido")
        agent.cancel()
    }

    override fun onUserText(text: String) { overlay.status("🎤 $text") }
    override fun onAssistantText(text: String) { overlay.status("🤖 $text", 6000) }

    override fun onState(state: String) {
        main.post {
            when (state) {
                "agindo" -> overlay.setState("working")
                "desligado" -> overlay.setState("idle")
                else -> overlay.setState("listening")
            }
        }
    }

    override fun onEnd(reason: String) {
        JLog.i("VOZ", "Voz em tempo real encerrada: $reason")
        main.post {
            MicService.stop(this)
            overlay.setState("idle")
            overlay.status(reason, 6000)
        }
    }

    companion object {
        @Volatile var instance: AgentService? = null
            private set
    }
}
