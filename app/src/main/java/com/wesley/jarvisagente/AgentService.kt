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
class AgentService : AccessibilityService(), ClaudeAgent.Ui, VoiceSession.Callbacks, GeminiLive.Callbacks, LocalRouter.MarksUi {

    private lateinit var prefs: Prefs
    private lateinit var overlay: Overlay
    private lateinit var speaker: Speaker
    private lateinit var reader: ScreenReader
    private lateinit var actions: Actions
    private lateinit var router: LocalRouter
    private lateinit var agent: ClaudeAgent
    private lateinit var voice: VoiceSession
    private lateinit var live: GeminiLive
    /** [A6b] Trava em código das ações do agente (GuardAndroid.kt). */
    private lateinit var gate: GuardGate
    /** [A6b] Última pergunta devolvida ao Gemini (confirmação): essa volta para ele, não é resposta privada. */
    @Volatile private var liveQuestion: String? = null
    /** [A6b] A partir de quando uma frase ouvida vale como resposta à pergunta pendente (fim da fala da pergunta). */
    @Volatile private var answerOpenAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Future<*>? = null
    @Volatile private var busy = false
    @Volatile private var pendingAnswer: CountDownLatch? = null
    @Volatile private var answerText: String? = null
    @Volatile private var lastCommand: String? = null
    @Volatile private var lastWasMacro = false
    private lateinit var earcons: Earcons

    override fun onServiceConnected() {
        super.onServiceConnected()
        JLog.init(this)
        JLog.i("SERVICO", "Agente ativado")
        if (::overlay.isInitialized) {
            // Religação sem destruir a instância: não deixa duas bolhas nem dois TTS.
            JLog.i("SERVICO", "onServiceConnected repetido: refazendo a interface")
            try { voice.stop() } catch (_: Exception) {}
            try { live.stop() } catch (_: Exception) {}
            try { overlay.hide() } catch (_: Exception) {}
            try { speaker.shutdown() } catch (_: Exception) {}
        }
        instance = this
        prefs = Prefs(this)
        speaker = Speaker(this)
        reader = ScreenReader(this) { prefs.protectApps }
        actions = Actions(this)
        router = LocalRouter(this, actions, prefs, this, this) { overlay.hideStatus(); overlay.clearHighlight(); overlay.clearMarks() }
        // [A6b] Trava: pergunta pela interface real (this); o ClaudeAgent recebe a interface "embrulhada", que registra
        // as perguntas do próprio modelo (ask_user) para não perguntar duas vezes a mesma coisa.
        gate = GuardGate(this, prefs, this, live = { live.isActive }, protectApps = { prefs.protectApps },
            find = { t -> router.find(t).firstOrNull()?.node })
        reader.onObserve = { gate.sawScreen(it) }
        router.voiceCheck = { askedAt, kind -> !live.isActive || gate.voiceOk(askedAt, kind) }
        agent = ClaudeAgent(prefs, reader, actions, gate.wrap(this))
        agent.gate = gate
        agent.quick = { router.handle(it, fromAgent = true) }
        voice = VoiceSession(this, this)
        live = GeminiLive(this, prefs, this)
        overlay = Overlay(this, onTap = { onBubbleTap() }, onLongPress = { openTextInput() })
        earcons = Earcons(this)
        overlay.show()
        overlay.status("Jarvis pronto. Toque na bolha para conversar.", 3500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::overlay.isInitialized) return
        router.clearMarks()           // rótulos/grade ficam em posições velhas depois de girar
        overlay.onScreenChanged()     // traz a bolha de volta para dentro da tela
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try { agent.cancel() } catch (_: Exception) {}
        try { voice.stop() } catch (_: Exception) {}
        try { live.stop() } catch (_: Exception) {}
        MicService.stop(this)
        try { overlay.hide() } catch (_: Exception) {}
        try { speaker.shutdown() } catch (_: Exception) {}
        try { earcons.release() } catch (_: Exception) {}
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------- sessão de voz ----------

    private fun onBubbleTap() {
        // 1º toque durante uma tarefa só interrompe a tarefa; a escuta continua ligada.
        if (busy || pendingAnswer != null) { cancelCurrent("Parei."); return }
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
        lastWasMacro = false
        if (LocalRouter.isAgain(text)) return lastCommand
        router.expandMacro(text)?.let { body ->
            JLog.i("ATALHO", "Atalho reconhecido")
            lastCommand = body
            lastWasMacro = true
            return body
        }
        if (CommandParser.answer(text) == null) lastCommand = text
        return text
    }

    /** Chamado pelo MicService quando o microfone foi liberado. */
    private val realtime: Boolean get() = prefs.voiceMode == "gemini" && prefs.geminiKey.isNotBlank()

    fun onMicReady() = main.post {
        router.dictationAllowed = !realtime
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

    /** Interrompe só o que está sendo feito (tarefa, pergunta, fala), sem desligar a escuta. Thread principal. */
    private fun cancelCurrent(msg: String) {
        agent.cancel()
        current?.cancel(true)
        speaker.stop()
        pendingAnswer?.countDown()
        router.clearPending(); router.clearMarks()
        overlay.clearHighlight()
        busy = false
        refreshBubble()
        overlay.status(msg, 1500)
        JLog.i("COMANDO", "Interrompido pelo usuário")
    }

    fun stopSession(msg: String) = main.post {
        router.clearMarks(); router.dictating = false
        agent.cancel()
        gate.reset()
        current?.cancel(true)
        speaker.stop()
        voice.stop()
        live.stop(msg)
        // Para o FGS só depois do voice.stop() (postado acima) desfazer o mudo do bipe: no Android 17 mudança de
        // volume sem serviço em primeiro plano é ignorada e as notificações/mídia ficariam mudas.
        main.post { if (!voice.active && !live.isActive) MicService.stop(this) }
        pendingAnswer?.countDown()
        pendingAnswer = null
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
            // [A6b] Frase que chegou antes de a pergunta terminar (TV, outra pessoa, fala que já estava em
            // reconhecimento) não responde a pergunta: só o que vem depois dela.
            if (System.currentTimeMillis() < answerOpenAt) { JLog.i("VOZ", "fala anterior à pergunta ignorada"); return }
            answerText = text
            latch.countDown()
            return
        }
        if (LocalRouter.isStop(text)) {
            router.clearPending()
            gate.reset()
            when {
                busy -> cancelCurrent("Parei.")
                router.dictating -> { router.dictating = false; overlay.status("Ditado encerrado.", 2000) }
                else -> {
                    speaker.stop(); router.clearMarks(); overlay.clearHighlight()
                    overlay.status("Nada em andamento. Para desligar a escuta, diga “tchau” ou toque na bolha.", 3000)
                }
            }
            return
        }
        if (LocalRouter.isEndSession(text)) { stopSession("Até mais."); return }
        var cmd = text
        if (needWake() && !router.hasPending() && !router.dictating) {
            cmd = stripWake(text) ?: run {
                JLog.i("VOZ", "Ignorado: frase sem “Jarvis” (${text.length} letras)")
                overlay.status("🎵 Diga “Jarvis” antes do comando.", 1500)
                return
            }
        }
        runCommand(cmd)
    }

    /** Exigir a palavra "Jarvis"? (configuração: nunca / com música tocando / sempre) */
    private fun needWake(): Boolean = when (prefs.wakeMode) {
        "sempre" -> true
        "auto" -> try { (getSystemService(android.media.AudioManager::class.java)).isMusicActive } catch (_: Exception) { false }
        else -> false
    }

    /** "Jarvis, volta" → "volta"; null se a frase não começa com o nome (aceita grafias comuns do reconhecedor). */
    private fun stripWake(text: String): String? {
        val m = WAKE.find(CommandParser.soft(text)) ?: return null
        return text.substring(m.range.last + 1).trim().trimStart(',', '.', ' ').ifBlank { null }
    }

    override fun onIdleTimeout() { stopSession("Desliguei a escuta por inatividade.") }

    override fun onFatal(message: String) {
        JLog.e("VOZ", "Escuta parou: $message")
        voice.stop(); main.post { if (!voice.active) MicService.stop(this) }   // depois de desfazer o mudo (Android 17)
        overlay.setState("idle")
        overlay.status(message, 7000)
    }

    // ---------- execução ----------

    /** Também é chamado pela tela principal (botão "Executar"). */
    /** Modo ditado: cada frase vira texto no campo focado, em ordem (sem cancelar a anterior). */
    private fun runDictation(heard: String) {
        JLog.i("DITADO", "Frase com ${heard.length} letras")
        current = worker.submit {
            try {
                val (msg, speak) = router.dictate(heard)
                if (msg.isNotBlank()) {
                    overlay.status(msg, if (speak) 6000 else 2500)
                    if (speak && prefs.speak && !live.isActive) speakBlocking(msg)
                } else overlay.status("✍️ " + heard.take(80), 2500)
                if (prefs.sounds && router.hasPending()) earcons.ask()
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                JLog.e("DITADO", "Falha no ditado", e)
            } finally { voice.touch() }
        }
    }

    fun runCommand(heard: String, typed: Boolean = false) {
        if (!typed && router.dictating && !router.hasPending()) { runDictation(heard); return }
        // [A6b] Ditado ("digita…", "manda mensagem… dizendo…"), nomes e atalhos entram no log só como tamanho.
        JLog.i("COMANDO", (if (typed) "Digitado" else "Ouvido") + ": \"${Guard.logHeard(heard)}\"")
        val text = resolveAgain(heard) ?: run { overlay.status("Não tenho comando para repetir.", 2500); return }
        if (text != heard) JLog.i("COMANDO", "Repetindo: \"${Guard.logHeard(text)}\"")
        current?.cancel(true)
        agent.cancel()
        overlay.status("“$text”")
        current = worker.submit {
            busy = true
            main.post { refreshBubble() }
            try {
                Thread.sleep(if (typed) 300 else 80)
                if (CommandParser.norm(text).removePrefix("jarvis ") in AUTOTESTE) {
                    val r = SelfTest.run(this, local = { router.handle(it) }, progress = { overlay.status(it, 5000) })
                    overlay.status(r.lines().firstOrNull { it.startsWith("✗") } ?: "Autoteste concluído: tudo certo (detalhes no log).", 8000)
                    return@submit
                }
                val t0 = System.currentTimeMillis()
                val viaMacro = lastWasMacro
                val local = try { router.handle(text) } catch (e: InterruptedException) { throw e }
                    catch (e: Exception) { JLog.e("LOCAL", "Falha no comando local", e); null }
                if (local != null) agent.remember(text, local.first.ifBlank { "feito" })
                val (answer, speak) = local ?: agent.run(router.takeLeftover() ?: text)
                History.add(this, heard, if (viaMacro) "atalho" else if (local != null) "local" else "claude", answer, System.currentTimeMillis() - t0)
                if (prefs.sounds) { if (router.hasPending()) earcons.ask() else if (local != null && !speak) earcons.ok() }
                if (answer.isNotBlank()) {
                    overlay.status(answer, if (speak) 9000 else 3500)
                    if (speak && prefs.speak && !live.isActive) speakBlocking(answer)
                } else overlay.hideStatus()
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                // Throwable: um Error dentro do executor (ex.: NoSuchMethodError no Android 11) sumia sem log.
                JLog.e("COMANDO", "Erro ao executar \"$text\"", e)
                overlay.status("Erro: ${e.message ?: e.javaClass.simpleName}", 6000)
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

    override fun showMarks(list: List<Pair<Int, Rect>>, grid: Boolean) { overlay.showMarks(list, grid) }
    override fun clearMarks() { overlay.clearMarks() }

    override fun highlight(r: Rect, label: String?) { overlay.highlight(r, label) }
    override fun clearHighlight() { overlay.clearHighlight() }
    override fun tapPulse(x: Float, y: Float) { overlay.tapPulse(x, y) }

    override fun ask(question: String): String? {
        overlay.status(question)
        // Na voz em tempo real, quem pergunta é o Gemini: devolve a pergunta para ele.
        if (live.isActive) { liveQuestion = question; throw ClaudeAgent.NeedsUser(question) }
        if (voice.active) {
            val latch = CountDownLatch(1)
            answerText = null
            answerOpenAt = Long.MAX_VALUE          // nada responde enquanto a pergunta não terminou de ser falada
            pendingAnswer = latch
            try {
                speakBlocking(question)
                answerOpenAt = System.currentTimeMillis()
                latch.await(30, TimeUnit.SECONDS)
            } finally {
                // Interrompido (toque na bolha, comando digitado, fim da sessão): sem isto o pendingAnswer ficava
                // preso e todas as frases seguintes eram engolidas como "resposta".
                if (pendingAnswer === latch) pendingAnswer = null
            }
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
        JLog.i("COMANDO", "Pedido do Gemini: \"${Guard.logHeard(request)}\"")
        if (LocalRouter.isStop(request)) {
            agent.cancel(); router.clearPending(); router.clearMarks()
            main.post { overlay.clearHighlight() }
            return "Parei." to false
        }
        val text = resolveAgain(request) ?: return "Não tenho comando para repetir." to true
        val t0 = System.currentTimeMillis()
        overlay.status("“$text”")
        main.post { busy = true; refreshBubble() }
        try {
            val local = try { router.handle(text) } catch (e: InterruptedException) { return "" to false }
                catch (e: Exception) { JLog.e("LOCAL", "Falha no comando local", e); null }
            if (local != null) {
                agent.remember(text, local.first.ifBlank { "feito" })
                History.add(this, request, "local", local.first, System.currentTimeMillis() - t0)
                return local
            }
            liveQuestion = null
            val r = agent.run(router.takeLeftover() ?: text)
            History.add(this, request, "claude", r.first, System.currentTimeMillis() - t0)
            return privateAnswer(r)
        } finally {
            main.post { busy = false; refreshBubble() }
        }
    }

    /**
     * Modo Gemini: resposta do Claude que seria FALADA (quase sempre tirada da tela: mensagem, e-mail, saldo...)
     * sai pela voz do aparelho e NÃO volta para o Google (no plano gratuito o Google pode usar e revisar o conteúdo).
     * Enquanto o aparelho fala, o microfone não manda áudio ao Gemini. Perguntas de confirmação continuam indo para o Gemini.
     */
    private fun privateAnswer(r: Pair<String, Boolean>): Pair<String, Boolean> {
        val q = liveQuestion; liveQuestion = null
        if (!r.second || r.first.isBlank() || r.first == q || !prefs.privateAnswers || !live.isActive) return r
        live.holdMic = true
        try {
            overlay.status(r.first, 9000)
            speaker.say(r.first, wait = true)
        } finally {
            Thread.sleep(300); live.holdMic = false
        }
        return "Já respondi ao usuário pela voz do aparelho (conteúdo privado da tela). Não repita nem comente; espere o próximo pedido." to false
    }

    override fun cancelTask() {
        JLog.i("AGENTE", "Cancelado: o usuário fez outro pedido")
        agent.cancel()
    }

    override fun onUserText(text: String) { overlay.status("🎤 $text"); gate.heard(text) }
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
        private val AUTOTESTE = setOf("autoteste", "auto teste", "faz o autoteste", "roda o autoteste", "rodar autoteste")
        private val WAKE = Regex("""^\s*(?:(?:ei|oi|ok|ola|e ai|fala)\s+)?(?:jarvis|jarbas|jarves|jervis|djarvis|jarvys|javis|jarvi|jarvas|jarvisse)\b""")
        @Volatile var instance: AgentService? = null
            private set
    }
}
