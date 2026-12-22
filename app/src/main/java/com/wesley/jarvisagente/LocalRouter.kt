package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.graphics.Region
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Executa no próprio aparelho (sem chamar nenhum modelo) os comandos que o CommandParser reconhece.
 * Devolve (texto, falar) ou null quando não dá para resolver aqui; aí o pedido vai para o Claude.
 */
class LocalRouter(
    private val svc: AccessibilityService,
    private val actions: Actions,
    private val prefs: Prefs,
    private val ui: ClaudeAgent.Ui,
    private val marksUi: MarksUi,
    private val hideOverlay: () -> Unit
) {
    /** Onde os rótulos numerados e a grade são desenhados (o Overlay). */
    interface MarksUi {
        fun showMarks(list: List<Pair<Int, Rect>>, grid: Boolean)
        fun clearMarks()
        /** Pílula com botões Sim/Não (Overlay.confirm). Padrão: nada (só voz). */
        fun showConfirm(question: String, seconds: Int) {}
        fun clearConfirm() {}
    }

    private val device = Device(svc)

    /** Chamado antes de um comando que lê ou muda o som (o AgentService solta o silêncio do bip: ver VoiceSession.releaseMute). */
    @Volatile var beforeSound: () -> Unit = {}
    /** A última resposta do Claude foi uma pergunta e ainda vale? Aí "ok"/"isso" é resposta, não conversa. */
    @Volatile var expectsReply: () -> Boolean = { false }

    /** Quando uma sequência para no meio, o que falta (com o que já foi feito) vai para o Claude. */
    @Volatile private var leftover: String? = null
    fun takeLeftover(): String? { val l = leftover; leftover = null; return l }

    // ---------- perguntas pendentes (confirmação ou escolha) ----------

    private class Pending(val question: String, val asked: Long, var expires: Long, val onAnswer: (Pending, String) -> Pair<String, Boolean>?)
    @Volatile private var pending: Pending? = null

    fun clearPending() { pending = null; marksUi.clearConfirm() }

    /**
     * [A6b] Modo Gemini: o "sim" chega reescrito pelo modelo de voz. O AgentService liga isto à transcrição da VOZ DO
     * USUÁRIO (GuardGate.voiceOk). kind = "sim" | "sim-estrito" | "escolha". null = voz clássica (a resposta já é a fala dele).
     */
    @Volatile var voiceCheck: ((askedAt: Long, kind: String) -> Boolean)? = null

    private fun keep(p: Pending) { p.expires = System.currentTimeMillis() + CONFIRM_TTL_MS; pending = p }

    /**
     * [A6b] Confirmação amarrada ao que foi perguntado:
     *  - strict (pagar, apagar, conta): só "sim/pode/confirmo"; "ok/isso/beleza" fazem o app pedir "diga sim ou não";
     *  - stillValid confere, na hora de agir, se a tela ainda é a da pergunta;
     *  - vale 30 s (antes 60 s); só a PRÓXIMA frase responde (outra frase cancela, como antes).
     */
    private fun confirm(question: String, strict: Boolean = false, stillValid: () -> Boolean = { true },
                        action: () -> Pair<String, Boolean>): Pair<String, Boolean> {
        val now = System.currentTimeMillis()
        marksUi.showConfirm(question, (CONFIRM_TTL_MS / 1000).toInt())
        pending = Pending(question, now, now + CONFIRM_TTL_MS) { p, ans ->
            when (Guard.reply(ans, strict)) {
                Guard.Reply.YES -> when {
                    voiceCheck?.invoke(p.asked, if (strict) "sim-estrito" else "sim") == false -> { keep(p); "Não ouvi você confirmar. $question" to true }
                    !stillValid() -> "A tela mudou depois da pergunta, então não fiz. Peça de novo." to true
                    else -> action()
                }
                Guard.Reply.NO -> "Tudo bem, não fiz." to true
                Guard.Reply.SOFT -> { keep(p); "Diga “sim” para confirmar ou “não” para cancelar." to true }
                Guard.Reply.OTHER -> null
            }
        }
        return question to true
    }

    /**
     * [A6b] Escolha só por ordinal ancorado ("o segundo", "opção 2") ou por nome que combine com UM item.
     * Antes, qualquer frase com "segund"/"primeir"/"quart" escolhia (e ligava): "espera um segundo" → 2º contato.
     */
    private fun <T> choose(question: String, options: List<T>, label: (T) -> String, then: (T) -> Pair<String, Boolean>): Pair<String, Boolean> {
        val now = System.currentTimeMillis()
        pending = Pending(question, now, now + CONFIRM_TTL_MS) cb@{ p, ans ->
            if (Guard.reply(ans) == Guard.Reply.NO) return@cb "Tudo bem, cancelei." to true
            val pick = Guard.ordinal(ans, options.size)?.let { options[it] } ?: Guard.pickByName(ans, options, label)
            if (pick == null) {
                // Nome que serve para mais de um ("Maria"): pergunta de novo em vez de escolher o primeiro.
                val t = CommandParser.cleanTarget(ans)
                if (t.isNotEmpty() && options.count { CommandParser.matchScore(t, label(it)) >= 78 } > 1) { keep(p); return@cb question to true }
                return@cb null
            }
            if (voiceCheck?.invoke(p.asked, "escolha") == false) { keep(p); return@cb "Não ouvi sua escolha. $question" to true }
            then(pick)
        }
        return question to true
    }

    // ---------- entrada ----------

    /** fromAgent = pedido feito pelo Claude (ferramenta quick): não mexe em perguntas pendentes nem liga/manda mensagem. */
    fun handle(raw: String, fromAgent: Boolean = false): Pair<String, Boolean>? {
        if (!fromAgent) {
            pending?.let { p ->
                pending = null
                marksUi.clearConfirm()
                if (System.currentTimeMillis() < p.expires) p.onAnswer(p, raw)?.let { return it }
            }
        }
        leftover = null
        val t0 = System.currentTimeMillis()
        if (!fromAgent && marksOn()) ordinal(raw)?.let { n -> return number(n, explicit = true, long = false) }
        val cmd = CommandParser.parse(raw)
        if (cmd == null) {
            if (!fromAgent) CommandParser.parseSequence(raw)?.let { return runSequence(it, t0) }
            clearMarks()
            return null
        }
        if (!usesMarks(cmd)) clearMarks()
        val r = run1(cmd, fromAgent)
        JLog.i("LOCAL", "${describe(cmd)} → ${if (r == null) "vai para o Claude" else "ok"} (${System.currentTimeMillis() - t0}ms)")
        if (r == null) clearMarks()
        return r
    }

    /** Hora do comando de navegação ANTERIOR ao que está rodando. */
    @Volatile private var navBefore = 0L

    private fun touchesSound(cmd: Cmd): Boolean = when (cmd) {
        is Cmd.Volume, is Cmd.Ringer, is Cmd.Undo, is Cmd.Level, is Cmd.More -> true
        is Cmd.Toggle -> cmd.what == "dnd"
        is Cmd.Repeat -> touchesSound(cmd.cmd)
        else -> false
    }

    /** Comandos que miram o que está na tela. */
    private fun onScreen(cmd: Cmd): Boolean = cmd is Cmd.Tap || cmd is Cmd.Scroll || cmd is Cmd.ScrollTo || cmd is Cmd.Type || cmd is Cmd.Field ||
            cmd is Cmd.Highlight || cmd is Cmd.Next || cmd is Cmd.Zoom || (cmd is Cmd.Marks && cmd.mode != "hide")

    /** "abre as configurações" e logo "toca em bateria": espera o app novo aparecer, senão o toque cai no item do app antigo. */
    private fun awaitLaunch() {
        if (actions.stillOpening(foregroundPkg())) waitFor(1500, 60) { if (actions.stillOpening(foregroundPkg())) null else true }
    }

    private fun run1(cmd: Cmd, fromAgent: Boolean): Pair<String, Boolean>? {
        if (touchesSound(cmd)) beforeSound()
        if (onScreen(cmd)) awaitLaunch()
        navBefore = lastNavAt
        if (navigates(cmd)) lastNavAt = SystemClock.uptimeMillis()
        val undoPrep = try { prepareUndo(cmd) } catch (_: Exception) { null }
        val r = try { exec(cmd, fromAgent) } catch (e: SecurityException) {
            JLog.e("LOCAL", "Sem permissão para ${cmd.javaClass.simpleName}", e); null
        } catch (e: Guard.Blocked) {
            // Recusa do app (campo de senha, número de cartão): responde aqui; devolver null mandaria o segredo ditado para a nuvem.
            if (fromAgent) throw e
            JLog.i("LOCAL", "${cmd.javaClass.simpleName} → recusado pelo app")
            (e.message ?: "Não posso fazer isso.") to true
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // Exceção num comando local vira "não resolvi": numa sequência, o Claude recebe só o que falta.
            JLog.e("LOCAL", "Falha em ${cmd.javaClass.simpleName}", e); null
        }
        if (r != null) {
            val now = System.currentTimeMillis()
            when {
                cmd is Cmd.Repeat -> { lastRepeat = cmd.cmd; lastRepeatAt = now }
                CommandParser.repeatable(cmd) -> { lastRepeat = cmd; lastRepeatAt = now }
                cmd is Cmd.More -> lastRepeatAt = now
            }
            if (undoPrep != null) { undoStack.addLast(undoPrep); while (undoStack.size > 20) undoStack.removeFirst() }
        }
        return r
    }

    // ---------- repetir, "mais", desfazer ----------

    @Volatile private var lastRepeat: Cmd? = null
    @Volatile private var lastRepeatAt = 0L

    private fun repeat(c: Cmd, n: Int, fromAgent: Boolean): Pair<String, Boolean>? {
        val gap = when (c) { is Cmd.Global -> 380L; is Cmd.Scroll, is Cmd.Next -> 260L; else -> 120L }
        val times = n.coerceIn(1, 10)
        for (i in 0 until times) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            exec(c, fromAgent) ?: return if (i == 0) null else done
            if (i < times - 1) Thread.sleep(gap)
        }
        return done
    }

    private fun more(word: String, fromAgent: Boolean): Pair<String, Boolean>? {
        val last = lastRepeat
        if (last != null && System.currentTimeMillis() - lastRepeatAt < 20_000) return exec(last, fromAgent)
        if (word == "continua" && !device.musicActive) return media("play")
        return null
    }

    private class UndoEntry(val label: String, val at: Long, val action: () -> Unit)
    private val undoStack = ArrayDeque<UndoEntry>()

    private fun undoOf(label: String, action: () -> Unit) = UndoEntry(label, System.currentTimeMillis(), action)

    /** Captura o estado ANTES do comando e devolve como desfazê-lo (null = não dá ou não precisa). */
    private fun prepareUndo(cmd: Cmd): UndoEntry? {
        val am = svc.getSystemService(android.media.AudioManager::class.java)
        val music = android.media.AudioManager.STREAM_MUSIC
        return when (cmd) {
            is Cmd.Volume -> { val v = am.getStreamVolume(music); val muted = am.isStreamMute(music)
                undoOf("volume") {
                    if (am.isStreamMute(music) != muted) am.adjustStreamVolume(music, if (muted) android.media.AudioManager.ADJUST_MUTE else android.media.AudioManager.ADJUST_UNMUTE, 0)
                    am.setStreamVolume(music, v, android.media.AudioManager.FLAG_SHOW_UI)
                } }
            is Cmd.Brightness -> if (!device.canWriteSettings) null else {
                val cr = svc.contentResolver
                val mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                val v = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
                undoOf("brilho") {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
                } }
            is Cmd.Ringer -> { val m = am.ringerMode; undoOf("modo de toque") { try { am.ringerMode = m } catch (_: SecurityException) {} } }
            is Cmd.Rotation -> if (!device.canWriteSettings) null else {
                val v = Settings.System.getInt(svc.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1)
                undoOf("rotação") { Settings.System.putInt(svc.contentResolver, Settings.System.ACCELEROMETER_ROTATION, v) } }
            is Cmd.Torch -> undoOf("lanterna") { actions.torch(!cmd.on) }
            is Cmd.Toggle -> undoOf(NICE[cmd.what] ?: cmd.what) { toggle(cmd.what, !cmd.on) }
            is Cmd.Type, is Cmd.Field -> {
                if (cmd is Cmd.Field && cmd.action !in setOf("paste", "clear", "clear_all", "del_word", "del_sentence", "cut", "newline")) null
                else focusedEditable()?.let { f -> val before = currentText(f)
                    undoOf("texto") { if (f.refresh()) setText(f, before) } }
            }
            is Cmd.Scroll -> { val back = when (cmd.dir) { "down" -> "up"; "up" -> "down"; "left" -> "right"; else -> "left" }
                undoOf("rolagem") { scroll(back, cmd.toEnd) } }
            is Cmd.Next -> undoOf("troca") { next(!cmd.forward, cmd.kind) }
            is Cmd.Media -> when (cmd.action) {
                "next" -> undoOf("música") { media("previous") }
                "previous" -> undoOf("música") { media("next") }
                "pause" -> undoOf("pausa") { media("play") }
                "play" -> undoOf("play") { media("pause") }
                else -> null
            }
            is Cmd.Zoom -> undoOf("zoom") { actions.pinch(!cmd.zoomIn) }
            is Cmd.Repeat -> prepareUndo(cmd.cmd)?.let { inner ->
                val stateful = cmd.cmd is Cmd.Volume || cmd.cmd is Cmd.Brightness
                undoOf(inner.label) { repeat(if (stateful) 1 else cmd.times) { inner.action(); Thread.sleep(250) } } }
            is Cmd.OpenApp, is Cmd.Tap, is Cmd.Number, is Cmd.Settings, is Cmd.OpenUrl, is Cmd.Navigate, is Cmd.MapSearch,
            is Cmd.WebSearch, is Cmd.Camera, is Cmd.ShowAlarms -> undoOf("voltei uma tela") { actions.back() }
            is Cmd.CloseApp -> undoOf("app anterior") { actions.recents(); Thread.sleep(400); actions.recents() }
            is Cmd.Level -> prepareUndo(levelOf(cmd))
            is Cmd.Global -> when (cmd.action) {
                "notifications", "quick_settings" -> undoOf("painel") { dismissShade() }
                "home", "recents" -> undoOf("app anterior") { actions.recents(); Thread.sleep(400); actions.recents() }
                "prev_app" -> undoOf("app anterior") { actions.recents(); Thread.sleep(400); actions.recents() }
                else -> null
            }
            is Cmd.MacroSet -> { val k = CommandParser.key(cmd.trigger); val old = prefs.macros[k]
                undoOf("atalho") { val m = prefs.macros.toMutableMap(); if (old == null) m.remove(k) else m[k] = old; prefs.macros = m } }
            is Cmd.AliasSet -> { val k = aliasKey(cmd.nick); val old = prefs.aliases[k]
                undoOf("apelido") { val m = prefs.aliases.toMutableMap(); if (old == null) m.remove(k) else m[k] = old; prefs.aliases = m } }
            else -> null
        }
    }

    private fun undo(): Pair<String, Boolean> {
        val e = undoStack.removeLastOrNull() ?: return "Não tenho nada para desfazer." to true
        if (System.currentTimeMillis() - e.at > 3 * 60_000) { undoStack.clear(); return "O último comando foi há muito tempo; não desfiz." to true }
        e.action()
        return "Desfeito: ${e.label}." to false
    }

    /** Para o log: o tipo do comando, sem o texto ditado nem nomes de contato. */
    private fun describe(cmd: Cmd): String = when (cmd) {
        is Cmd.Type -> "Type(${cmd.text.length} letras, submit=${cmd.submit})"
        is Cmd.Message -> "Message(${cmd.text.length} letras)"
        is Cmd.Call -> "Call"
        is Cmd.MacroSet -> "MacroSet(${cmd.trigger.length}/${cmd.body.length} letras)"
        else -> cmd.toString().take(80)
    }

    /** Vários comandos locais numa frase: executa em ordem, esperando a tela assentar entre um e outro. */
    private fun runSequence(steps: List<Pair<String, Cmd>>, t0: Long): Pair<String, Boolean>? {
        JLog.i("LOCAL", "Sequência: " + steps.joinToString(" → ") { describe(it.second) })
        clearMarks()
        var last = done
        for ((i, st) in steps.withIndex()) {
            val cmd = st.second
            val before = foregroundPkg()
            val r = run1(cmd, false)
            if (r == null) {
                if (i > 0) leftover = "(Já feito agora: " + steps.take(i).joinToString("; ") { it.first } + ".) Falta fazer: " +
                        steps.drop(i).joinToString(" e depois ") { it.first }
                JLog.i("LOCAL", "Sequência parou no passo ${i + 1}; o resto vai para o Claude")
                return null
            }
            if (r.first.isNotBlank()) last = r
            if (pending != null) return r                      // pediu confirmação: para aqui
            if (i < steps.size - 1) settle(cmd, before)
        }
        JLog.i("LOCAL", "Sequência ok (${System.currentTimeMillis() - t0}ms)")
        return last
    }

    /** Espera a tela trocar/assentar depois de uma ação, antes do próximo comando da sequência. */
    private fun settle(cmd: Cmd, beforePkg: String?) {
        // Volume, mídia, brilho, lanterna, contas...: nada muda na tela, nada a esperar (antes: ~450 ms por passo).
        if (cmd is Cmd.Volume || cmd is Cmd.Media || cmd is Cmd.Ringer || cmd is Cmd.Brightness || cmd is Cmd.Rotation ||
            cmd is Cmd.Torch || cmd is Cmd.Info || cmd is Cmd.Calc || cmd is Cmd.Marks || cmd is Cmd.MacroList) return
        val launches = cmd is Cmd.OpenApp || cmd is Cmd.OpenUrl || cmd is Cmd.Settings || cmd is Cmd.Camera || cmd is Cmd.ShowAlarms ||
                (cmd is Cmd.Global && cmd.action in setOf("home", "recents", "prev_app", "close_all"))
        val max = if (launches) 3000L else 1200L
        val t0 = SystemClock.uptimeMillis()
        Thread.sleep(if (launches) 400 else if (cmd is Cmd.Tap || cmd is Cmd.Global || cmd is Cmd.Number) 350 else 150)
        var lastSig = Int.MIN_VALUE; var stable = 0
        while (SystemClock.uptimeMillis() - t0 < max) {
            val root = svc.rootInActiveWindow
            val pkg = root?.packageName?.toString()
            if (launches && cmd !is Cmd.Global && pkg == beforePkg && SystemClock.uptimeMillis() - t0 < 1500) { Thread.sleep(100); continue }
            val sig = if (root == null) -1 else (pkg.hashCode() * 31 + root.childCount) * 31 + root.windowId
            if (sig == lastSig) stable++ else { stable = 0; lastSig = sig }
            // assentou: janela estável em 2 leituras E nenhum evento de conteúdo de outro app nos últimos 200 ms
            if (stable >= 2 && SystemClock.uptimeMillis() - lastEventAt >= 200) break
            Thread.sleep(100)
        }
    }

    /** Repete [f] a cada [stepMs] até devolver algo não nulo ou acabar o tempo. */
    private fun <T> waitFor(maxMs: Long, stepMs: Long = 100, f: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + maxMs
        while (true) {
            f()?.let { return it }
            if (SystemClock.uptimeMillis() >= end) return null
            Thread.sleep(stepMs)
        }
    }

    // ---------- tela ainda abrindo ----------

    /** Último comando nosso que troca de tela, e última janela que abriu ou fechou (uptime). */
    @Volatile private var lastNavAt = 0L
    @Volatile private var lastWindowAt = 0L
    fun lastWindowChangeAt(): Long = maxOf(lastWindowAt, lastNavAt)

    private fun navigates(cmd: Cmd): Boolean = cmd is Cmd.OpenApp || cmd is Cmd.OpenUrl || cmd is Cmd.Settings || cmd is Cmd.Tap || cmd is Cmd.Number ||
            cmd is Cmd.WebSearch || cmd is Cmd.MapSearch || cmd is Cmd.Navigate || cmd is Cmd.Camera || cmd is Cmd.Global || cmd is Cmd.CloseApp

    /** A tela está trocando agora? (comando nosso há pouco ou janela que acabou de abrir) */
    private fun opening(navAt: Long): Boolean {
        val now = SystemClock.uptimeMillis()
        return now - navAt < 2_500 || now - lastWindowAt < 1_200
    }

    /**
     * Procura agora; se não achou e a tela ainda está abrindo ("abre as configurações" e logo "toca em pesquisar"), procura de
     * novo por até 1,5 s em vez de desistir e chamar o Claude (ou responder que não há campo).
     */
    private fun <T> whenOpen(navAt: Long, f: () -> T?): T? = f() ?: if (opening(navAt)) waitFor(1500, 150, f) else null

    // ---------- eventos de acessibilidade (AgentService.onAccessibilityEvent) ----------

    @Volatile private var lastScrollAt = 0L
    /** Última vez (uptime) que algo rolou num app. Só rolagem: conteúdo que muda sozinho (relógio, anúncio, tela carregando) não conta. */
    fun lastAppMoveAt(): Long = lastScrollAt

    @Volatile private var lastEventAt = 0L
    private val appHistory = ArrayDeque<String>()            // apps que estiveram na frente, mais recente no fim
    private val launchable = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    @Volatile private var homePkg: String? = null

    /**
     * Chamado na thread principal a cada evento (tem de ser barato): guarda a hora do último evento (settle), o
     * histórico de apps ("app anterior") e, com números/grade na tela, agenda refazer os rótulos fora da thread principal.
     */
    fun onScreenEvent(type: Int, pkg: String?, cls: String? = null) {
        if (pkg == null || pkg == svc.packageName) return
        lastEventAt = SystemClock.uptimeMillis()
        if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED && pkg != "com.android.systemui") lastScrollAt = lastEventAt
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) { lastWindowAt = lastEventAt; noteApp(pkg, cls) }
        if (marks.isNotEmpty()) scheduleMarksRefresh()
    }

    private fun noteApp(pkg: String, cls: String?) {
        if (pkg == "com.android.systemui") return
        var home = homePkg
        if (home == null) {
            home = try {
                svc.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
            } catch (_: Exception) { null }
            homePkg = home
        }
        if (pkg == home || pkg == "com.sec.android.app.launcher") return
        // só apps com ícone (teclado, diálogos de permissão e telas do sistema não entram)
        if (!hasIcon(pkg)) return
        // o Discover e outros painéis da tela inicial avisam com o pacote deles sem o app ter sido aberto
        if (synchronized(appHistory) { appHistory.lastOrNull() } == pkg) return
        if (!isScreen(pkg, cls) && foregroundPkg() != pkg) return
        synchronized(appHistory) {
            appHistory.remove(pkg); appHistory.addLast(pkg)
            while (appHistory.size > 6) appHistory.removeFirst()
        }
    }

    /** App que o próprio Jarvis abriu: entra no histórico já, sem depender do aviso da janela. */
    fun noteLaunch(pkg: String) {
        if (!hasIcon(pkg) || isLauncher(pkg)) return
        synchronized(appHistory) { appHistory.remove(pkg); appHistory.addLast(pkg); while (appHistory.size > 6) appHistory.removeFirst() }
    }

    private val screens = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** A janela que abriu é uma tela do app (Activity), e não um painel ou aviso? */
    private fun isScreen(pkg: String, cls: String?): Boolean = !cls.isNullOrBlank() && screens.getOrPut("$pkg/$cls") {
        try { svc.packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0); true } catch (_: Exception) { false }
    }

    private fun hasIcon(pkg: String): Boolean =
        launchable.getOrPut(pkg) { try { svc.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false } }

    /** App anterior: o último app na frente antes do atual (pelos eventos); sem histórico, dois "recentes" seguidos. */
    private fun prevApp(): Boolean {
        // App ainda abrindo: o da frente é o antigo (ou nenhum) e o "anterior" saía errado. O que mandamos abrir já é o atual.
        // E uma pergunta por cima ("Permitir que o app Contatos…") não é um app: o atual é o que está embaixo dela.
        val cur = actions.justLaunched()?.takeIf { it != Actions.HOME }
            ?: waitFor(1000) { foregroundPkg() }?.takeIf { isLauncher(it) || hasIcon(it) }
            ?: synchronized(appHistory) { appHistory.lastOrNull() }
        val prev = synchronized(appHistory) { appHistory.lastOrNull { it != cur } }
        if (prev != null && actions.launchPackage(prev)) return true
        if (!actions.recents()) return false
        waitFor(1200) { foregroundPkg()?.takeIf { isLauncher(it) } }   // espera a tela de recentes abrir
        Thread.sleep(150)
        return actions.recents()
    }

    private fun exec(cmd: Cmd, fromAgent: Boolean): Pair<String, Boolean>? = when (cmd) {
        is Cmd.Again -> null
        is Cmd.Global -> global(cmd.action)
        is Cmd.Scroll -> scroll(cmd.dir, cmd.toEnd)
        is Cmd.ScrollTo -> scrollTo(cmd.target, cmd.up)
        is Cmd.Next -> next(cmd.forward, cmd.kind)
        is Cmd.Media -> media(cmd.action)
        is Cmd.Volume -> volume(cmd.mode, cmd.value)
        is Cmd.Ringer -> device.ringer(cmd.mode)?.let { it to true }
            ?: ((when (cmd.mode) { "silent" -> "Modo silencioso."; "vibrate" -> "Modo vibrar."; else -> "Som normal." }) to false)
        is Cmd.Brightness -> device.brightness(cmd.mode, cmd.value)?.let { it to true } ?: ("Brilho ajustado." to false)
        is Cmd.Rotation -> device.rotation(cmd.on)?.let { it to true }
            ?: ((if (cmd.on) "Rotação automática ligada." else "Rotação travada.") to false)
        is Cmd.Torch -> if (actions.torch(cmd.on)) ((if (cmd.on) "Lanterna ligada." else "Lanterna desligada.") to false) else null
        is Cmd.Toggle -> toggle(cmd.what, cmd.on)
        is Cmd.Info -> info(cmd.kind)
        is Cmd.Calc -> ("Dá " + CommandParser.formatNumber(cmd.value) + ".") to true
        is Cmd.Alarm -> if (actions.setAlarm(cmd.hour, cmd.minute, cmd.label))
            ("Alarme para %02d:%02d%s.".format(cmd.hour, cmd.minute, cmd.label?.let { " ($it)" } ?: "") to false) else null
        is Cmd.Timer -> if (actions.setTimer(cmd.seconds, cmd.label)) ("Timer de ${duration(cmd.seconds)}." to false) else null
        is Cmd.ShowAlarms -> if (actions.openSettings(AlarmClock.ACTION_SHOW_ALARMS)) ("" to false) else null
        is Cmd.OpenApp -> openApp(cmd.name, cmd.app, fromAgent)
        is Cmd.ShareLog -> shareLog(cmd.to, cmd.copy)
        is Cmd.CloseApp -> closeApp(cmd.name)
        is Cmd.Level -> exec(levelOf(cmd), fromAgent)
        is Cmd.Nop -> if (fromAgent) null else nop(cmd.kind)
        is Cmd.OpenUrl -> if (actions.openUri(cmd.url)) ("" to false) else null
        is Cmd.Navigate -> if (actions.openUri("google.navigation:q=" + Uri.encode(cmd.dest))) ("Rota para ${cmd.dest}." to false) else null
        is Cmd.MapSearch -> if (actions.openUri("geo:0,0?q=" + Uri.encode(cmd.q))) ("" to false) else null
        is Cmd.WebSearch -> search(cmd.q, cmd.engine)
        is Cmd.Settings -> settings(cmd.key)
        is Cmd.Tap -> tap(cmd.target, cmd.long, fromAgent)
        is Cmd.Highlight -> highlight(cmd.target)
        is Cmd.Type -> if (fromAgent && cmd.submit) null else type(cmd.text, cmd.submit, cmd.append)
        is Cmd.Field -> if (fromAgent && cmd.action == "send") null else field(cmd.action)
        is Cmd.Call -> if (fromAgent) null else call(cmd.who)
        is Cmd.Message -> if (fromAgent) null else message(cmd.who, cmd.text)
        is Cmd.Phone -> if (fromAgent) null else phone(cmd.action == "answer")
        is Cmd.Camera -> camera(cmd.selfie, cmd.shoot)
        is Cmd.Zoom -> if (actions.pinch(cmd.zoomIn)) ("" to false) else null
        is Cmd.Marks -> when (cmd.mode) {
            "numbers" -> showNumbers()
            "grid" -> { gridLevel = 0; showGrid() }
            "finer" -> { gridLevel = (gridLevel + 1).coerceAtMost(3); showGrid() }
            "coarser" -> { gridLevel = (gridLevel - 1).coerceAtLeast(-1); showGrid() }
            else -> { clearMarks(); done }
        }
        is Cmd.Number -> if (fromAgent) null else number(cmd.n, cmd.explicit, cmd.long)   // [A6b] números da tela: só o usuário
        is Cmd.MacroSet -> if (fromAgent) null else macroSet(cmd.trigger, cmd.body)
        is Cmd.MacroDel -> if (fromAgent) null else macroDel(cmd.trigger)
        is Cmd.MacroList -> macroList()
        is Cmd.Repeat -> repeat(cmd.cmd, cmd.times, fromAgent)
        is Cmd.More -> more(cmd.word, fromAgent)
        is Cmd.Undo -> undo()
        is Cmd.Help -> HELP_SHORT to true
        is Cmd.History -> History.speakable(svc) to true
        is Cmd.Dictation -> if (fromAgent) null else if (cmd.on) dictationStart() else { dictating = false; "Ditado encerrado." to false }
        is Cmd.AliasSet -> if (fromAgent) null else aliasSet(cmd.nick, cmd.target, cmd.kind)
        is Cmd.AliasDel -> if (fromAgent) null else aliasDel(cmd.nick)
    }

    // ---------- falas que não pedem nada, "aumenta" sozinho, fechar o app da frente ----------

    /** "obrigado", "beleza", "espera", "oi Jarvis": antes cada uma virava um pedido ao Claude (demora, custo e risco de ele agir). */
    private fun nop(kind: String): Pair<String, Boolean>? = when (kind) {
        "ok" -> if (expectsReply()) null else done
        "thanks" -> "De nada." to false
        "call" -> "Estou ouvindo." to false
        else -> done                       // "espera", "cala a boca": a frase nova já interrompeu o que estava em andamento
    }

    /** "aumenta"/"abaixa um pouco": o ajuste de há pouco, se foi brilho ou zoom; senão, o som (é o que se quer dizer com "aumenta"). */
    private fun levelOf(c: Cmd.Level): Cmd {
        val dir = if (c.up) "up" else "down"
        val last = lastRepeat?.takeIf { System.currentTimeMillis() - lastRepeatAt < 60_000 }
        return when {
            last is Cmd.Brightness -> Cmd.Brightness(dir, c.value)
            last is Cmd.Zoom && c.value <= 0 -> Cmd.Zoom(c.up)
            else -> Cmd.Volume(dir, c.value)
        }
    }

    /** "fecha o YouTube" com o YouTube na frente = sair dele. Outro app, aba, anúncio...: o Claude decide. */
    private fun closeApp(name: String): Pair<String, Boolean>? = if (isFront(name) && actions.home()) done else null

    private fun isFront(name: String): Boolean {
        val pkg = actions.justLaunched() ?: foregroundPkg() ?: return false    // "abre X" e logo "fecha X": X ainda está abrindo
        if (pkg == Actions.HOME) return false
        if (isLauncher(pkg)) return false
        if (actions.findApp(aliasFor(name, "app") ?: name, strict = true)?.pkg == pkg) return true
        val label = device.appLabel(pkg) ?: return false
        return CommandParser.matchScore(CommandParser.norm(name), label) >= 88
    }

    /**
     * O comando existe mesmo neste aparelho e nesta tela? (app com esse nome, item com esse nome). Usado para aceitar a
     * segunda leitura do reconhecedor; por isso nada que ligue, envie, digite, apague ou dependa de um número entra aqui.
     */
    fun surely(c: Cmd): Boolean = try {
        when (c) {
            is Cmd.OpenApp -> actions.findApp(aliasFor(c.name, "app") ?: c.name, strict = true) != null
            is Cmd.CloseApp -> isFront(c.name)
            is Cmd.Tap -> !c.long && find(c.target).firstOrNull()?.let { it.score >= 95 && Guard.sensitive(listOf(it.label), agent = true) == null } == true
            is Cmd.Global -> c.action in setOf("back", "home", "recents", "notifications", "quick_settings", "close_shade", "prev_app", "hide_keyboard")
            is Cmd.Volume -> c.value <= 0
            is Cmd.Brightness -> c.value <= 0
            is Cmd.Scroll, is Cmd.Next, is Cmd.Media, is Cmd.Info, is Cmd.Marks, is Cmd.Torch, is Cmd.Settings, is Cmd.Undo -> true
            else -> false
        }
    } catch (_: Exception) { false }

    // ---------- apelidos ----------

    private fun aliasKey(nick: String): String = CommandParser.key(nick)
        .replace(Regex("""^(?:(?:pra|para|pro|a|o|minha|meu|minhas|meus)\s+)+"""), "").trim()

    private fun aliasFor(name: String, kind: String): String? {
        val v = prefs.aliases[aliasKey(name)] ?: return null
        val k = v.substringBefore('|'); val target = v.substringAfter('|')
        return if (k == kind) target else null
    }

    private fun aliasSet(nick: String, target: String, kind: String): Pair<String, Boolean> {
        val k = aliasKey(nick)
        if (k.isEmpty() || k.length > 40) return "Não entendi o apelido." to true
        if (CommandParser.parse(nick)?.let { it !is Cmd.Number } == true) return "“$nick” já é um comando. Escolha outro apelido." to true
        val app = if (kind != "contato") actions.findApp(target, strict = kind != "app") else null
        val value: String; val msg: String
        if (app != null && kind != "contato") {
            value = "app|${app.label}"; msg = "Pronto: “$nick” abre o ${app.label}."
        } else if (kind == "app") {
            return "Não achei o app “$target”." to true
        } else {
            val list = device.findContacts(target)
            when {
                list == null -> { value = "contato|$target"; msg = "Guardei: “$nick” é $target. (Sem permissão de contatos, confiro na hora de ligar.)" }
                list.isEmpty() -> return "Não achei “$target” nos seus contatos." to true
                else -> { value = "contato|${list[0].name}"; msg = "Pronto: “$nick” é ${list[0].name}." }
            }
        }
        val m = prefs.aliases.toMutableMap(); m[k] = value; prefs.aliases = m
        JLog.i("APELIDO", "Salvo (${m.size} no total)")
        return msg to true
    }

    private fun aliasDel(nick: String): Pair<String, Boolean> {
        val m = prefs.aliases.toMutableMap()
        if (m.remove(aliasKey(nick)) == null) return "Não achei o apelido “$nick”." to true
        prefs.aliases = m
        return "Apaguei o apelido “$nick”." to true
    }

    // ---------- ditado ----------

    /** Ligado pelo comando "modo ditado": cada frase ouvida vira texto no campo (o AgentService desvia para dictate()). */
    @Volatile var dictating = false
    /** O AgentService desliga quando a voz é a do Gemini (ele reescreve a fala). */
    @Volatile var dictationAllowed = true
    private val dictUndo = ArrayDeque<String>()

    fun hasPending(): Boolean = pending?.let { System.currentTimeMillis() < it.expires } ?: false

    private fun dictationStart(): Pair<String, Boolean> {
        if (!dictationAllowed) return "O ditado funciona com a voz do aparelho (modo clássico)." to true
        val f = focusedEditable() ?: return "Toque no campo onde quer escrever e diga de novo “modo ditado”." to true
        if (f.isPassword) return "Não faço ditado em campo de senha." to true
        dictUndo.clear(); dictating = true
        return "Ditado ligado. Pode falar; diga “fim do ditado” para sair." to true
    }

    private fun currentText(f: AccessibilityNodeInfo): String =
        if (Build.VERSION.SDK_INT >= 26 && f.isShowingHintText) "" else f.text?.toString().orEmpty()

    private fun setText(f: AccessibilityNodeInfo, text: String, cursor: Int = -1): Boolean {
        val ok = f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        if (ok && cursor in 0..text.length && cursor != text.length) {
            f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            })
        }
        return ok
    }

    /** Uma frase no modo ditado. Devolve (mensagem, falar). Sai do ditado quando for o caso. */
    fun dictate(spoken: String): Pair<String, Boolean> {
        val f = focusedEditable()
        if (f == null) { dictating = false; return "Perdi o campo de texto; saí do ditado." to true }
        if (f.isPassword) { dictating = false; return "Campo de senha: saí do ditado." to true }
        val cur = currentText(f)
        fun keep(new: String, cursor: Int = -1) { lastTypedAt = System.currentTimeMillis(); dictUndo.addLast(cur); while (dictUndo.size > 30) dictUndo.removeFirst(); setText(f, new, cursor) }
        when (Dictation.edit(spoken)) {
            Dictation.Edit.Exit -> { dictating = false; return "Ditado encerrado." to false }
            Dictation.Edit.Send -> {
                val send = { dictating = false; if (pressSend()) "Enviado." to false else "Não achei o botão de enviar; o texto ficou no campo." to true }
                if (!prefs.confirmSensitive) return send()
                val preview = cur.trim().let { if (it.length > 60) it.take(57) + "…" else it }
                return confirm("Envio “$preview”?") { send() }
            }
            Dictation.Edit.DeleteWord -> keep(Dictation.deleteLastWord(cur))
            Dictation.Edit.DeleteSentence -> keep(Dictation.deleteLastSentence(cur))
            Dictation.Edit.DeleteAll -> keep("")
            Dictation.Edit.Undo -> dictUndo.removeLastOrNull()?.let { setText(f, it) } ?: return "Nada para desfazer no ditado." to true
            null -> {
                val piece = Dictation.transform(spoken)
                if (piece.isBlank()) return done
                val (txt, cursor) = Dictation.insert(cur, f.textSelectionStart, f.textSelectionEnd, piece)
                keep(txt, cursor)
            }
        }
        return done
    }

    // ---------- atalhos do usuário ----------

    /** Se a frase é um atalho salvo, devolve o comando que ele representa. */
    fun expandMacro(raw: String): String? = prefs.macros[CommandParser.key(raw)]

    /**
     * A frase iria direto para o Claude (nada local a fazer)? Usado pelo início antecipado: só começa no Claude antes do
     * fim da frase o que não é comando local, sequência local, atalho, resposta pendente nem número na tela.
     */
    fun goesToClaude(raw: String): Boolean = try {
        !hasPending() && !marksOn() && !dictating && expandMacro(raw) == null &&
                (CommandParser.parse(raw).let { it == null || (it is Cmd.CloseApp && !isFront(it.name)) }) && CommandParser.parseSequence(raw) == null
    } catch (_: Exception) { false }

    private fun macroSet(trigger: String, body: String): Pair<String, Boolean> {
        val k = CommandParser.key(trigger)
        if (k.isEmpty() || k.length > 60) return "Não entendi a frase do atalho." to true
        if (CommandParser.reservedTrigger(trigger) != null)
            return "“$trigger” já é um comando do Jarvis. Escolha outra frase." to true
        val m = prefs.macros.toMutableMap()
        val existed = m.containsKey(k)
        m[k] = body.trim()
        if (m.size > 60) return "Já são 60 atalhos; apague algum antes." to true
        prefs.macros = m
        JLog.i("ATALHO", (if (existed) "Atualizado" else "Criado") + " (${m.size} no total)")
        return "Pronto: quando você disser “$trigger”, eu faço “${body.take(80)}”." to true
    }

    private fun macroDel(trigger: String): Pair<String, Boolean> {
        val m = prefs.macros.toMutableMap()
        val k = CommandParser.key(trigger)
        val hit = m.keys.firstOrNull { it == k } ?: m.keys.maxByOrNull { CommandParser.matchScore(k, it) }?.takeIf { CommandParser.matchScore(k, it) >= 78 }
            ?: return "Não achei o atalho “$trigger”." to true
        m.remove(hit); prefs.macros = m
        return "Apaguei o atalho “$hit”." to true
    }

    private fun macroList(): Pair<String, Boolean> {
        val m = prefs.macros
        if (m.isEmpty()) return "Você ainda não tem atalhos. Diga, por exemplo: quando eu disser bom dia, abre o Spotify." to true
        return ("Seus atalhos: " + m.entries.take(8).joinToString("; ") { "“${it.key}”: ${it.value.take(40)}" } +
                (if (m.size > 8) "; e mais ${m.size - 8}." else ".")) to true
    }

    private val done = "" to false

    // ---------- sistema ----------

    private fun global(a: String): Pair<String, Boolean>? {
        val ok = when (a) {
            "back" -> actions.back()
            "home" -> actions.home()
            "recents" -> actions.recents()
            "notifications" -> actions.notifications()
            "close_shade" -> actions.dismissShade() || !actions.shadeOpen()      // já fechado: nada a fazer (nem o Claude)
            "quick_settings" -> actions.quickSettings()
            "lock" -> actions.global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            "screenshot" -> { clearMarks(); hideOverlay(); Thread.sleep(250); actions.takeScreenshotToGallery() }
            "split" -> actions.global(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            "power" -> actions.global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            "prev_app" -> prevApp()
            "close_all" -> return closeAll()
            "hide_keyboard" -> svc.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } && actions.back()
            "clear_notifications" -> {
                actions.notifications(); Thread.sleep(700)
                val h = listOf("limpar tudo", "limpar", "apagar tudo", "clear all").firstNotNullOfOrNull { t -> pick(find(t))?.takeIf { it.score >= 88 } }
                if (h != null) { actions.tapNode(h.node); true } else { dismissShade(); false }
            }
            else -> false
        }
        return if (ok) done else null
    }

    private fun closeAll(): Pair<String, Boolean>? {
        if (!actions.recents()) return null
        val names = listOf("fechar tudo", "fechar todos", "limpar tudo", "close all", "clear all")
        val h = waitFor(1500, 150) { names.firstNotNullOfOrNull { t -> pick(find(t))?.takeIf { it.score >= 88 } } }
            ?: return null // a tela de recentes fica aberta e o Claude resolve
        return if (actions.tapNode(h.node)) "Apps fechados." to false else null
    }

    private fun dismissShade() { actions.dismissShade(); Thread.sleep(250) }

    // ---------- rolagem e gestos ----------

    private fun scroll(dir: String, toEnd: Boolean): Pair<String, Boolean> {
        if (!toEnd) {
            val t0 = SystemClock.uptimeMillis()
            actions.swipeOrColumn(dir)
            // "mais" no fim da lista: sem aviso parecia que o Jarvis não tinha ouvido
            return if ((dir == "down" || dir == "up") && actions.ended(dir, t0)) "Já está no ${if (dir == "down") "fim" else "topo"}." to false else done
        }
        if (dir != "down" && dir != "up") { repeat(8) { actions.swipe(dir) }; return done }
        // a lista do meio da tela que ainda anda; na tela de duas colunas, se a do meio já acabou, a outra
        val node = actions.scrollables(dir).firstOrNull()
        if (node == null) {
            // app que não diz o que rola (jogo, mapa); na tela inicial não: o deslize abriria as notificações ou a lista de apps
            if (biggestScrollable() == null && foregroundPkg()?.let { isLauncher(it) } != true) repeat(8) { actions.swipe(dir) }
            return done                                                          // senão: já está no fim (ou no topo)
        }
        actions.scrollToEnd(node, dir)
        return done
    }

    /** "desce até X": procura na tela; não achou, rola TODAS as colunas que ainda andam e procura de novo. */
    private fun scrollTo(target: String, up: Boolean): Pair<String, Boolean> {
        val dir = if (up) "up" else "down"
        var lists = false
        for (i in 0..24) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            pick(find(target, listsOnly = true))?.takeIf { it.score >= 75 }?.let { h ->
                ui.highlight(h.rect, h.label)
                return done
            }
            val cols = actions.scrollables(dir)
            if (cols.isEmpty()) {
                if (lists || i >= 12) break                                      // as listas acabaram
                actions.swipe(dir)                                               // app que não diz o que rola
            } else {
                lists = true
                if (cols.map { actions.scrollNode(it, dir) }.none { it }) break
            }
            Thread.sleep(350)
        }
        return "Não achei “$target” rolando a tela." to true
    }

    private fun next(forward: Boolean, kind: String): Pair<String, Boolean> {
        val pkg = foregroundPkg()
        val shortVideo = pkg in SHORT_VIDEO
        when {
            kind == "video" || (kind == "auto" && shortVideo) -> actions.swipe(if (forward) "down" else "up")
            kind == "auto" && device.musicActive -> return media(if (forward) "next" else "previous")
            else -> actions.swipe(if (forward) "right" else "left")
        }
        return done
    }

    private fun media(a: String): Pair<String, Boolean> {
        device.mediaKey(when (a) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        })
        return done
    }

    /** Volume atual da mídia em % (0–100). */
    private fun volNow(): Int = try {
        val am = svc.getSystemService(android.media.AudioManager::class.java)
        val s = android.media.AudioManager.STREAM_MUSIC
        Math.round(am.getStreamVolume(s) * 100f / am.getStreamMaxVolume(s).coerceAtLeast(1))
    } catch (_: Exception) { 50 }

    private fun volume(mode: String, value: Int): Pair<String, Boolean> {
        val am = svc.getSystemService(android.media.AudioManager::class.java)
        val s = android.media.AudioManager.STREAM_MUSIC
        val antes = try { am.getStreamVolume(s) } catch (_: Exception) { -1 }
        when (mode) {
            "up" -> if (value > 0) device.volumePercent((volNow() + value).coerceIn(0, 100)) else device.volumeStep(true)
            "down" -> if (value > 0) device.volumePercent((volNow() - value).coerceIn(0, 100)) else device.volumeStep(false)
            "max" -> device.volumePercent(100)
            "min" -> device.volumePercent(7)
            "mute" -> device.mute(true)
            "unmute" -> device.mute(false)
            else -> device.volumePercent(value)
        }
        // Android 17 ("background audio hardening"): sem atividade visível nem serviço em primeiro plano a mudança de
        // volume é ignorada EM SILÊNCIO. Confere e não mente.
        if (android.os.Build.VERSION.SDK_INT >= 37 && !MicService.running && antes >= 0 && mode != "mute" && mode != "unmute") {
            Thread.sleep(150)
            val max = am.getStreamMaxVolume(s)
            val alvo = when (mode) {
                "up" -> minOf(max, antes + 1); "down" -> maxOf(0, antes - 1)
                "max" -> max; "min" -> Math.round(0.07f * max)
                else -> Math.round(value.coerceIn(0, 100) / 100f * max)
            }
            if (alvo != antes && am.getStreamVolume(s) == antes) {
                JLog.i("LOCAL", "Volume ignorado pelo sistema (Android 17 sem escuta ligada)")
                return "O Android não deixou mudar o volume com a escuta desligada. Toque na bolha e repita." to true
            }
        }
        return (if (mode == "set") "Volume em $value%." else "") to false
    }

    // ---------- liga/desliga pelo painel rápido ----------

    private fun toggle(what: String, on: Boolean): Pair<String, Boolean>? {
        val nice = NICE[what] ?: what
        val word = if (on) "ligado" else "desligado"
        if (what == "dnd" && device.dnd(on)) return "$nice $word." to false
        val names = QS_NAMES[what] ?: return null
        // O próprio Android diz como está: já do jeito pedido, nem abre o painel.
        if (device.switchState(what) == on) return "$nice já está $word." to true
        actions.quickSettings()
        var closed = false
        var popup = false             // o botão abriu uma janelinha própria (ver innerSwitch)
        fun close() { closed = true; if (popup) { actions.back(); Thread.sleep(250) }; dismissShade() }
        try {
            // Sonda o painel enquanto ele abre (antes: 850 ms fixos). Não está na 1ª página: rola o PRÓPRIO painel
            // (antes: deslize no meio da tela, que no tablet pode cair na barra de brilho ou no player).
            var scan: QsScan? = null
            var tile: AccessibilityNodeInfo? = null
            val t0 = SystemClock.uptimeMillis()
            var lastCount = -1
            var again = false
            while (true) {
                val s = scanQs(names); scan = s
                if (s.tile != null) { tile = s.tile; break }
                val elapsed = SystemClock.uptimeMillis() - t0
                // painel já aberto e parado (mesma quantidade de botões) e o pedido não está nesta página
                if (elapsed >= 450 && s.toggleCount >= 4 && s.toggleCount == lastCount) break
                // o Android às vezes ignora o pedido (o painel ainda estava fechando): pede de novo, uma vez
                if (!again && s.toggleCount == 0 && elapsed >= 1200 && !actions.shadeOpen()) { again = true; actions.quickSettings() }
                if (elapsed >= (if (s.toggleCount == 0) 3000 else 1500)) break      // sem botão nenhum, ele ainda está abrindo
                lastCount = s.toggleCount
                Thread.sleep(100)
            }
            val pager = scan?.pager
            if (tile == null && pager != null) {
                if (nextQsPage(pager, scan?.pagerRect)) tile = waitFor(1000) { scanQs(names).tile }
                // O painel às vezes abre na página em que ficou da última vez: olha também as de trás.
                var turns = 0
                while (tile == null && turns++ < 4 && pager.refresh() && actions.canScroll(pager, "left") && actions.scrollNode(pager, "left")) {
                    Thread.sleep(300)
                    tile = waitFor(700) { scanQs(names).tile }
                }
            }
            val found = tile
            val before = found?.let { stateOf(it) }
            if (found == null || before == null) {
                JLog.i("LOCAL", "Painel rápido: ${if (found == null) "não achei" else "não sei o estado de"} $nice entre ${scan?.seen} (${SystemClock.uptimeMillis() - t0} ms)")
                close(); openSettingsFor(what)
                return null // o Claude termina na tela de configurações
            }
            fun shown(): Boolean? = if (found.refresh()) stateOf(found) else null
            // Vale o que o Android diz: o botão pode estar atrasado, e no Wi-Fi às vezes só desconecta e já aparece desligado.
            // No Bluetooth e no modo escuro, que levam um tempo para mudar, vale também o que o botão mostra.
            fun state(): Boolean? = device.switchState(what).let { if (it == on || it != null && what != "bluetooth" && what != "dark") it else shown() }
            // Em alguns aparelhos (Android 16) o botão só abre uma janelinha, e a chave de verdade está nela: "Usar Bluetooth".
            fun innerSwitch(): AccessibilityNodeInfo? {
                val want = names + names.flatMap { listOf("Usar $it", "Usar o $it", "Use $it") }
                var hit: AccessibilityNodeInfo? = null
                walkAll(onlyPkg = "com.android.systemui") { n, _ ->
                    if (hit == null && n.windowId != found.windowId && (n.isCheckable || !stateDesc(n).isNullOrBlank()) &&
                        ToggleMatch.score(want, *(labelsOf(n) + childText(n)).toTypedArray()) >= 100) hit = n
                }
                return hit
            }
            fun waitNew(): Boolean? {
                var end = SystemClock.uptimeMillis() + 2000
                while (true) {
                    val s = state()
                    if (s == on || SystemClock.uptimeMillis() >= end) return s
                    if (!popup) innerSwitch()?.let { sw ->
                        popup = true; end = SystemClock.uptimeMillis() + 3000
                        JLog.i("LOCAL", "Painel rápido: $nice abriu uma janelinha; uso a chave dela")
                        if (stateOf(sw) != on && !sw.performAction(AccessibilityNodeInfo.ACTION_CLICK)) actions.tapNode(sw)
                    }
                    Thread.sleep(100)
                }
            }
            if (before == on) {
                val sure = state() == on          // antes de fechar: depois o botão some
                close()
                if (sure) return "$nice já está $word." to true
                openSettingsFor(what)
                return null
            }
            if (!found.performAction(AccessibilityNodeInfo.ACTION_CLICK)) actions.tapNode(found)
            // Alguns botões passam por "ligando…": espera o estado novo (até 2 s) em vez de 800 ms fixos.
            var after = waitNew()
            if (after != on && !popup && shown() == before) {
                // Nem começou a mudar: o painel ignorou o clique da acessibilidade. Um toque de verdade, uma vez só.
                JLog.i("LOCAL", "Painel rápido: $nice não reagiu ao clique; toco nele")
                val r = Rect().also { found.getBoundsInScreen(it) }
                if (!r.isEmpty && actions.tapXY(r.exactCenterX(), r.exactCenterY())) after = waitNew()
            }
            close()
            if (after == on) return "$nice $word." to false
            openSettingsFor(what)
            return null
        } finally {
            if (!closed) actions.dismissShade()   // interrompido ("para", outro comando): não deixa o painel aberto
        }
    }

    private class QsScan(val tile: AccessibilityNodeInfo?, val pager: AccessibilityNodeInfo?, val pagerRect: Rect?, val toggleCount: Int, val seen: List<String>)

    /**
     * Uma varredura do painel rápido: o botão pedido (casamento ESTRITO: "Roteador Wi‑Fi", "Chamadas Wi‑Fi" e
     * "Economia de dados" não casam mais) e o contêiner rolável que contém os botões (para ir à página seguinte).
     */
    private fun scanQs(names: List<String>): QsScan {
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        val toggles = ArrayList<Rect>()
        val scrollables = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        val seen = ArrayList<String>()
        walkAll(onlyPkg = "com.android.systemui") { n, _ ->
            if (n.isScrollable) scrollables.add(n to Rect().also { n.getBoundsInScreen(it) })
            val labels = labelsOf(n)
            val child = if (labels.isEmpty()) childText(n) else ""
            // botão liga/desliga: marcável, com estado ("Ligado"), ou clicável com o estado escrito no rótulo
            val looksToggle = n.isCheckable || !stateDesc(n).isNullOrBlank() ||
                    (n.isClickable && ToggleMatch.stateFromText(labels.joinToString(" ") + " " + child) != null)
            if (!looksToggle) return@walkAll
            toggles.add(Rect().also { n.getBoundsInScreen(it) })
            // para o registro: só o nome do botão ("Wi-Fi, MinhaRede, Ligado" traz a rede de casa)
            if (seen.size < 24) seen.add((labels.firstOrNull() ?: child).substringBefore(',').trim().take(28))
            val sc = ToggleMatch.score(names, *(labels + child).toTypedArray())
            if (sc >= 90 && sc > bestScore) { best = n; bestScore = sc }
        }
        // o que rola e tem os botões dentro; na última página pode haver um só
        val pager = scrollables.filter { (n, r) -> toggles.count { r.contains(it) }.let { it >= 2 || it == 1 && n.className?.contains("Pager") == true } }
            .minByOrNull { (_, r) -> r.width().toLong() * r.height() }
        return QsScan(best, pager?.first, pager?.second, toggles.size, seen)
    }

    private fun nextQsPage(pager: AccessibilityNodeInfo, r: Rect?): Boolean {
        if (actions.scrollNode(pager, "right")) { Thread.sleep(300); return true }
        if (r != null && r.width() > 100 && r.height() > 100 && actions.swipeIn(r, "right")) { Thread.sleep(400); return true }
        return false
    }

    private fun stateDesc(n: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 30) n.stateDescription?.toString() else null

    /** Estado do botão: marcado/desmarcado; senão a descrição de estado ("Ligado"); senão o que o rótulo diz por último. */
    private fun stateOf(n: AccessibilityNodeInfo): Boolean? {
        if (n.isCheckable) return n.isChecked
        ToggleMatch.stateFromText(stateDesc(n))?.let { return it }
        return ToggleMatch.stateFromText(listOfNotNull(n.contentDescription?.toString(), n.text?.toString()).joinToString(" ") + " " + childText(n))
    }

    private fun childText(n: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            c.text?.let { sb.append(it).append(' ') }
            c.contentDescription?.let { sb.append(it).append(' ') }
        }
        return sb.toString()
    }

    private fun openSettingsFor(what: String) {
        actions.openSettings(when (what) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "data" -> Settings.ACTION_DATA_USAGE_SETTINGS
            "saver" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "dnd" -> "android.settings.ZEN_MODE_SETTINGS"
            else -> Settings.ACTION_DISPLAY_SETTINGS
        })
        Thread.sleep(900)
    }

    // ---------- informações ----------

    private fun info(kind: String): Pair<String, Boolean> = when (kind) {
        "time" -> device.timeText()
        "date" -> device.dateText()
        "battery" -> device.batteryText()
        "storage" -> device.storageText()
        "network" -> device.networkText()
        "android" -> device.androidText()
        else -> device.appLabel(foregroundPkg())?.let { "Você está no $it." } ?: "Não consegui ver qual app está aberto."
    } to true

    // ---------- apps, buscas e configurações ----------

    private fun openApp(said: String, isApp: Boolean, fromAgent: Boolean): Pair<String, Boolean>? {
        val name = aliasFor(said, "app") ?: said
        actions.findApp(name, strict = true)?.let { if (actions.launch(it)) return done }
        // "abre o app da Claro": disse que é um app, então não é o item da tela que tem esse nome
        if (isApp) actions.findApp(name, strict = false)?.let { if (actions.launch(it)) return done }
        // Algo na tela com esse nome ("abre a conversa da Maria", "abre o anúncio de 64,99"):
        // passa por tap(), então "abre o Pagar" pede confirmação como "toca em Pagar".
        if (pick(find(name))?.takeIf { it.score >= 75 } != null) tap(name, false, fromAgent)?.let { return it }
        if (name.trim().split(' ').size <= 2) actions.findApp(name, strict = false)?.let { if (actions.launch(it)) return done }
        return null
    }

    /** "compartilha o log", "manda o log pro Claude", "copia o log". App que não existe aqui ("pro Pedro") → o Claude resolve. */
    private fun shareLog(to: String?, copy: Boolean): Pair<String, Boolean>? {
        if (copy) { LogShare.copy(svc); return "Log copiado. É só colar." to false }
        val pkg = to?.let { (actions.findApp(aliasFor(it, "app") ?: it, strict = true) ?: return null).pkg }
        return if (LogShare.send(svc, pkg)) ("" to false) else null
    }

    private fun search(q: String, engine: String): Pair<String, Boolean>? {
        val enc = Uri.encode(q)
        return when (engine) {
            "google" -> if (actions.openUri("https://www.google.com/search?q=$enc")) done else null
            "youtube" -> if (actions.openUri("https://www.youtube.com/results?search_query=$enc")) done else null
            "spotify" -> if (actions.openUri("spotify:search:$enc")) done else null
            else -> smartSearch(q)
        }
    }

    /** "pesquisa X": usa a busca do app aberto; na tela inicial, pesquisa no Google. */
    private fun smartSearch(q: String): Pair<String, Boolean>? {
        val query = q.replace(Regex("""^(?:o|a|os|as|por|sobre)\s+""", RegexOption.IGNORE_CASE), "")
        val pkg = foregroundPkg()
        if (pkg != null && !isLauncher(pkg) && actions.justLaunched() != Actions.HOME) {   // "tela inicial" e logo "pesquisa X": é no Google
            searchField()?.let { actions.typeText(it, query, true); return done }
            for (t in listOf("pesquisar", "buscar", "pesquisa", "procurar", "search")) {
                val h = pick(find(t))?.takeIf { it.score >= 88 } ?: continue
                actions.tapNode(h.node); Thread.sleep(800)
                searchField()?.let { actions.typeText(it, query, true); return done }
                break
            }
            return null // o app aberto não tem busca óbvia: o Claude decide
        }
        return if (actions.openUri("https://www.google.com/search?q=" + Uri.encode(query))) done else null
    }

    private fun settings(key: String): Pair<String, Boolean>? {
        val action = when (key) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "data" -> Settings.ACTION_DATA_USAGE_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "date" -> Settings.ACTION_DATE_SETTINGS
            "language" -> Settings.ACTION_LOCALE_SETTINGS
            "dnd" -> "android.settings.ZEN_MODE_SETTINGS"
            "notifications" -> "android.settings.NOTIFICATION_SETTINGS"
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "network" -> Settings.ACTION_WIRELESS_SETTINGS
            "about" -> Settings.ACTION_DEVICE_INFO_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return if (actions.openSettings(action) || actions.openSettings(Settings.ACTION_SETTINGS)) done else null
    }

    // ---------- tocar, destacar, digitar ----------

    private fun tap(target: String, long: Boolean, fromAgent: Boolean): Pair<String, Boolean>? {
        if (marksOn() && !fromAgent) {   // [A6b] números da tela: só o usuário
            val n = CommandParser.cleanTarget(target).let { t -> if (t.split(' ').all { w -> w.all(Char::isDigit) }) t.replace(" ", "").toIntOrNull() else CommandParser.parseNumber(t).takeIf { _ -> t.split(' ').all { w -> CommandParser.isNumberWord(w) } } }
            if (n != null) return number(n, explicit = true, long = long)
            clearMarks()
        }
        var hits = find(target)
        if (hits.isEmpty() && !fromAgent) hits = whenOpen(navBefore) { find(target).takeIf { it.isNotEmpty() } } ?: hits
        val h = pick(hits) ?: return if (fromAgent) null else askWhich(hits)
        // [A6b] Lista única de rótulos (Guard). Pedido do modelo (quick) é conferido antes pelo GuardGate.
        if (!fromAgent && prefs.confirmSensitive) Guard.sensitive(listOf(h.label), agent = false)?.let { hit ->
            val pkg = foregroundPkg()
            val asked = CommandParser.norm(h.label)
            return confirm("Confirma tocar em “${h.label.take(40)}”?", strict = Guard.isStrict(hit.cat), stillValid = { foregroundPkg() == pkg }) {
                // O "sim" pode chegar depois: só toca se for o MESMO item, visível e no mesmo lugar.
                val r0 = Rect(h.rect)
                val same = actions.fresh(h.node) && Rect().also { h.node.getBoundsInScreen(it) }.let { Rect.intersects(it, r0) } &&
                        labelsOf(h.node).any { CommandParser.norm(it) == asked }
                if (same) doTap(h, long) else "A tela mudou; não toquei em “${h.label.take(40)}”." to true
            }
        }
        return doTap(h, long)
    }

    /** Vários itens com o mesmo nome: numera só eles e pergunta qual (depois é só dizer o número ou "o segundo"). */
    private fun askWhich(hits: List<Hit>): Pair<String, Boolean>? {
        val top = hits.firstOrNull()?.score ?: return null
        if (top < 75) return null
        val cands = ArrayList<Hit>()
        for (h in hits) {
            if (h.score < top) break
            if (cands.none { Rect.intersects(it.rect, h.rect) }) cands.add(h)
            if (cands.size == 9) break
        }
        if (cands.size < 2) return null
        val row = (28 * svc.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val sorted = cands.sortedWith(compareBy<Hit> { it.rect.top / row }.thenBy { it.rect.left })
        setMarks(sorted.mapIndexed { i, h -> Mark(i + 1, h.node, h.rect) }, grid = false)
        return "Achei ${sorted.size}. Qual deles? Diga o número." to true
    }

    private fun doTap(h: Hit, long: Boolean): Pair<String, Boolean> {
        ui.clearHighlight()
        ui.tapPulse(h.rect.exactCenterX(), h.rect.exactCenterY())
        if (if (long) actions.longPressNode(h.node) else actions.tapNode(h.node)) return "Toquei em “${h.label.take(40)}”." to false
        return (if (!h.node.isEnabled) "“${h.label.take(40)}” está desativado." else "Não consegui tocar em “${h.label.take(40)}”.") to true
    }

    private fun highlight(target: String): Pair<String, Boolean>? {
        val h = pick(find(target)) ?: return null
        ui.highlight(h.rect, h.label.take(40))
        return "Está aqui." to true
    }

    /** Hora da última digitação/ditado/colagem feita pelo Jarvis (para "envia" sozinho). */
    @Volatile private var lastTypedAt = 0L

    private fun type(text: String, submit: Boolean, append: Boolean): Pair<String, Boolean>? {
        lastTypedAt = System.currentTimeMillis()
        Guard.forbiddenText(text)?.let { throw Guard.Blocked(it) }          // senha/cartão ditado nunca vai para a nuvem
        val f = whenOpen(navBefore) { focusedEditable() } ?: return "Toque no campo onde quer escrever e diga de novo." to true
        if (f.isPassword || NodeGuard.isSecretField(f)) throw Guard.Blocked(Guard.SECRET_FIELD_MSG)
        val cur = currentText(f)
        // Tela que ainda está abrindo aceita o texto e não guarda, ou guarda e apaga logo depois: confere e escreve de novo.
        val justOpened = SystemClock.uptimeMillis() - lastWindowChangeAt() < 4_000
        fun kept() = !f.refresh() || currentText(f) != cur
        fun write(put: () -> Boolean): Boolean {
            repeat(4) {
                put()
                if (waitFor(300, 60) { if (kept()) true else null } == true) {
                    if (!justOpened) return true
                    Thread.sleep(300)
                    if (kept()) return true
                }
            }
            JLog.i("LOCAL", "O campo não guardou o texto")
            return false
        }
        if (cur.isEmpty()) { if (!write { actions.typeText(f, text, false) }) return null }
        else {
            // escreve onde está o cursor (ou no fim), sem apagar o que já estava no campo
            val start = if (append) cur.length else f.textSelectionStart
            val end = if (append) cur.length else f.textSelectionEnd
            val atEnd = start < 0 || start >= cur.trimEnd(' ').length
            val piece = if (atEnd) LiveText.glue(cur, text) else text
            val (txt, cursor) = if (piece.startsWith(".")) cur.trimEnd(' ').let { Dictation.insert(it, it.length, it.length, piece) }
                                else Dictation.insert(cur, start, end, piece)
            if (!write { setText(f, txt, cursor) }) return null
        }
        if (submit) { Thread.sleep(250); if (!pressSend()) enter(f) }
        return done
    }

    private fun field(a: String): Pair<String, Boolean>? {
        if (a == "send") {
            // "envia"/"manda" sozinho só manda direto se você acabou de escrever; senão o rascunho pode ser velho: pergunta.
            if (System.currentTimeMillis() - lastTypedAt < 60_000 || !prefs.confirmSensitive) return if (pressSend()) done else null
            val draft = focusedEditable()?.let { currentText(it).trim() }.orEmpty()
            if (draft.isEmpty()) return if (pressSend()) done else null
            val preview = if (draft.length > 60) draft.take(57) + "…" else draft
            return confirm("Envio o que está escrito: “$preview”?") { if (pressSend()) "Enviado." to false else "Não achei o botão de enviar." to true }
        }
        val f = focusedEditable() ?: return null
        if (a in TEXT_EDITS) return editText(f, a)
        val len = f.text?.length ?: 0
        val ok = when (a) {
            "paste" -> { f.performAction(AccessibilityNodeInfo.ACTION_FOCUS); f.performAction(AccessibilityNodeInfo.ACTION_PASTE) }
            "select_all" -> f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
            })
            "clear" -> f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            })
            else -> enter(f)
        }
        return if (ok) done else null
    }

    /**
     * "apaga tudo", "apaga a última palavra", "copia", "recorta", "nova linha": só com o cursor num campo que tem texto (menos a
     * nova linha). Fora disso devolve null e o Claude decide ("apaga tudo" numa lista de fotos é outra coisa).
     */
    private fun editText(f: AccessibilityNodeInfo, a: String): Pair<String, Boolean>? {
        if (!f.isFocused || f.isPassword || NodeGuard.isSecretField(f)) return null
        val cur = currentText(f)
        val sel = f.textSelectionStart in 0 until maxOf(0, f.textSelectionEnd)
        fun act(id: Int): Pair<String, Boolean>? = if (f.performAction(id)) done else null
        fun all(): Boolean = f.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cur.length)
        })
        if (a == "newline") {
            if (!f.isMultiLine) return null
            val (txt, cursor) = Dictation.insert(cur, f.textSelectionStart, f.textSelectionEnd, "\n")
            return if (setText(f, txt, cursor)) { lastTypedAt = System.currentTimeMillis(); done } else null
        }
        if (cur.isEmpty()) return null
        return when (a) {
            "clear_all" -> if (setText(f, "")) done else null
            "del_word" -> if (setText(f, Dictation.deleteLastWord(cur))) done else null
            "del_sentence" -> if (setText(f, Dictation.deleteLastSentence(cur))) done else null
            "copy" -> if (sel) act(AccessibilityNodeInfo.ACTION_COPY)?.let { "Copiado." to false } else null
            "copy_all" -> if (all()) act(AccessibilityNodeInfo.ACTION_COPY)?.let { "Copiado." to false } else null
            "cut" -> if (sel) act(AccessibilityNodeInfo.ACTION_CUT) else null
            else -> null
        }
    }

    private fun enter(f: AccessibilityNodeInfo): Boolean =
        f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    /** Aperta o botão de enviar da conversa aberta (WhatsApp, Mensagens...). */
    private fun pressSend(only: List<String>? = null): Boolean {
        // Só no app pedido ou, sem pedido, no app ATIVO: na tela dividida, "Enviar" do outro app (e-mail) não conta.
        val onlyPkgs = only ?: foregroundPkg()?.let { listOf(it) }
        val root = svc.rootInActiveWindow
        if (root != null && (onlyPkgs == null || root.packageName?.toString() in onlyPkgs)) for (id in SEND_IDS) {
            root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser && it.isEnabled }?.let {
                val r = Rect(); it.getBoundsInScreen(r); ui.tapPulse(r.exactCenterX(), r.exactCenterY())
                return actions.tapNode(it)
            }
        }
        for (t in listOf("enviar", "enviar mensagem", "send")) {
            pick(find(t))?.takeIf { it.score >= 88 && it.node.isEnabled && (onlyPkgs == null || it.node.packageName?.toString() in onlyPkgs) }?.let {
                ui.clearHighlight(); ui.tapPulse(it.rect.exactCenterX(), it.rect.exactCenterY())
                return actions.tapNode(it.node)
            }
        }
        return false
    }

    // ---------- contatos ----------

    private fun call(whoSaid: String): Pair<String, Boolean>? {
        val who = aliasFor(whoSaid, "contato") ?: whoSaid
        val list = device.findContacts(who) ?: return null // sem permissão de contatos: o Claude usa o app Telefone
        if (list.isEmpty()) return "Não achei “$who” nos seus contatos." to true
        if (list.map { it.name }.distinct().size > 1) {
            val opts = list.take(4)
            return choose("Qual deles: ${opts.joinToString(", ") { it.name }}?", opts, { it.name }) { doCall(it) }
        }
        val c = list[0]
        return if (prefs.confirmSensitive) confirm("Ligo para ${c.name}?") { doCall(c) } else doCall(c)
    }

    private fun doCall(c: Device.Contact): Pair<String, Boolean> =
        if (device.call(c.number)) "Ligando para ${c.name}." to false
        else "Abri o discador com o número de ${c.name}; toque em ligar. (Para ligar direto, libere a permissão de ligação no app Jarvis.)" to true

    private fun message(who: String, text: String): Pair<String, Boolean>? {
        var t = text.trim().replace(Regex("""^que\s+""", RegexOption.IGNORE_CASE), "").trim()
        if (t.isEmpty() || Regex("""^se\s""").containsMatchIn(CommandParser.norm(t))) return null // pergunta indireta: o Claude reescreve
        t = t.replaceFirstChar { it.uppercase() }
        val list = device.findContacts(aliasFor(who, "contato") ?: who) ?: return null
        if (list.isEmpty()) return null // o Claude procura dentro do WhatsApp
        if (list.map { it.name }.distinct().size > 1) {
            val opts = list.take(4)
            return choose("Para qual: ${opts.joinToString(", ") { it.name }}?", opts, { it.name }) { sendWhats(it, t, ask = false) }
        }
        return sendWhats(list[0], t, ask = prefs.confirmSensitive)
    }

    private fun sendWhats(c: Device.Contact, text: String, ask: Boolean): Pair<String, Boolean> {
        if (!device.openWhatsapp(c.number, text)) return "Não consegui abrir o WhatsApp para ${c.name}." to true
        // Só segue com o WhatsApp NA FRENTE (antes, depois de 2,2 s fixos, "Enviar" podia ser o botão do app anterior).
        if (waitFor(6000) { foregroundPkg()?.takeIf { it in Device.WHATSAPP } } == null)
            return "O WhatsApp não abriu a conversa com ${c.name}." to true
        val send = {
            // Na hora de enviar (o "sim" pode vir até o fim do prazo): ainda é a conversa certa, com o texto no campo?
            if (waitFor(4000) { whatsReady(c.name, text).takeIf { it } } != true)
                "A conversa com ${c.name} não está mais aberta com a mensagem pronta; não enviei." to true
            else if (waitFor(3000) { pressSend(Device.WHATSAPP).takeIf { it } } == true) "Enviado para ${c.name}." to false
            else "Abri a conversa com ${c.name} e a mensagem pronta, mas não achei o botão de enviar." to true
        }
        // Se o usuário saiu do WhatsApp antes de responder, o "sim" não aperta o Enviar de outra tela.
        return if (ask) confirm("Mando “$text” para ${c.name}?", stillValid = { foregroundPkg() in WHATSAPP }) { send() } else send()
    }

    /** Repete check() até devolver algo não nulo ou o prazo acabar. */
    private fun <T> waitFor(ms: Long, check: () -> T?): T? {
        val end = System.currentTimeMillis() + ms
        while (true) {
            try { check()?.let { return it } } catch (_: Exception) {}
            if (System.currentTimeMillis() >= end) return null
            Thread.sleep(150)
        }
    }

    /** WhatsApp na frente, nome do contato na tela e o campo de mensagem com exatamente o texto pedido. */
    private fun whatsReady(name: String, text: String): Boolean {
        if (foregroundPkg() !in Device.WHATSAPP) return false
        val want = CommandParser.norm(text)
        val nn = CommandParser.norm(name)
        var hasText = false; var hasName = false
        walkAll { n, _ ->
            if (n.packageName?.toString() !in Device.WHATSAPP) return@walkAll
            if (n.isEditable) { if (CommandParser.norm(n.text?.toString().orEmpty()) == want) hasText = true; return@walkAll }
            if (!hasName && labelsOf(n).any { CommandParser.matchScore(nn, it) >= 78 }) hasName = true
        }
        return hasText && hasName
    }

    private fun phone(answer: Boolean): Pair<String, Boolean>? {
        if (device.phone(answer)) return done
        val names = if (answer) listOf("atender", "aceitar") else listOf("encerrar chamada", "encerrar", "desligar", "recusar")
        for (t in names) pick(find(t))?.takeIf { it.score >= 88 }?.let { h -> doTap(h, false)?.let { return it } }
        return null
    }

    private fun camera(selfie: Boolean, shoot: Boolean): Pair<String, Boolean>? {
        if (!device.camera(selfie)) return null
        if (!shoot) return done
        Thread.sleep(1500)   // a prévia da câmera precisa estar pronta; botão visível antes disso não tira foto
        val names = listOf("tirar foto", "capturar", "obturador", "botao do obturador", "shutter", "tirar uma foto")
        val h = waitFor(3000, 200) { names.firstNotNullOfOrNull { t -> pick(find(t))?.takeIf { it.score >= 88 } } }
        if (h != null && actions.tapNode(h.node)) return "Foto tirada." to false
        return null // o Claude olha a câmera e aperta o botão
    }

    // ---------- rótulos numerados e grade ----------

    private class Mark(val n: Int, val node: AccessibilityNodeInfo?, val rect: Rect, val sig: String? = null)
    @Volatile private var marks: List<Mark> = emptyList()
    @Volatile private var marksUntil = 0L

    private fun marksOn() = marks.isNotEmpty() && System.currentTimeMillis() < marksUntil
    /** Quantos rótulos/quadros numerados estão valendo agora (0 = nenhum). Usado pela voz para executar "sete" no parcial. */
    fun marksCount(): Int = if (marksOn()) marks.size else 0
    private fun usesMarks(cmd: Cmd) = cmd is Cmd.Number || cmd is Cmd.Marks || cmd is Cmd.Tap || cmd is Cmd.Scroll

    /** "o segundo", "a terceira", "o último" → número do rótulo (só quando há rótulos na tela). */
    private fun ordinal(raw: String): Int? {
        val t = CommandParser.norm(raw).replace(Regex("""^(?:jarvis\s+)?(?:(?:toca|toque|clica|clique|escolhe|escolha|seleciona|abre)\s+)?(?:(?:no|na|o|a|em)\s+)?"""), "")
        val m = Regex("""^(primeir|segund|terceir|quart|quint|sext|setim|sétim|oitav|non|ultim)[oa]s?(?:\s+(?:opcao|item|da\s+lista|de\s+cima))?$""").matchEntire(t) ?: return null
        return when (m.groupValues[1]) {
            "primeir" -> 1; "segund" -> 2; "terceir" -> 3; "quart" -> 4; "quint" -> 5; "sext" -> 6
            "setim", "sétim" -> 7; "oitav" -> 8; "non" -> 9
            else -> marks.maxOfOrNull { it.n }
        }
    }

    @Volatile private var marksGrid = false
    @Volatile private var marksScreen: Rect? = null
    private val marksLock = Any()
    private var marksGen = 0                 // muda a cada setMarks/clearMarks: refação atrasada não ressuscita rótulos
    private val marksExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private var marksJob: java.util.concurrent.ScheduledFuture<*>? = null
    private var marksExpiry: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var marksRefreshedAt = 0L

    fun clearMarks() {
        synchronized(marksLock) {
            marksGen++
            marksJob?.cancel(false); marksJob = null
            marksExpiry?.cancel(false); marksExpiry = null
            if (marks.isEmpty()) return
            marks = emptyList()
        }
        marksUi.clearMarks()
    }

    private fun setMarks(list: List<Mark>, grid: Boolean) {
        synchronized(marksLock) {
            marksGen++
            marks = list
            marksGrid = grid
            marksScreen = screen()
            marksUntil = System.currentTimeMillis() + 60_000
            marksJob?.cancel(false); marksJob = null
            marksExpiry?.cancel(false)
            val gen = marksGen
            marksExpiry = marksExec.schedule({ expireMarks(gen) }, 60, java.util.concurrent.TimeUnit.SECONDS)
        }
        marksUi.showMarks(list.map { it.n to it.rect }, grid)
    }

    private fun expireMarks(gen: Int) {
        synchronized(marksLock) {
            if (gen != marksGen || marks.isEmpty()) return
            marksGen++
            marks = emptyList()
            marksJob?.cancel(false); marksJob = null
        }
        marksUi.clearMarks()
    }

    /** Tela mudou com os rótulos à mostra: refaz 300 ms depois do último evento (no máximo 1 vez a cada 700 ms). */
    private fun scheduleMarksRefresh() {
        synchronized(marksLock) {
            if (marks.isEmpty()) return
            marksJob?.cancel(false)
            val gen = marksGen
            val wait = maxOf(300L, 700L - (SystemClock.uptimeMillis() - marksRefreshedAt))
            marksJob = marksExec.schedule({ refreshMarks(gen) }, wait, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    private fun refreshMarks(gen: Int) {
        try {
            marksRefreshedAt = SystemClock.uptimeMillis()
            val grid = marksGrid
            val list = if (grid) gridMarks() else collectNumberMarks()
            synchronized(marksLock) {
                if (gen != marksGen || marks.isEmpty()) return
                val old = marks
                if (list.size == old.size && list.indices.all { list[it].rect == old[it].rect && list[it].sig == old[it].sig }) return   // nada mudou
                if (list.isEmpty()) { marksUi.clearMarks(); marks = emptyList(); return }
                marks = list
                marksScreen = screen()
            }
            marksUi.showMarks(list.map { it.n to it.rect }, grid)
        } catch (e: Exception) {
            JLog.e("LOCAL", "Falha ao refazer os números", e)
        }
    }

    /** Um número em cada item tocável visível (como o Voice Access): depois é só dizer o número. */
    private fun showNumbers(): Pair<String, Boolean> {
        val list = collectNumberMarks()
        if (list.isEmpty()) return "Não achei itens tocáveis nesta tela. Tente “mostra a grade”." to true
        setMarks(list, grid = false)
        return "Diga o número." to false
    }

    private fun collectNumberMarks(): List<Mark> {
        val scr = screen()
        val dens = svc.resources.displayMetrics.density
        val minSide = (14 * dens).toInt()
        val maxArea = scr.width().toLong() * scr.height() * 6 / 10
        val covers = windowCovers()
        val found = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        walkAll { n, layer ->
            if (!n.isEnabled || !(n.isClickable || n.isCheckable || n.isEditable || n.isLongClickable)) return@walkAll
            val r = Rect(); n.getBoundsInScreen(r)
            if (!r.intersect(scr)) return@walkAll
            if (r.width() < minSide || r.height() < minSide) return@walkAll
            if (r.width().toLong() * r.height() > maxArea) return@walkAll
            if (covers.any { it.first > layer && it.second.contains(r.centerX(), r.centerY()) }) return@walkAll   // tapado por outra janela
            if (found.any { same(it.second, r) }) return@walkAll
            found.add(n to r)
        }
        val row = (28 * dens).toInt().coerceAtLeast(1)
        val sorted = found.sortedWith(compareBy<Pair<AccessibilityNodeInfo, Rect>> { it.second.top / row }.thenBy { it.second.left }).take(150)
        return sorted.mapIndexed { i, (n, r) -> Mark(i + 1, n, r, markSig(n)) }
    }

    private fun same(a: Rect, b: Rect): Boolean {
        val i = Rect(a)
        if (!i.intersect(b)) return false
        val inter = i.width().toLong() * i.height()
        val union = a.width().toLong() * a.height() + b.width().toLong() * b.height() - inter
        return union > 0 && inter * 100 / union >= 85
    }

    @Volatile private var gridLevel = 0

    /** Grade numerada sobre a tela toda, para o que não tem item de acessibilidade (mapa, foto, jogo). */
    private fun showGrid(): Pair<String, Boolean> {
        setMarks(gridMarks(), grid = true)
        return "Diga o número do quadro." to false
    }

    private fun gridMarks(): List<Mark> {
        val scr = screen()
        val dens = svc.resources.displayMetrics.density
        val cells = 140.0 * Math.pow(2.0, gridLevel.toDouble())
        val cell = maxOf((if (gridLevel > 0) 36 else 64) * dens, Math.sqrt(scr.width().toDouble() * scr.height() / cells).toFloat())
        val cols = Math.max(2, Math.round(scr.width() / cell))
        val rows = Math.max(2, Math.round(scr.height() / cell))
        val cw = scr.width().toFloat() / cols; val ch = scr.height().toFloat() / rows
        val list = ArrayList<Mark>(cols * rows)
        var n = 1
        for (y in 0 until rows) for (x in 0 until cols) {
            list.add(Mark(n++, null, Rect((scr.left + x * cw).toInt(), (scr.top + y * ch).toInt(), (scr.left + (x + 1) * cw).toInt(), (scr.top + (y + 1) * ch).toInt())))
        }
        return list
    }

    private fun number(n: Int, explicit: Boolean, long: Boolean): Pair<String, Boolean>? {
        if (marksOn()) {
            val mk = marks.firstOrNull { it.n == n } ?: return "Não tem o número $n na tela." to true
            // A tela girou (grade) ou o item saiu do lugar onde o número foi desenhado (rolou, mudou):
            // refaz os números e pede de novo, em vez de tocar no item que ERA o número n.
            if (marksScreen != null && marksScreen != screen()) return redoMarks()
            val node = mk.node
            if (node != null) {
                val now = if (actions.fresh(node)) Rect().also { node.getBoundsInScreen(it) } else null
                if (now == null || overlap(now, mk.rect) < 50 || (mk.sig != null && markSig(node) != mk.sig)) return redoMarks()
            }
            clearMarks()
            val x = mk.rect.exactCenterX(); val y = mk.rect.exactCenterY()
            ui.clearHighlight(); ui.tapPulse(x, y)
            val ok = when {
                node != null && long -> actions.longPressNode(node)
                node != null -> actions.tapNode(node)
                long -> actions.gesture(x, y, x, y, 800)
                else -> actions.tapXY(x, y)
            }
            return if (ok) done else "Não consegui tocar no $n." to true
        }
        clearMarks()
        if (!explicit) return null   // número solto sem rótulos na tela: o Claude decide pelo contexto
        return pick(find(n.toString()))?.takeIf { it.score >= 100 }?.let { doTap(it, long) }
    }

    /** Os números ficaram velhos: desenha de novo e pede o número outra vez. */
    private fun redoMarks(): Pair<String, Boolean> {
        val r = if (marksGrid) showGrid() else showNumbers()
        return (if (marks.isEmpty()) r.first else "A tela mudou e os números foram refeitos. Diga o número de novo.") to true
    }

    /** Texto do item e dos filhos diretos (o que o usuário lê nele), para saber se a view passou a mostrar outro item. */
    private fun markSig(n: AccessibilityNodeInfo): String =
        try { (labelsOf(n).joinToString("|") + "|" + childText(n)).take(120) } catch (_: Exception) { "" }

    /** % da área do menor retângulo coberta pela interseção dos dois. */
    private fun overlap(a: Rect, b: Rect): Int {
        val i = Rect(a)
        if (!i.intersect(b)) return 0
        val small = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height()).coerceAtLeast(1)
        return (i.width().toLong() * i.height() * 100 / small).toInt()
    }

    /**
     * Regiões tocáveis das janelas (sem ler a árvore: só a lista de janelas), para descartar itens que estão
     * ATRÁS de outra janela (diálogo, painel, teclado). Android 13+: região tocável (um toast não cobre nada).
     */
    private fun touchCovers(): List<Pair<Int, Region>> = try {
        svc.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }.map { w ->
            val reg = Region()
            if (Build.VERSION.SDK_INT >= 33) w.getRegionInScreen(reg) else reg.set(Rect().also { w.getBoundsInScreen(it) })
            w.layer to reg
        }
    } catch (_: Exception) { emptyList() }

    /** Janelas com conteúdo (para saber o que está por cima do quê). */
    private fun windowCovers(): List<Pair<Int, Rect>> = try {
        svc.windows.filter { w ->
            w.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    (w.root?.let { it.packageName?.toString() != svc.packageName && it.childCount > 0 } ?: false)
        }.map { w -> val r = Rect(); w.getBoundsInScreen(r); w.layer to r }
    } catch (_: Exception) { emptyList() }

    // ---------- busca na árvore de acessibilidade ----------

    class Hit(val node: AccessibilityNodeInfo, val score: Int, val label: String, val rect: Rect, val layer: Int, val order: Int)

    private fun screen(): Rect = svc.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    /** Percorre as janelas visíveis (de cima para baixo), menos as do próprio Jarvis. */
    private fun walkAll(onlyPkg: String? = null, visit: (AccessibilityNodeInfo, Int) -> Unit) {
        val roots = ArrayList<Pair<AccessibilityNodeInfo, Int>>()
        try {
            for (w in svc.windows) {
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue // teclado
                val r = w.root ?: continue
                val p = r.packageName?.toString()
                if (p == svc.packageName) continue
                if (onlyPkg != null && p != onlyPkg) continue
                roots.add(r to w.layer)
            }
        } catch (_: Exception) {}
        if (roots.isEmpty() && onlyPkg == null) svc.rootInActiveWindow?.let { roots.add(it to 0) }
        roots.sortByDescending { it.second }
        for ((root, layer) in roots) {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var count = 0
            while (stack.isNotEmpty() && count < 1500) {
                val n = stack.removeLast(); count++
                for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
                if (n.isVisibleToUser) visit(n, layer)
            }
        }
    }

    private fun labelsOf(n: AccessibilityNodeInfo): List<String> {
        val l = ArrayList<String>(3)
        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { l.add(it) }
        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { l.add(it) }
        if (n.isEditable) n.hintText?.toString()?.takeIf { it.isNotBlank() }?.let { l.add(it) }
        return l
    }

    /** Botão só com desenho: "compartilhar" pelo nome interno ("btn_share"). null = tem texto, não é botão ou o nome não diz nada. */
    private fun iconLabel(n: AccessibilityNodeInfo): String? {
        if (!(n.isClickable || n.isCheckable) || n.isScrollable || n.isEditable) return null
        if (NodeGuard.texts(n).isNotEmpty()) return null
        return IconNames.label(NodeGuard.iconId(n))
    }

    /**
     * Barras do sistema por cima do app. A de status não tem nada que se toque, mas os ícones dela têm nome: "Notificação do
     * Sistema Android" fazia o "desce até Sistema" parar antes de rolar e o "toca em Sistema" tocar num ícone que não faz nada.
     * A de tarefas e a de navegação (embaixo) valem, mas o app ganha o empate.
     */
    private fun bars(scr: Rect): Pair<Set<Int>, Set<Int>> {
        val status = HashSet<Int>(); val bottom = HashSet<Int>()
        try {
            val dens = svc.resources.displayMetrics.density
            for (w in svc.windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
                val r = Rect(); w.getBoundsInScreen(r)
                if (r.top <= scr.top && r.height() <= 48 * dens) status.add(w.layer)           // aviso que desce (heads-up) é mais alto
                else if (r.bottom >= scr.bottom && r.height() <= 110 * dens) bottom.add(w.layer)
            }
        } catch (_: Exception) {}
        return status to bottom
    }

    /** [listsOnly] = "desce até X": o que está nas barras do sistema não conta. */
    fun find(target: String, listsOnly: Boolean = false): List<Hit> {
        val t = CommandParser.cleanTarget(target)
        if (t.isEmpty()) return emptyList()
        val scr = screen()
        val covers = touchCovers()
        val (statusBar, bottomBar) = bars(scr)
        val hits = ArrayList<Hit>()
        var order = 0
        walkAll { n, layer ->
            if (layer in statusBar || (listsOnly && layer in bottomBar)) return@walkAll
            val labels = labelsOf(n)
            var sc = 0; var lab = ""
            if (labels.isEmpty()) {
                // nota menor que a de um rótulo escrito: o texto na tela sempre ganha do nome interno
                val icon = iconLabel(n) ?: return@walkAll
                sc = CommandParser.matchScore(t, icon) - 6; lab = icon
            }
            for (l in labels) { val s = CommandParser.matchScore(t, l); if (s > sc) { sc = s; lab = l } }
            if (sc < 60) return@walkAll
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.width() < 2 || r.height() < 2 || !Rect.intersects(r, scr)) return@walkAll
            // atrás de um diálogo/painel/teclado: o usuário não vê, e ACTION_CLICK tocaria "por baixo"
            if (covers.any { it.first > layer && it.second.contains(r.centerX(), r.centerY()) }) return@walkAll
            hits.add(Hit(n, sc, lab, r, layer, order++))
        }
        // Empate de nota: item tocável (ou dentro de um tocável) antes de texto solto — o "Sim" do diálogo antes da
        // mensagem "Sim" da conversa que ficou atrás dele na mesma janela.
        val act = hits.associateWith { h -> actionable(h.node) }
        return hits.sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.layer in bottomBar }.thenByDescending { act[it] == true }
            .thenByDescending { it.layer }.thenBy { it.order })
    }

    private fun actionable(n: AccessibilityNodeInfo): Boolean = try {
        n.isClickable || n.isCheckable || n.isEditable || n.isLongClickable ||
            (n.parent?.let { p -> p.isClickable || p.parent?.isClickable == true } ?: false)
    } catch (_: Exception) { false }

    /** Escolhe o alvo; null se estiver ambíguo (dois itens diferentes com a mesma nota). */
    private fun pick(hits: List<Hit>): Hit? {
        val best = hits.firstOrNull() ?: return null
        if (best.score >= 100) return best
        val bl = CommandParser.norm(best.label)
        val rival = hits.drop(1).any { it.score == best.score && CommandParser.norm(it.label) != bl && !Rect.intersects(it.rect, best.rect) }
        return if (rival) null else best
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        val root = svc.rootInActiveWindow ?: return null
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }?.let { return it }
        // sem foco: só serve se houver um único campo editável na tela (senão poderia escrever no lugar errado)
        val all = ArrayList<AccessibilityNodeInfo>()
        walkAll { n, _ -> if (n.isEditable && n.packageName?.toString() == root.packageName?.toString()) all.add(n) }
        return all.singleOrNull()
    }

    private fun searchField(): AccessibilityNodeInfo? {
        val re = Regex("""pesquis|busca|buscar|search|procur|query""")
        var focused: AccessibilityNodeInfo? = null
        var any: AccessibilityNodeInfo? = null
        walkAll { n, _ ->
            if (!n.isEditable) return@walkAll
            val s = CommandParser.norm(listOfNotNull(n.hintText?.toString(), n.text?.toString(), n.contentDescription?.toString(),
                n.viewIdResourceName?.substringAfterLast('/')).joinToString(" "))
            val looks = re.containsMatchIn(s) || re.containsMatchIn(n.viewIdResourceName.orEmpty().lowercase())
            if (!looks) return@walkAll
            if (n.isFocused && focused == null) focused = n
            if (any == null) any = n
        }
        return focused ?: any
    }

    private fun biggestScrollable(): AccessibilityNodeInfo? {
        val root = svc.rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var area = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.addLast(root)
        var count = 0
        while (stack.isNotEmpty() && count < 1200) {
            val n = stack.removeLast(); count++
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
            if (n.isScrollable && n.isVisibleToUser) {
                val r = Rect(); n.getBoundsInScreen(r)
                val a = r.width() * r.height()
                if (a > area) { area = a; best = n }
            }
        }
        return best
    }

    private fun foregroundPkg(): String? =
        svc.rootInActiveWindow?.packageName?.toString()?.takeIf { it != svc.packageName }
            ?: try { svc.windows.firstOrNull { it.isActive }?.root?.packageName?.toString() } catch (_: Exception) { null }

    private fun isLauncher(pkg: String): Boolean {
        if (pkg == "com.sec.android.app.launcher" || pkg == "com.google.android.apps.nexuslauncher") return true
        val home = svc.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        return home?.activityInfo?.packageName == pkg
    }

    private fun duration(s: Int): String {
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        val parts = ArrayList<String>()
        if (h > 0) parts.add(if (h == 1) "1 hora" else "$h horas")
        if (m > 0) parts.add(if (m == 1) "1 minuto" else "$m minutos")
        if (sec > 0) parts.add(if (sec == 1) "1 segundo" else "$sec segundos")
        return parts.joinToString(" e ")
    }

    companion object {
        private val TEXT_EDITS = setOf("clear_all", "del_word", "del_sentence", "copy", "copy_all", "cut", "newline")

        /** Palavras que param o agente. */
        fun isStop(raw: String): Boolean = CommandParser.isStop(raw)

        /** Frases que desligam a escuta contínua. */
        fun isEndSession(raw: String): Boolean =
            Actions.normalize(raw).matches("(tchau|ate mais|ate logo|desliga|desligar|encerra|encerrar|pode parar de ouvir|para de ouvir|parar de ouvir|obrigado jarvis|valeu jarvis)( jarvis)?".toRegex())

        fun isAgain(raw: String): Boolean = CommandParser.parse(raw) is Cmd.Again

        const val HELP_SHORT = "Faço na hora: voltar, rolar, tocar em itens pelo nome, abrir apps, volume, brilho, Wi-Fi, alarmes e contas. " +
                "Para tocar em qualquer coisa, diga “mostra os números” e depois o número. Também crio atalhos: “quando eu disser bom dia, abre o Spotify”. " +
                "A lista completa está no app, em Ver lista de comandos."

        /** [A6b] Prazo para responder a uma confirmação ou escolha (antes 60 s). A lista de rótulos sensíveis está no Guard. */
        private const val CONFIRM_TTL_MS = 30_000L
        private val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")

        private val SEND_IDS = listOf("com.whatsapp:id/send", "com.whatsapp.w4b:id/send",
            "com.google.android.apps.messaging:id/send_message_button_icon", "com.samsung.android.messaging:id/send_button")

        /** Prazo para responder uma confirmação (voz ou pílula Sim/Não). Antes: 60 s. */
        const val CONFIRM_SECONDS = 30

        private val SHORT_VIDEO = setOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.kwai.video", "com.instagram.android")

        private val NICE = mapOf("wifi" to "Wi-Fi", "bluetooth" to "Bluetooth", "nfc" to "NFC", "airplane" to "Modo avião",
            "location" to "Localização", "data" to "Dados móveis", "saver" to "Economia de energia", "dnd" to "Não perturbe", "dark" to "Modo escuro")

        private val QS_NAMES = mapOf(
            "wifi" to listOf("Wi-Fi", "Wifi"),
            "bluetooth" to listOf("Bluetooth"),
            "nfc" to listOf("NFC", "NFC e pagamentos"),
            "airplane" to listOf("Modo avião", "Modo Avião"),
            "location" to listOf("Localização", "Local"),
            "data" to listOf("Dados móveis", "Dados"),
            "saver" to listOf("Economia de energia", "Economia de bateria"),
            "dnd" to listOf("Não perturbe", "Não perturbar"),
            "dark" to listOf("Modo escuro", "Tema escuro", "Modo noturno"),
            "hotspot" to listOf("Roteador Wi-Fi", "Hotspot móvel", "Hotspot", "Ancoragem")
        )
    }
}
