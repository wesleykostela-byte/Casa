package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
    private val hideOverlay: () -> Unit
) {
    private val device = Device(svc)

    // ---------- perguntas pendentes (confirmação ou escolha) ----------

    private class Pending(val question: String, val expires: Long, val onAnswer: (String) -> Pair<String, Boolean>?)
    @Volatile private var pending: Pending? = null

    fun clearPending() { pending = null }

    private fun confirm(question: String, action: () -> Pair<String, Boolean>): Pair<String, Boolean> {
        pending = Pending(question, System.currentTimeMillis() + 60_000) { ans ->
            when (CommandParser.answer(ans)) {
                true -> action()
                false -> "Tudo bem, não fiz." to true
                null -> null
            }
        }
        return question to true
    }

    private fun <T> choose(question: String, options: List<T>, label: (T) -> String, then: (T) -> Pair<String, Boolean>): Pair<String, Boolean> {
        pending = Pending(question, System.currentTimeMillis() + 60_000) cb@{ ans ->
            if (CommandParser.answer(ans) == false) return@cb "Tudo bem, cancelei." to true
            val n = CommandParser.norm(ans)
            val ord = listOf("primeir", "segund", "terceir", "quart").indexOfFirst { n.contains(it) }
            val pick = if (ord in options.indices) options[ord] else {
                val t = CommandParser.cleanTarget(ans)
                options.map { it to CommandParser.matchScore(t, label(it)) }.filter { it.second >= 60 }.maxByOrNull { it.second }?.first
            }
            pick?.let(then)
        }
        return question to true
    }

    // ---------- entrada ----------

    /** fromAgent = pedido feito pelo Claude (ferramenta quick): não mexe em perguntas pendentes nem liga/manda mensagem. */
    fun handle(raw: String, fromAgent: Boolean = false): Pair<String, Boolean>? {
        if (!fromAgent) {
            pending?.let { p ->
                pending = null
                if (System.currentTimeMillis() < p.expires) p.onAnswer(raw)?.let { return it }
            }
        }
        val cmd = CommandParser.parse(raw) ?: return null
        val t0 = System.currentTimeMillis()
        val r = try { exec(cmd, fromAgent) } catch (e: SecurityException) {
            JLog.e("LOCAL", "Sem permissão para ${cmd.javaClass.simpleName}", e); null
        }
        JLog.i("LOCAL", "$cmd → ${if (r == null) "vai para o Claude" else "ok"} (${System.currentTimeMillis() - t0}ms)")
        return r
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
        is Cmd.OpenApp -> openApp(cmd.name)
        is Cmd.OpenUrl -> if (actions.openUri(cmd.url)) ("" to false) else null
        is Cmd.Navigate -> if (actions.openUri("google.navigation:q=" + Uri.encode(cmd.dest))) ("Rota para ${cmd.dest}." to false) else null
        is Cmd.MapSearch -> if (actions.openUri("geo:0,0?q=" + Uri.encode(cmd.q))) ("" to false) else null
        is Cmd.WebSearch -> search(cmd.q, cmd.engine)
        is Cmd.Settings -> settings(cmd.key)
        is Cmd.Tap -> tap(cmd.target, cmd.long, fromAgent)
        is Cmd.Highlight -> highlight(cmd.target)
        is Cmd.Type -> type(cmd.text, cmd.submit, cmd.append)
        is Cmd.Field -> field(cmd.action)
        is Cmd.Call -> if (fromAgent) null else call(cmd.who)
        is Cmd.Message -> if (fromAgent) null else message(cmd.who, cmd.text)
        is Cmd.Phone -> if (fromAgent) null else phone(cmd.action == "answer")
        is Cmd.Camera -> camera(cmd.selfie, cmd.shoot)
        is Cmd.Zoom -> if (actions.pinch(cmd.zoomIn)) ("" to false) else null
    }

    private val done = "" to false

    // ---------- sistema ----------

    private fun global(a: String): Pair<String, Boolean>? {
        val ok = when (a) {
            "back" -> actions.back()
            "home" -> actions.home()
            "recents" -> actions.recents()
            "notifications" -> actions.notifications()
            "close_shade" -> actions.global(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            "quick_settings" -> actions.quickSettings()
            "lock" -> actions.global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            "screenshot" -> { hideOverlay(); Thread.sleep(250); actions.takeScreenshotToGallery() }
            "split" -> actions.global(AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
            "power" -> actions.global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            "prev_app" -> { actions.recents(); Thread.sleep(400); actions.recents() }
            "close_all" -> return closeAll()
            else -> false
        }
        return if (ok) done else null
    }

    private fun closeAll(): Pair<String, Boolean>? {
        actions.recents(); Thread.sleep(900)
        for (t in listOf("fechar tudo", "fechar todos", "limpar tudo", "close all", "clear all")) {
            pick(find(t))?.takeIf { it.score >= 88 }?.let { actions.tapNode(it.node); return "Apps fechados." to false }
        }
        return null // a tela de recentes fica aberta e o Claude resolve
    }

    private fun dismissShade() { actions.global(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE); Thread.sleep(250) }

    // ---------- rolagem e gestos ----------

    private fun scroll(dir: String, toEnd: Boolean): Pair<String, Boolean> {
        if (!toEnd) { actions.swipe(dir); return done }
        var n = 0
        if (dir == "down" || dir == "up") {
            biggestScrollable()?.let { node ->
                val act = if (dir == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                while (n < 40 && node.performAction(act)) { n++; Thread.sleep(90) }
            }
        }
        if (n == 0) repeat(8) { actions.swipe(dir) }
        return done
    }

    private fun scrollTo(target: String, up: Boolean): Pair<String, Boolean> {
        repeat(12) {
            pick(find(target))?.takeIf { it.score >= 75 }?.let { h ->
                ui.highlight(h.rect, h.label)
                return done
            }
            actions.swipe(if (up) "up" else "down")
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

    private fun volume(mode: String, value: Int): Pair<String, Boolean> {
        when (mode) {
            "up" -> device.volumeStep(true)
            "down" -> device.volumeStep(false)
            "max" -> device.volumePercent(100)
            "min" -> device.volumePercent(7)
            "mute" -> device.mute(true)
            "unmute" -> device.mute(false)
            else -> device.volumePercent(value)
        }
        return (if (mode == "set") "Volume em $value%." else "") to false
    }

    // ---------- liga/desliga pelo painel rápido ----------

    private fun toggle(what: String, on: Boolean): Pair<String, Boolean>? {
        val nice = NICE[what] ?: what
        val word = if (on) "ligado" else "desligado"
        if (what == "dnd" && device.dnd(on)) return "$nice $word." to false
        val names = QS_NAMES[what] ?: return null
        actions.quickSettings(); Thread.sleep(850)
        var tile = findToggle(names)
        if (tile == null) { actions.swipe("right"); Thread.sleep(650); tile = findToggle(names) }
        val before = tile?.let { stateOf(it) }
        if (tile == null || before == null) {
            dismissShade(); openSettingsFor(what)
            return null // o Claude termina na tela de configurações
        }
        if (before == on) { dismissShade(); return "$nice já está $word." to true }
        if (!tile.performAction(AccessibilityNodeInfo.ACTION_CLICK)) actions.tapNode(tile)
        Thread.sleep(800)
        tile.refresh()
        val after = stateOf(tile)
        dismissShade()
        if (after == on) return "$nice $word." to false
        openSettingsFor(what)
        return null
    }

    private fun findToggle(names: List<String>): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        walkAll(onlyPkg = "com.android.systemui") { n, _ ->
            if (!(n.isCheckable || !stateDesc(n).isNullOrBlank())) return@walkAll
            val label = labelsOf(n).joinToString(" ").ifBlank { childText(n) }
            val sc = names.maxOf { CommandParser.matchScore(CommandParser.norm(it), label) }
            if (sc >= 78 && sc > bestScore) { best = n; bestScore = sc }
        }
        return best
    }

    private fun stateDesc(n: AccessibilityNodeInfo): String? =
        if (Build.VERSION.SDK_INT >= 30) n.stateDescription?.toString() else null

    private fun stateOf(n: AccessibilityNodeInfo): Boolean? {
        if (n.isCheckable) return n.isChecked
        val s = " " + CommandParser.norm(listOfNotNull(stateDesc(n), n.contentDescription?.toString(), n.text?.toString()).joinToString(" ")) + " "
        return when {
            Regex(""" (?:desligad[oa]|desativad[oa]|off|inativ[oa]) """).containsMatchIn(s) -> false
            Regex(""" (?:ligad[oa]|ativad[oa]|on|ativ[oa]) """).containsMatchIn(s) -> true
            else -> null
        }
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

    private fun openApp(name: String): Pair<String, Boolean>? {
        actions.findApp(name, strict = true)?.let { if (actions.launch(it)) return done }
        // Algo na tela com esse nome ("abre a conversa da Maria", "abre o anúncio de 64,99")
        pick(find(name))?.takeIf { it.score >= 75 }?.let { return doTap(it, false) }
        if (name.trim().split(' ').size <= 2) actions.findApp(name, strict = false)?.let { if (actions.launch(it)) return done }
        return null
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
        if (pkg != null && !isLauncher(pkg)) {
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
            else -> Settings.ACTION_SETTINGS
        }
        return if (actions.openSettings(action) || actions.openSettings(Settings.ACTION_SETTINGS)) done else null
    }

    // ---------- tocar, destacar, digitar ----------

    private fun tap(target: String, long: Boolean, fromAgent: Boolean): Pair<String, Boolean>? {
        val h = pick(find(target)) ?: return null
        if (!fromAgent && prefs.confirmSensitive && SENSITIVE.containsMatchIn(CommandParser.norm(h.label))) {
            return confirm("Confirma tocar em “${h.label.take(40)}”?") {
                pick(find(target))?.let { doTap(it, long) } ?: ("Não achei mais “$target” na tela." to true)
            }
        }
        return doTap(h, long)
    }

    private fun doTap(h: Hit, long: Boolean): Pair<String, Boolean> {
        ui.clearHighlight()
        ui.tapPulse(h.rect.exactCenterX(), h.rect.exactCenterY())
        if (long) actions.longPressNode(h.node) else actions.tapNode(h.node)
        return "Toquei em “${h.label.take(40)}”." to false
    }

    private fun highlight(target: String): Pair<String, Boolean>? {
        val h = pick(find(target)) ?: return null
        ui.highlight(h.rect, h.label.take(40))
        return "Está aqui." to true
    }

    private fun type(text: String, submit: Boolean, append: Boolean): Pair<String, Boolean>? {
        val f = focusedEditable() ?: return null
        val cur = if (Build.VERSION.SDK_INT >= 26 && f.isShowingHintText) "" else f.text?.toString().orEmpty()
        val value = if (append && cur.isNotBlank()) cur.trimEnd() + " " + text else text
        actions.typeText(f, value, false)
        if (submit) { Thread.sleep(250); if (!pressSend()) enter(f) }
        return done
    }

    private fun field(a: String): Pair<String, Boolean>? {
        if (a == "send") return if (pressSend()) done else null
        val f = focusedEditable() ?: return null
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

    private fun enter(f: AccessibilityNodeInfo): Boolean =
        f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)

    /** Aperta o botão de enviar da conversa aberta (WhatsApp, Mensagens...). */
    private fun pressSend(): Boolean {
        val root = svc.rootInActiveWindow
        if (root != null) for (id in SEND_IDS) {
            root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser && it.isEnabled }?.let {
                val r = Rect(); it.getBoundsInScreen(r); ui.tapPulse(r.exactCenterX(), r.exactCenterY())
                return actions.tapNode(it)
            }
        }
        for (t in listOf("enviar", "enviar mensagem", "send")) {
            pick(find(t))?.takeIf { it.score >= 88 && it.node.isEnabled }?.let { doTap(it, false); return true }
        }
        return false
    }

    // ---------- contatos ----------

    private fun call(who: String): Pair<String, Boolean>? {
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
        val list = device.findContacts(who) ?: return null
        if (list.isEmpty()) return null // o Claude procura dentro do WhatsApp
        if (list.map { it.name }.distinct().size > 1) {
            val opts = list.take(4)
            return choose("Para qual: ${opts.joinToString(", ") { it.name }}?", opts, { it.name }) { sendWhats(it, t, ask = false) }
        }
        return sendWhats(list[0], t, ask = prefs.confirmSensitive)
    }

    private fun sendWhats(c: Device.Contact, text: String, ask: Boolean): Pair<String, Boolean> {
        if (!device.openWhatsapp(c.number, text)) return "Não consegui abrir o WhatsApp para ${c.name}." to true
        Thread.sleep(2200)
        val send = {
            var ok = false
            for (i in 0 until 6) { if (pressSend()) { ok = true; break }; Thread.sleep(500) }
            if (ok) "Enviado para ${c.name}." to false
            else "Abri a conversa com ${c.name} e a mensagem pronta, mas não achei o botão de enviar." to true
        }
        return if (ask) confirm("Mando “$text” para ${c.name}?") { send() } else send()
    }

    private fun phone(answer: Boolean): Pair<String, Boolean>? {
        if (device.phone(answer)) return done
        val names = if (answer) listOf("atender", "aceitar") else listOf("encerrar chamada", "encerrar", "desligar", "recusar")
        for (t in names) pick(find(t))?.takeIf { it.score >= 88 }?.let { return doTap(it, false) }
        return null
    }

    private fun camera(selfie: Boolean, shoot: Boolean): Pair<String, Boolean>? {
        if (!device.camera(selfie)) return null
        if (!shoot) return done
        Thread.sleep(2200)
        for (t in listOf("tirar foto", "capturar", "obturador", "botao do obturador", "shutter", "tirar uma foto")) {
            pick(find(t))?.takeIf { it.score >= 88 }?.let { actions.tapNode(it.node); return "Foto tirada." to false }
        }
        return null // o Claude olha a câmera e aperta o botão
    }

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

    fun find(target: String): List<Hit> {
        val t = CommandParser.cleanTarget(target)
        if (t.isEmpty()) return emptyList()
        val scr = screen()
        val hits = ArrayList<Hit>()
        var order = 0
        walkAll { n, layer ->
            val labels = labelsOf(n)
            if (labels.isEmpty()) return@walkAll
            var sc = 0; var lab = labels[0]
            for (l in labels) { val s = CommandParser.matchScore(t, l); if (s > sc) { sc = s; lab = l } }
            if (sc < 60) return@walkAll
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.width() < 2 || r.height() < 2 || !Rect.intersects(r, scr)) return@walkAll
            hits.add(Hit(n, sc, lab, r, layer, order++))
        }
        return hits.sortedWith(compareByDescending<Hit> { it.score }.thenByDescending { it.layer }.thenBy { it.order })
    }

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
        var found: AccessibilityNodeInfo? = null
        walkAll { n, _ -> if (found == null && n.isEditable && n.packageName?.toString() == root.packageName?.toString()) found = n }
        return found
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
        /** Palavras que param o agente. */
        fun isStop(raw: String): Boolean =
            Actions.normalize(raw).matches("(jarvis )?(para|pare|parar|cancela|cancelar|chega|stop)( tudo)?".toRegex())

        /** Frases que desligam a escuta contínua. */
        fun isEndSession(raw: String): Boolean =
            Actions.normalize(raw).matches("(tchau|ate mais|ate logo|desliga|desligar|encerra|encerrar|pode parar de ouvir|para de ouvir|parar de ouvir|obrigado jarvis|valeu jarvis)( jarvis)?".toRegex())

        fun isAgain(raw: String): Boolean = CommandParser.parse(raw) is Cmd.Again

        private val SENSITIVE = Regex("""\b(?:comprar|compra|pagar|pagamento|finalizar|confirmar pedido|assinar|excluir|apagar|deletar|remover|transferir|pix|desinstalar|redefinir|formatar|sair da conta|bloquear|denunciar)\b""")

        private val SEND_IDS = listOf("com.whatsapp:id/send", "com.whatsapp.w4b:id/send",
            "com.google.android.apps.messaging:id/send_message_button_icon", "com.samsung.android.messaging:id/send_button")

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
            "dark" to listOf("Modo escuro", "Tema escuro", "Modo noturno")
        )
    }
}
