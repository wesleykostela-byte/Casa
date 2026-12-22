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
    /** Nomes que o reconhecimento deve preferir (EXTRA_BIASING_STRINGS / customVocabulary do Gemini). */
    @Volatile private var vocab: List<String> = emptyList()
    @Volatile private var lastWasMacro = false
    private lateinit var earcons: Earcons

    // ---------- início antecipado (ideia do Stardive: começar enquanto o usuário ainda fala) ----------
    /** Pedido começado no Claude com a frase ainda no ar (só ações seguras rodam até a frase final confirmar). */
    private class Spec(val text: String, val hold: ClaudeAgent.Hold, val at: Long)
    @Volatile private var spec: Spec? = null
    /** Tentativas de início antecipado nesta frase (no máximo 2: cada uma é uma chamada da API). */
    private var specTries = 0
    /** App já aberto pelo parcial nesta frase ("abre o WhatsApp e …"). */
    private var earlyOpened: String? = null
    private var lastPartial = ""
    private var lastPartialAt = 0L
    private val specRunnable = Runnable { trySpeculate() }
    private val openRunnable = Runnable { tryEarlyOpen() }
    private val earlyExec = Executors.newSingleThreadExecutor()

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
        router = LocalRouter(this, actions, prefs, this, this) { overlay.hideStatus(); overlay.clearHighlight(); overlay.clearMarks(); overlay.hideBubbleFor(1500) }
        actions.windowAt = { router.lastWindowChangeAt() }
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
        voice.labelCount = { router.marksCount() }
        voice.busyNow = { busy }
        router.beforeSound = { voice.releaseMute() }
        router.expectsReply = { agent.expectsReply() }
        actions.lastMoveAt = { router.lastAppMoveAt() }
        actions.onLaunch = { router.noteLaunch(it) }
        reader.arriving = { actions.stillOpening(it) }
        reader.lastChangeAt = { maxOf(router.lastWindowChangeAt(), actions.lastLaunchAt()) }
        Thread({
            // Nomes dos apps instalados (rótulos curtos) → o reconhecedor erra menos "abre o Nubank", "abre o iFood".
            val names = try { actions.installedApps().map { it.label }.filter { it.length in 2..30 }.distinct().take(90) } catch (_: Exception) { emptyList() }
            vocab = names
            voice.setBiasing(names)
        }, "vocab").start()
        live = GeminiLive(this, prefs, this)
        overlay = Overlay(this, onTap = { onBubbleTap() }, onLongPress = { openTextInput() })
        actions.guard = overlay           // gesto do agente nunca toca na bolha nem no "Sim" da confirmação
        reader.captureGuard = overlay     // a captura que vai para o modelo sai sem a pílula/bolha/destaque
        earcons = Earcons(this)
        overlay.show()
        overlay.status("Jarvis pronto. Toque na bolha para conversar.", 3500)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Thread principal: só anota (barato). Exceção aqui derrubaria o serviço.
        if (event == null || !::router.isInitialized) return
        try { router.onScreenEvent(event.eventType, event.packageName?.toString(), event.className?.toString()) } catch (_: Exception) { }
    }
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::overlay.isInitialized) return
        router.clearMarks()           // rótulos/grade ficam em posições velhas depois de girar (a bolha se reposiciona sozinha)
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
        earlyExec.shutdownNow()
        super.onDestroy()
    }

    // ---------- sessão de voz ----------

    private fun onBubbleTap() {
        // 1º toque durante a fala: só cala. Durante uma tarefa: só interrompe a tarefa. A escuta continua ligada.
        if (speaker.isSpeaking && !busy) { speaker.stop(); overlay.status("Parei de falar.", 1500); return }
        if (busy || pendingAnswer != null) { cancelCurrent("Parei."); return }
        if (voice.active || live.isActive) { stopSession("Escuta desligada."); return }
        speaker.stop()
        overlay.status("Ligando o microfone…")
        if (MicService.running) { onMicReady(); return }
        // Abre a tela invisível e avisa a falha se em 4 s o microfone não ligar.
        MicService.launch(this)
    }

    /** Com o aparelho bloqueado só valem comandos inofensivos (como num assistente na tela de bloqueio). */
    private fun lockedBlock(text: String): String? {
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (km == null || !km.isKeyguardLocked) return null
        val ok = when (val c = CommandParser.parse(text)) {
            is Cmd.Info, is Cmd.Calc, is Cmd.Torch, is Cmd.Media, is Cmd.Timer, is Cmd.Alarm, is Cmd.Help -> true
            is Cmd.Volume -> true
            is Cmd.Repeat -> c.cmd is Cmd.Volume || c.cmd is Cmd.Media
            else -> false
        }
        return if (ok) null else "Desbloqueie o aparelho para eu fazer isso."
    }

    /** Toque longo na bolha: caixa para digitar um comando (sem desligar a escuta). */
    private fun openTextInput() = main.post {
        agent.prewarm()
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
        if (CommandParser.answer(text) == null && CommandParser.parse(text) !is Cmd.Nop) lastCommand = text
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
        dropSpec("o usuário mandou parar")
        agent.cancel(dismissed = true)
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
        dropSpec("escuta desligada")
        agent.cancel(dismissed = true)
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
        router.clearPending()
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

    override fun onPartial(text: String) {
        overlay.status("🎤 $text"); agent.prewarm(); reader.warm()
        val now = System.currentTimeMillis()
        if (now - lastPartialAt > NEW_UTTERANCE_MS) { specTries = 0; earlyOpened = null }   // frase nova sem final da anterior
        lastPartial = text; lastPartialAt = now
        main.removeCallbacks(specRunnable); main.removeCallbacks(openRunnable)
        // A frase continuou depois do início antecipado: aquele pedido não vale mais.
        spec?.let { sp -> if (sp.hold.pending && !EarlyStart.same(sp.text, commandOf(text) ?: text)) dropSpec("a frase continuou") }
        if (!prefs.earlyStart || realtime || !voice.active) return
        main.postDelayed(openRunnable, EARLY_OPEN_MS)
        main.postDelayed(specRunnable, SPEC_STABLE_MS)
    }

    /** O comando dentro da frase (sem o "Jarvis" quando ele é exigido). null = a frase não vale como comando. */
    private fun commandOf(raw: String): String? = if (needWake()) stripWake(raw) else raw.trim().ifBlank { null }

    /**
     * Parcial parado há [SPEC_STABLE_MS] e que iria para o Claude: começa já, com a frase ainda no ar. O ClaudeAgent
     * só roda o que é seguro (abrir app, rolar, tocar em algo não sensível); digitar, enviar, perguntar e a resposta
     * esperam a frase final. Se ela vier igual, o trabalho continua de onde está; se vier outra, tudo é cancelado.
     */
    private fun trySpeculate() {
        if (spec != null || busy || specTries >= 2 || !prefs.earlyStart || realtime || !voice.active) return
        if (pendingAnswer != null || router.dictating || prefs.apiKey.isBlank()) return
        val cmd = commandOf(lastPartial) ?: return
        if (!EarlyStart.speculable(cmd) || isVoiceToggle(cmd) || LocalRouter.isAgain(cmd)) return
        if (CommandParser.norm(cmd).removePrefix("jarvis ") in AUTOTESTE) return
        if (VoiceSession.PartialGate.delayFor(cmd, router.marksCount(), false) != null) return
        if (!router.goesToClaude(cmd) || lockedBlock(cmd) != null) return
        specTries++
        val sp = Spec(cmd, ClaudeAgent.Hold(cmd), System.currentTimeMillis())
        spec = sp
        JLog.i("ANTECIPADO", "Começando antes do fim da frase (${cmd.split(' ').size} palavras, tentativa $specTries)")
        busy = true; refreshBubble()
        turn = null
        current = worker.submit { runSpec(sp) }
    }

    private fun runSpec(sp: Spec) {
        val hold = sp.hold
        try {
            // Só desiste se foi CANCELADO. Se a frase final confirmou antes de esta thread começar (acontece quando ela
            // chega junto com o disparo), o pedido é este mesmo: sair aqui fazia a frase sumir sem erro nenhum (v1.0.16).
            if (hold.state == 2) return
            gate.beginRun()
            val t0 = System.currentTimeMillis()
            val (answer, speak) = agent.run(sp.text, hold)
            if (hold.state != 1) return                     // a frase mudou: nada a mostrar nem falar
            History.add(this, sp.text, "claude", answer, System.currentTimeMillis() - t0)
            if (prefs.sounds && router.hasPending()) earcons.ask()
            if (answer.isNotBlank()) {
                overlay.status(answer, if (speak) 9000 else 3500)
                if (speak && prefs.speak && !live.isActive) speakBlocking(answer)
            } else overlay.hideStatus()
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            JLog.e("ANTECIPADO", "Erro no pedido começado antes do fim da frase", e)
            if (hold.state == 1) overlay.status("Erro: ${e.message ?: e.javaClass.simpleName}", 6000)
        } finally {
            if (spec === sp) spec = null
            busy = false
            voice.touch()
            main.post { refreshBubble() }
        }
    }

    /** A frase final chegou: confirma o início antecipado (mesma frase) ou o cancela. true = já está em andamento. */
    private fun settleSpec(finalCmd: String): Boolean {
        val sp = spec ?: return false
        if (sp.hold.pending && EarlyStart.same(sp.text, finalCmd)) {
            sp.hold.go()
            JLog.i("COMANDO", "Ouvido: \"${Guard.logHeard(finalCmd)}\"")
            JLog.i("ANTECIPADO", "Frase confirmada: o pedido já estava em andamento havia ${System.currentTimeMillis() - sp.at} ms")
            if (CommandParser.answer(finalCmd) == null) lastCommand = finalCmd
            lastWasMacro = false
            return true
        }
        dropSpec("a frase final foi outra")
        return false
    }

    /** Cancela o início antecipado que ainda espera a frase final (o que já foi feito na tela fica). */
    private fun dropSpec(why: String) {
        val sp = spec ?: return
        spec = null
        if (!sp.hold.pending) return
        sp.hold.cancel()
        agent.cancel()
        JLog.i("ANTECIPADO", "Cancelado: $why")
    }

    /**
     * "abre o WhatsApp e manda…": o nome do app já está completo (veio um conectivo depois dele), então abre agora, com a
     * frase ainda no meio. Abrir app é inofensivo e o resto da frase segue o caminho normal quando ela terminar.
     */
    private fun tryEarlyOpen() {
        if (!prefs.earlyStart || realtime || busy || spec != null || !voice.active) return
        if (pendingAnswer != null || router.dictating || router.hasPending()) return
        val cmd = commandOf(lastPartial) ?: return
        val name = EarlyStart.appHead(cmd) ?: return
        val key = CommandParser.norm(name)
        if (key == earlyOpened || lockedBlock(cmd) != null) return
        earlyOpened = key
        earlyExec.execute {
            try {
                val app = actions.findApp(name, strict = true) ?: return@execute
                if (prefs.protectApps && Guard.isProtectedApp(app.pkg)) return@execute
                if (foregroundPackage() == app.pkg) return@execute
                JLog.i("ANTECIPADO", "Abrindo ${app.label} com a frase ainda no meio")
                actions.launch(app)
            } catch (e: Exception) { JLog.e("ANTECIPADO", "Falhou ao abrir o app antes do fim da frase", e) }
        }
    }

    private fun isVoiceToggle(text: String): Boolean {
        val t = CommandParser.norm(text).removePrefix("jarvis ").trim()
        return OFF_VOICE.matches(t) || ON_VOICE.matches(t)
    }

    override fun onFinal(text: String) = onFinal(text, emptyList())

    /** others = as outras leituras que o reconhecedor deu para a mesma fala (da mais provável para a menos). */
    override fun onFinal(text: String, others: List<String>) {
        main.removeCallbacks(specRunnable); main.removeCallbacks(openRunnable)
        specTries = 0; earlyOpened = null; lastPartialAt = 0L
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
            dropSpec("o usuário mandou parar")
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
        voiceToggle(text)?.let { dropSpec("outro comando"); overlay.status(it, 2500); return }
        var cmd = text
        if (needWake() && !router.dictating) {
            cmd = stripWake(text) ?: run {
                // com pergunta pendente, só a resposta (sim/não/ordinal) passa sem "Jarvis"
                if (router.hasPending() && (Guard.reply(text) != Guard.Reply.OTHER || Guard.ordinal(text, 9) != null)) return@run text
                dropSpec("frase sem “Jarvis”")
                JLog.i("VOZ", "Ignorado: frase sem “Jarvis” (${text.length} letras)")
                overlay.status("🎵 Diga “Jarvis” antes do comando.", 1500)
                return
            }
        }
        // "beleza", "obrigado", "ok" com uma tarefa em andamento: é reação (ou conversa com alguém), não ordem para largar tudo.
        if (busy && !router.dictating && (CommandParser.parse(cmd) as? Cmd.Nop)?.kind in REACTIONS) { JLog.i("VOZ", "Reação durante a tarefa: segui em frente"); return }
        if (settleSpec(cmd)) return
        runCommand(cmd, others = others.mapNotNull { if (needWake()) stripWake(it) else it })
    }

    /** "sem voz" / "com voz": liga ou desliga as respostas faladas (tudo continua aparecendo na tela). */
    private fun voiceToggle(text: String): String? {
        val t = CommandParser.norm(text).removePrefix("jarvis ").trim()
        return when {
            OFF_VOICE.matches(t) -> { prefs.speak = false; speaker.stop(); JLog.i("VOZ", "Modo sem voz ligado"); "🔇 Sem voz: respondo só na tela." }
            ON_VOICE.matches(t) -> { prefs.speak = true; JLog.i("VOZ", "Respostas faladas ligadas"); "🔊 Voz ligada." }
            else -> null
        }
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

    /** "Para" dito enquanto o Jarvis falava: cala; se era uma pergunta, conta como "não"; se havia tarefa, cancela. */
    override fun onBargeIn(text: String) {
        dropSpec("o usuário mandou parar")
        speaker.stop()
        pendingAnswer?.let { latch -> answerText = text; latch.countDown() }
        if (busy) { router.clearPending(); agent.cancel(dismissed = true); current?.cancel(true); busy = false; refreshBubble() }
        overlay.status("Parei.", 1500)
    }

    override fun onEngine(info: String) {
        JLog.i("VOZ", info)
        if (info.startsWith("Pedi o download")) overlay.status(info, 6000)
        if (info.startsWith(VoiceSession.STUCK)) overlay.status("O reconhecimento de voz não respondeu. Abrindo de novo…", 4000)
    }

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
        turn = null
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

    /** Comando do aparelho em andamento agora (rolar, tocar, abrir): dura décimos de segundo. */
    @Volatile private var localRunning = false

    private fun tryLocal(text: String): Pair<String, Boolean>? {
        localRunning = true
        return try { router.handle(text) } catch (e: InterruptedException) { throw e }
            catch (e: Exception) { JLog.e("LOCAL", "Falha no comando local", e); null }
            finally { localRunning = false }
    }

    /**
     * Frase nova enquanto a anterior ainda age. Pedido ao Claude ou fala: corta na hora (como sempre). Comando do aparelho:
     * deixa terminar (a nova espera na fila), senão duas frases coladas perdiam a primeira no meio do gesto; se passar de
     * 0,9 s ("desce até…"), aí corta.
     */
    private fun letLocalFinish(prev: Future<*>?) {
        if (prev == null || prev.isDone) return
        // comando do aparelho que ainda nem saiu da fila (o de antes está acabando): roda na vez dele, senão a frase sumia
        if (turn?.let { it.local && !it.started } == true) return
        if (!localRunning) { prev.cancel(true); return }
        main.postDelayed({ if (!prev.isDone) { JLog.i("LOCAL", "O comando anterior passou de $LOCAL_FINISH_MS ms: cortado pelo novo"); prev.cancel(true) } }, LOCAL_FINISH_MS)
    }

    /** O último pedido posto na fila: é comando do aparelho (não precisa do Claude)? Já começou? */
    private class Turn(val local: Boolean) { @Volatile var started = false }
    @Volatile private var turn: Turn? = null

    /** Outra leitura do reconhecedor que vira um comando do aparelho de verdade (ver [EarlyStart.otherReading]). */
    private fun secondHearing(text: String, others: List<String>): String? {
        if (others.isEmpty() || router.hasPending()) return null
        return EarlyStart.otherReading(text, others) { c -> router.surely(c) }
    }

    fun runCommand(heard: String, typed: Boolean = false, others: List<String> = emptyList()) {
        if (!typed && router.dictating) {
            if (!router.hasPending()) { runDictation(heard); return }
            if (Guard.reply(heard) == Guard.Reply.OTHER) { router.clearPending(); runDictation(heard); return }
        }
        // [A6b] Ditado ("digita…", "manda mensagem… dizendo…"), nomes e atalhos entram no log só como tamanho.
        JLog.i("COMANDO", (if (typed) "Digitado" else "Ouvido") + ": \"${Guard.logHeard(heard)}\"")
        dropSpec("outro comando")
        val text = resolveAgain(heard) ?: run { overlay.status("Não tenho comando para repetir.", 2500); return }
        if (text != heard) JLog.i("COMANDO", "Repetindo: \"${Guard.logHeard(text)}\"")
        letLocalFinish(current)
        agent.cancel()
        overlay.status("“$text”")
        val me = Turn(CommandParser.parse(text) != null)
        turn = me
        current = worker.submit {
            me.started = true
            busy = true
            main.post { refreshBubble() }
            try {
                if (typed) Thread.sleep(300)      // a caixa de digitar e o teclado ainda estão fechando
                lockedBlock(text)?.let { overlay.status(it, 4000); if (prefs.speak && !live.isActive) speakBlocking(it); return@submit }
                if (CommandParser.norm(text).removePrefix("jarvis ") in AUTOTESTE) {
                    val r = SelfTest.run(this, local = { router.handle(it) }, progress = { overlay.status(it, 5000) })
                    overlay.status(r.lines().firstOrNull { it.startsWith("✗") } ?: "Autoteste concluído: tudo certo (detalhes no log).", 8000)
                    return@submit
                }
                val t0 = System.currentTimeMillis()
                val viaMacro = lastWasMacro
                var heardAs = text
                var local = tryLocal(text)
                // A 1ª leitura do reconhecedor não é um comando, mas outra quase igual é ("abre o relóijo" / "abre o relógio").
                if (local == null && !typed) secondHearing(text, others)?.let { alt ->
                    tryLocal(alt)?.let { local = it; heardAs = alt; JLog.i("VOZ", "Usei outra leitura do reconhecedor") }
                }
                val done = local
                if (done != null && CommandParser.parse(heardAs) !is Cmd.Nop) agent.remember(heardAs, done.first.ifBlank { "feito" })
                val (answer, speak) = done ?: run { gate.beginRun(); agent.run(router.takeLeftover() ?: text, others = others) }
                History.add(this, if (heardAs != text) heardAs else heard, if (viaMacro) "atalho" else if (local != null) "local" else "claude", answer, System.currentTimeMillis() - t0)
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
        if (!prefs.speak) { overlay.status(text, 8000); return }      // modo sem voz: só na tela
        val wasListening = voice.active
        if (wasListening) voice.beginSpeaking(text)      // ouve só "para/chega/Jarvis para"; o resto é eco e é descartado
        try {
            speaker.say(text, wait = true)
        } finally {
            if (wasListening) voice.endSpeaking()        // descarta o que ouviu durante a fala e volta a ouvir em ~150 ms
        }
    }

    // ---------- ClaudeAgent.Ui ----------

    override fun status(text: String) { overlay.status(text) }

    override fun say(text: String, wait: Boolean) {
        overlay.status(text)
        if (prefs.speak && !live.isActive) speakBlocking(text)
    }

    override fun showMarks(list: List<Pair<Int, Rect>>, grid: Boolean) { overlay.showMarks(list, grid) }
    override fun clearMarks() { overlay.clearMarks() }

    override fun showConfirm(question: String, seconds: Int) {
        overlay.confirm(question, seconds) { ans ->
            when (ans) {
                // só se a pergunta ainda vale: se o "sim" já veio por voz, o toque não pode interromper o envio em curso
                true -> if (router.hasPending()) runCommand("sim", typed = true)
                false -> if (router.hasPending()) runCommand("não", typed = true)
                null -> router.clearPending()            // o tempo acabou: a pergunta deixa de valer
            }
        }
    }
    override fun clearConfirm() { overlay.clearConfirm() }

    override fun highlight(r: Rect, label: String?) { overlay.highlight(r, label) }
    override fun clearHighlight() { overlay.clearHighlight() }
    override fun tapPulse(x: Float, y: Float) { overlay.tapPulse(x, y) }
    override fun foregroundPackage(): String? =
        rootInActiveWindow?.packageName?.toString()?.takeIf { it != packageName }
            ?: try { windows.firstOrNull { it.isActive }?.root?.packageName?.toString() } catch (_: Exception) { null }

    override fun online(): Boolean = try {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: Exception) { true }                 // sem conseguir consultar, tenta normalmente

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
        voiceToggle(request)?.let { return it to false }
        if (CommandParser.norm(request).removePrefix("jarvis ") in AUTOTESTE || CommandParser.norm(request) == "diagnostico") {
            val r = SelfTest.run(this, local = { router.handle(it) }, progress = { overlay.status(it, 5000) })
            val msg = r.lines().firstOrNull { it.startsWith("✗") } ?: "Autoteste concluído: tudo certo (detalhes no log)."
            overlay.status(msg, 8000)
            return msg to false
        }
        val text = resolveAgain(request) ?: return "Não tenho comando para repetir." to true
        lockedBlock(text)?.let { return it to true }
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
            gate.beginRun()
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
            if (prefs.speak) speaker.say(r.first, wait = true)
        } finally {
            try { Thread.sleep(300) } catch (_: InterruptedException) { Thread.currentThread().interrupt() } finally { live.holdMic = false }
        }
        return "Já respondi ao usuário pela voz do aparelho (conteúdo privado da tela). Não repita nem comente; espere o próximo pedido." to false
    }

    override fun vocabulary(): List<String> = vocab

    override fun cancelTask() {
        JLog.i("AGENTE", "Cancelado: o usuário fez outro pedido")
        agent.cancel()
    }

    override fun onUserText(text: String) { overlay.status("🎤 $text"); gate.heard(text); agent.prewarm(); reader.warm() }
    override fun onAssistantText(text: String) { overlay.status("🤖 $text", 6000) }
    override fun onIncomplete(text: String) { overlay.status("🎤 $text… (pode continuar)", 6000) }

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
        private val OFF_VOICE = Regex("""(?:modo\s+)?sem\s+voz|fica\s+(?:quieto|calado|mudo)|modo\s+mudo|nao\s+(?:fala|precisa\s+falar)(?:\s+mais)?|para\s+de\s+falar(?:\s+(?:tanto|comigo))?|so\s+(?:faz|faca|na\s+tela)|desliga\s+a\s+(?:sua\s+)?voz""")
        private val ON_VOICE = Regex("""(?:modo\s+)?com\s+voz|pode\s+falar(?:\s+de\s+novo)?|volta\s+a\s+falar|fala\s+de\s+novo|liga\s+a\s+(?:sua\s+)?voz""")
        /** Parcial parado por esse tempo (e que iria para o Claude) já começa o pedido. */
        private const val SPEC_STABLE_MS = 550L
        /** "abre o X e …": espera esse tanto para o reconhecedor não reescrever o nome do app. */
        private const val EARLY_OPEN_MS = 250L
        /** Quanto a frase nova espera um comando do aparelho que ainda está terminando. */
        private const val LOCAL_FINISH_MS = 900L
        private val REACTIONS = setOf("ok", "thanks", "call")
        /** Parcial depois de tanto silêncio é frase nova (o final da anterior não veio). */
        private const val NEW_UTTERANCE_MS = 4_000L
        private val AUTOTESTE = setOf("autoteste", "auto teste", "faz o autoteste", "roda o autoteste", "rodar autoteste")
        private val WAKE = Regex("""^\s*(?:(?:ei|oi|ok|ola|e ai|fala)\s+)?(?:jarvis|jarbas|jarves|jervis|djarvis|jarvys|javis|jarvi|jarvas|jarvisse)\b""")
        @Volatile var instance: AgentService? = null
            private set
    }
}
