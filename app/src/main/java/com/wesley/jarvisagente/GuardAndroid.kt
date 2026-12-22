package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo

/**
 * [A6b] Parte Android das travas: olha o elemento REAL que vai ser tocado/digitado (não o que o modelo diz que ele é).
 */
object NodeGuard {

    /** Campo de senha, código de verificação ou cartão: o app não digita aí e não manda o conteúdo para a nuvem. */
    fun isSecretField(n: AccessibilityNodeInfo): Boolean {
        if (n.isPassword) return true
        val t = n.inputType
        val cls = t and InputType.TYPE_MASK_CLASS
        val v = t and InputType.TYPE_MASK_VARIATION
        if (cls == InputType.TYPE_CLASS_TEXT &&
            (v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) return true
        if (cls == InputType.TYPE_CLASS_NUMBER && v == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        if (!n.isEditable) return false
        // "senha visível" (olhinho ligado) e campos de código/cartão nem sempre vêm marcados: decide pela dica/id.
        val d = listOfNotNull(n.hintText, n.contentDescription, n.viewIdResourceName?.substringAfterLast('/'))
            .joinToString(" ")
        return Guard.secretFieldHint(d)
    }

    /**
     * Textos do elemento que vai receber o toque. Um botão tem 1 a 3 textos curtos; uma linha de lista
     * (remetente, assunto, prévia...) tem vários: nesse caso não é um botão e devolvemos só o texto próprio.
     */
    fun pieces(n: AccessibilityNodeInfo): List<String> = texts(n).ifEmpty { iconPieces(n) }

    /** Botão só com desenho: o nome interno ("btn_send") vale como rótulo, em português e como está. */
    private fun iconPieces(n: AccessibilityNodeInfo): List<String> {
        val id = iconId(n) ?: return emptyList()
        return listOfNotNull(IconNames.label(id), IconNames.words(id).joinToString(" ").ifEmpty { null }).distinct()
    }

    /**
     * Nome interno que diz o que um botão sem texto faz: o dele; senão o do desenho dentro dele (até 2 níveis, um só);
     * senão o do botão em volta. null = nenhum nome útil. É o nome completo ("pacote:id/btn_send").
     */
    fun iconId(n: AccessibilityNodeInfo): String? {
        fun ok(x: AccessibilityNodeInfo?): String? = x?.viewIdResourceName?.takeIf { IconNames.words(it).isNotEmpty() }
        ok(n)?.let { return it }
        var c: AccessibilityNodeInfo? = n
        for (k in 0 until 2) { c = c?.takeIf { it.childCount == 1 }?.getChild(0) ?: break; ok(c)?.let { return it } }
        var p = n.parent
        for (k in 0 until 2) { if (p == null || p.isScrollable || p.childCount > 2) break; ok(p)?.let { return it }; if (p.isClickable) break; p = p.parent }
        return null
    }

    /** Só os textos de verdade do elemento (sem adivinhar pelo nome interno). */
    fun texts(n: AccessibilityNodeInfo): List<String> {
        val own = ArrayList<String>(2)
        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { own.add(it) }
        n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { own.add(it) }
        if (own.isNotEmpty()) return own
        val found = ArrayList<String>(4)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
        var visited = 0
        while (stack.isNotEmpty() && visited < 24 && found.size <= 3) {
            val c = stack.removeLast(); visited++
            c.text?.toString()?.takeIf { it.isNotBlank() }?.let { found.add(it) }
            c.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { found.add(it) }
            for (i in 0 until c.childCount) c.getChild(i)?.let { stack.addLast(it) }
        }
        if (found.size in 1..3) return found
        if (found.isNotEmpty()) return emptyList()
        // Ícone sem texto dentro de um pai clicável (o toque sobe até ele em Actions.tapNode).
        var p = n.parent; var hops = 0
        while (p != null && hops < 3) {
            val l = listOfNotNull(p.text?.toString(), p.contentDescription?.toString()).filter { it.isNotBlank() }
            if (l.isNotEmpty()) return l
            p = p.parent; hops++
        }
        return emptyList()
    }

    /** Elemento mais específico em (x, y), olhando todas as janelas (inclui o teclado: a tecla "Enviar" também conta). */
    fun nodeAt(svc: AccessibilityService, x: Float, y: Float): AccessibilityNodeInfo? {
        val px = x.toInt(); val py = y.toInt()
        val roots = try {
            svc.windows.sortedByDescending { it.layer }.mapNotNull { it.root }.filter { it.packageName?.toString() != svc.packageName }
        } catch (_: Exception) { emptyList() }.ifEmpty { listOfNotNull(svc.rootInActiveWindow) }
        val r = Rect()
        for (root in roots) {
            root.getBoundsInScreen(r)
            if (!r.contains(px, py)) continue
            var best: AccessibilityNodeInfo? = null
            var bestArea = Long.MAX_VALUE
            val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.addLast(root)
            var count = 0
            while (stack.isNotEmpty() && count < 1500) {
                val n = stack.removeLast(); count++
                n.getBoundsInScreen(r)
                if (!r.contains(px, py) || !n.isVisibleToUser) continue
                for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
                val labelled = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank() || n.isClickable || n.isEditable
                val area = r.width().toLong() * r.height()
                if (labelled && area <= bestArea) { best = n; bestArea = area }
            }
            if (best != null) return best
        }
        return null
    }

    /** Há janela de app protegido (banco, carteira, senhas) visível agora? */
    fun protectedVisible(svc: AccessibilityService): Boolean = try {
        svc.windows.any { w -> Guard.isProtectedApp(w.root?.packageName?.toString()) }
    } catch (_: Exception) { Guard.isProtectedApp(svc.rootInActiveWindow?.packageName?.toString()) }

    fun foregroundPkg(svc: AccessibilityService): String? =
        svc.rootInActiveWindow?.packageName?.toString()?.takeIf { it != svc.packageName }
            ?: try { svc.windows.firstOrNull { it.isActive }?.root?.packageName?.toString() } catch (_: Exception) { null }

    /** Campo com foco de digitação (em qualquer janela). */
    fun focusedEditable(svc: AccessibilityService): AccessibilityNodeInfo? = try {
        svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
    } catch (_: Exception) { null }

    /** O campo (ou o primeiro editável dentro dele) que vai receber o texto, como em Actions.typeText. */
    fun editableIn(n: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        if (depth > 6) return null
        for (i in 0 until n.childCount) { val c = n.getChild(i) ?: continue; editableIn(c, depth + 1)?.let { return it } }
        return null
    }

    /** Campo de busca/endereço: Enter aqui só pesquisa. Em outros campos (conversa, e-mail) Enter pode ENVIAR. */
    fun isSearchField(n: AccessibilityNodeInfo): Boolean {
        val s = CommandParser.norm(listOfNotNull(n.hintText?.toString(), n.contentDescription?.toString(),
            n.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' ')).joinToString(" "))
        return !n.isMultiLine && (SEARCH.containsMatchIn(s) || SEARCH.containsMatchIn(n.viewIdResourceName.orEmpty().lowercase()))
    }
    private val SEARCH = Regex("""pesquis|busca|buscar|search|procur|query|url|endereco|omnibox|location bar|encontr|localizar|para onde|o que voce (?:quer|procura|esta procurando)""")

    /** Texto do rascunho perto do botão de enviar (para a pergunta dizer O QUE vai ser enviado). Nunca de campo secreto. */
    fun draftNear(svc: AccessibilityService, button: AccessibilityNodeInfo?): String? {
        val f = focusedEditable(svc) ?: run {
            var root: AccessibilityNodeInfo? = button
            var hops = 0
            while (root?.parent != null && hops < 30) { root = root.parent; hops++ }
            root?.let { firstEditableWithText(it) }
        } ?: return null
        if (isSecretField(f) || (android.os.Build.VERSION.SDK_INT >= 26 && f.isShowingHintText)) return null
        return f.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun firstEditableWithText(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.addLast(root)
        var count = 0
        while (stack.isNotEmpty() && count < 600) {
            val n = stack.removeLast(); count++
            if (n.isEditable && !n.text.isNullOrBlank()) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
        }
        return null
    }

    /** Texto visível das janelas (menos o Jarvis), para saber se um link está escrito na tela. */
    fun visibleText(svc: AccessibilityService, maxChars: Int = 30_000): String {
        val sb = StringBuilder()
        val roots = try { svc.windows.mapNotNull { it.root } } catch (_: Exception) { listOfNotNull(svc.rootInActiveWindow) }
        for (root in roots) {
            if (root.packageName?.toString() == svc.packageName || Guard.isProtectedApp(root.packageName?.toString())) continue
            val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.addLast(root)
            var count = 0
            while (stack.isNotEmpty() && count < 1500 && sb.length < maxChars) {
                val n = stack.removeLast(); count++
                if (!isSecretField(n)) {
                    n.text?.let { sb.append(it).append('\n') }
                    n.contentDescription?.let { sb.append(it).append('\n') }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return sb.toString()
    }
}

/**
 * [A6b] Trava em código antes de cada ação do agente Claude (implementa o ActionGate do coordenador).
 *
 * Regras (todas independentes do que o modelo "acha" ou do que está escrito na tela):
 *  - app protegido (banco, carteira, autenticador, cofre de senhas) na frente: não toca, não digita;
 *  - campo de senha/código/cartão: não digita; número de cartão: não digita em lugar nenhum;
 *  - toque em rótulo sensível (pagar, apagar, conta, permitir, desligar): o APP pergunta ao usuário, sempre;
 *    enviar/ligar: o app pergunta se "Confirmar por voz" estiver ligado (padrão). Um "sim" vale uma vez, para aquele
 *    botão daquele app, por 60 s; se o próprio modelo já perguntou (ask_user) e o usuário disse sim, não pergunta de novo;
 *  - Enter fora de campo de busca (type_text com submit, quick "aperta enter"/"envia") = enviar;
 *  - links: esquemas perigosos recusados; dado da tela indo para site que o usuário não citou → pergunta;
 *  - quick: as mesmas regras (o comando é interpretado pelo CommandParser antes de rodar).
 *
 * Ligação (AgentService): `val gate = GuardGate(this, prefs, this, { live.isActive }, { prefs.protectApps }, { router.find(it)... })`,
 * `agent = ClaudeAgent(prefs, reader, actions, gate.wrap(this))`, `agent.gate = gate`, `reader.onObserve = gate::sawScreen`,
 * `onUserText → gate.heard(text)`. Ver PATCHES.md.
 */
class GuardGate(
    private val svc: AccessibilityService,
    private val prefs: Prefs,
    /** A interface REAL (AgentService): é por ela que o app pergunta. */
    private val ui: ClaudeAgent.Ui,
    /** true = voz em tempo real (Gemini): a pergunta volta pelo Gemini e o "sim" chega num pedido novo. */
    private val live: () -> Boolean = { false },
    private val protectApps: () -> Boolean = { true },
    /** Alvo que o LocalRouter tocaria para um "toca em X" (ferramenta quick). null = só o LocalRouter decide. */
    private val find: ((String) -> AccessibilityNodeInfo?)? = null
) : ActionGate {

    val approvals = Guard.Approvals()
    private val heardLines = Guard.Heard()
    private val seen = Guard.SeenTokens()
    @Volatile private var lastCommand: String? = null
    private val denied = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Transcrição da voz do usuário no modo Gemini (AgentService.onUserText). */
    fun heard(text: String) = heardLines.add(text)

    /** Texto de cada tela lida pelo ScreenReader (para a checagem de links). */
    fun sawScreen(text: String) = seen.add(text)

    /** "parar"/fim da sessão: nenhuma liberação sobrevive. */
    fun reset() { approvals.clear(); denied.clear(); heardLines.clear(); lastCommand = null }
    /** Cada execução nova do agente é um comando novo (um segundo "sim" igual ao anterior não pode travar). */
    fun beginRun() { lastCommand = null }

    /**
     * Interface para o ClaudeAgent: igual à real, mas registra as perguntas do PRÓPRIO modelo (ask_user).
     * Se o usuário disse "sim" a "Posso enviar a mensagem para a Maria?", o toque em "Enviar" não pergunta de novo.
     */
    fun wrap(inner: ClaudeAgent.Ui): ClaudeAgent.Ui = object : ClaudeAgent.Ui by inner {
        override fun ask(question: String): String? {
            val ans = try { inner.ask(question) } catch (e: ClaudeAgent.NeedsUser) {
                // Modo Gemini: a resposta virá como um novo pedido; guarda a pergunta para conferir depois.
                approvals.request("", "", question, lastCommand.orEmpty(), byModel = true, strict = true)
                throw e
            }
            when (Guard.reply(ans, strict = true)) {
                Guard.Reply.YES -> approvals.grantCategories(question, strictYes = true)
                Guard.Reply.SOFT -> approvals.grantCategories(question, strictYes = false)
                else -> {}
            }
            return ans
        }
    }

    override fun check(tool: String, node: AccessibilityNodeInfo?, text: String?, url: String?, command: String): String? {
        return try {
            newCommand(command)
            when (tool) {
                "tap", "long_press", "tap_xy" -> touch(node)
                "type_text" -> type(node, text.orEmpty(), submit = false)
                "type_text_submit" -> type(node, text.orEmpty(), submit = true)
                "submit" -> type(node, "", submit = true)
                "open_url" -> link(url ?: text.orEmpty(), command)
                "quick" -> quick(text.orEmpty(), command)
                else -> null
            }
        } catch (e: ClaudeAgent.NeedsUser) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            // A trava não conseguiu olhar o elemento (a tela mudou no meio): não age às cegas; o modelo olha de novo e repete.
            JLog.e("GUARD", "erro interno em $tool: ${e.javaClass.simpleName}")
            "Não executado: não consegui conferir esse elemento agora. Olhe a tela de novo e repita se for o caso."
        }
    }

    override fun quiet(tool: String, node: AccessibilityNodeInfo?): Boolean = try {
        when (tool) {
            "tap", "long_press" -> {
                val pkg = node?.packageName?.toString() ?: NodeGuard.foregroundPkg(svc)
                node != null && !(protectApps() && Guard.isProtectedApp(pkg)) && Guard.sensitive(NodeGuard.pieces(node), agent = true) == null
            }
            else -> false
        }
    } catch (_: Exception) { false }

    // ---------- pedido novo: talvez seja a resposta à pergunta anterior (modo Gemini) ----------

    private fun newCommand(command: String) {
        if (command == lastCommand) return
        lastCommand = command
        denied.clear(); approvals.newCommand()
        val p = approvals.pending ?: return
        when (val r = Guard.reply(command, p.strict)) {
            Guard.Reply.YES, Guard.Reply.SOFT -> {
                // SOFT = "ok"/"isso" numa pergunta estrita: só libera o que não é estrito (enviar, ligar).
                val strictYes = r == Guard.Reply.YES
                if (live() && !voiceConfirms(p.at, strict = strictYes && p.strict)) {
                    JLog.i("GUARD", "\"sim\" do Gemini sem confirmação na voz do usuário: vou perguntar de novo")
                    approvals.drop()
                } else {
                    approvals.resolve(true, strictYes = strictYes)
                    JLog.i("GUARD", "confirmação recebida (${p.cat.ifEmpty { "pergunta do modelo" }})")
                }
            }
            Guard.Reply.NO -> { approvals.resolve(false); if (p.key.isNotEmpty()) denied.add(p.key) }
            Guard.Reply.OTHER -> approvals.drop()
        }
    }

    /**
     * Modo Gemini: confere na transcrição da VOZ DO USUÁRIO (depois da pergunta) se ele disse sim.
     * Sem transcrição nenhuma (atrasada ou desligada) espera até 1,2 s; se continuar vazia, aceita (não trava o uso).
     */
    private fun voiceConfirms(askedAt: Long, strict: Boolean): Boolean {
        val h = heardSince(askedAt)
        if (h.isBlank()) { JLog.i("GUARD", "sem transcrição da resposta; aceitando o sim do Gemini"); return true }
        return Guard.userReallyConfirmed(h, strict)
    }

    private fun heardSince(askedAt: Long): String {
        var h = heardLines.since(askedAt)
        var waited = 0
        while (h.isBlank() && waited < 1200) { Thread.sleep(100); waited += 100; h = heardLines.since(askedAt) }
        return h
    }

    /**
     * Para as perguntas do LocalRouter no modo Gemini (AgentService liga em router.voiceCheck).
     * kind: "sim" | "sim-estrito" (confirmação) ou "escolha" (qual contato: basta ele ter falado e não ter negado).
     */
    fun voiceOk(askedAt: Long, kind: String): Boolean = when (kind) {
        "escolha" -> heardSince(askedAt).let { h -> h.isBlank() || !Guard.hasNegation(h) }
        else -> voiceConfirms(askedAt, strict = kind == "sim-estrito")
    }

    // ---------- toques ----------

    private fun touch(node: AccessibilityNodeInfo?): String? {
        val pkg = node?.packageName?.toString() ?: NodeGuard.foregroundPkg(svc)
        if (protectApps() && (Guard.isProtectedApp(pkg) || (node == null && NodeGuard.protectedVisible(svc)))) {
            JLog.i("GUARD", "toque recusado: app protegido ($pkg)")
            return Guard.PROTECTED_REFUSAL
        }
        if (node == null) return null
        val hit = Guard.sensitive(NodeGuard.pieces(node), agent = true) ?: return null
        return confirm(hit.cat, hit.label, pkg, node, draft = if (hit.cat == "enviar") NodeGuard.draftNear(svc, node) else null)
    }

    private fun confirm(cat: String, label: String, pkg: String?, node: AccessibilityNodeInfo?, draft: String? = null): String? {
        if (!Guard.always(cat) && !prefs.confirmSensitive) return null
        val key = "${pkg.orEmpty()}|$cat|${CommandParser.norm(label)}"
        if (key in denied) return "Recusado: o usuário já disse não para “${label.take(40)}”. Não tente de novo; encerre com finish."
        if (approvals.consume(key, cat)) { JLog.i("GUARD", "liberado por confirmação anterior ($cat)"); return null }
        if (approvals.askedTooMuch()) return "Recusado: já pedi confirmação demais neste pedido. Encerre com finish e peça ao usuário para repetir."
        val strict = Guard.isStrict(cat)
        val q = question(cat, label, pkg, draft)
        approvals.request(key, cat, q, lastCommand.orEmpty(), byModel = false, strict = strict)
        JLog.i("GUARD", "pedindo confirmação: $cat “${label.take(40)}” em $pkg")
        var ans = ui.ask(q)                       // modo Gemini: lança NeedsUser (o pedido fica pendente)
        var r = Guard.reply(ans, strict)
        if (r == Guard.Reply.SOFT) { ans = ui.ask("Diga “sim” para confirmar ou “não” para cancelar."); r = Guard.reply(ans, strict) }
        approvals.drop()
        return when (r) {
            Guard.Reply.YES -> {
                // A tela pode ter mudado enquanto o usuário respondia: confere que o botão ainda é o mesmo.
                if (node != null && !stillSame(node, cat, label)) "Recusado: a tela mudou enquanto eu perguntava; não toquei. Olhe a tela de novo."
                else { JLog.i("GUARD", "confirmado ($cat)"); null }
            }
            Guard.Reply.NO -> { denied.add(key); "O usuário NÃO autorizou (“${label.take(40)}”). Não tente de novo; encerre com finish." }
            else -> { denied.add(key); "O usuário não confirmou (respondeu outra coisa ou não respondeu). Não faça isso; encerre com finish." }
        }
    }

    private fun stillSame(node: AccessibilityNodeInfo, cat: String, label: String): Boolean = try {
        if (!node.refresh()) false
        else if (cat == "enviar" && node.isEditable) true
        else NodeGuard.pieces(node).any { CommandParser.norm(it) == CommandParser.norm(label) }
    } catch (_: Exception) { false }

    private fun question(cat: String, label: String, pkg: String?, draft: String?): String {
        val app = appLabel(pkg)?.let { " no $it" } ?: ""
        val l = label.trim().take(40)
        return when (cat) {
            // No modo Gemini a pergunta volta para o Google: não leva o texto da mensagem.
            "enviar" -> if (draft != null && !live()) "Envio “${draft.take(60)}”$app?" else "Toco em “$l”$app para enviar?"
            "ligar" -> "Toco em “$l”$app para fazer a ligação?"
            "permitir" -> "Toco em “$l”$app? Isso dá uma permissão ou aceita algo."
            "sistema" -> "Toco em “$l”? Isso desliga ou reinicia o aparelho."
            "link" -> label.trim()          // a própria pergunta montada pelo Guard.uri (inteira)
            else -> "Toco em “$l”$app?"
        }
    }

    private fun appLabel(pkg: String?): String? = try {
        if (pkg == null) null else svc.packageManager.getApplicationLabel(svc.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { null }

    // ---------- digitação ----------

    private fun type(node: AccessibilityNodeInfo?, text: String, submit: Boolean): String? {
        val target = node?.let { NodeGuard.editableIn(it) ?: it } ?: NodeGuard.focusedEditable(svc)
        val pkg = target?.packageName?.toString() ?: NodeGuard.foregroundPkg(svc)
        if (protectApps() && Guard.isProtectedApp(pkg)) return Guard.PROTECTED_REFUSAL
        if (target != null && NodeGuard.isSecretField(target)) { JLog.i("GUARD", "digitação recusada: campo secreto"); return Guard.SECRET_FIELD_MSG }
        Guard.forbiddenText(text)?.let { JLog.i("GUARD", "digitação recusada: número de cartão"); return it }
        if (submit && (target == null || !NodeGuard.isSearchField(target)))
            return confirm("enviar", "Enviar", pkg, null, draft = text.ifBlank { target?.let { NodeGuard.draftNear(svc, it) } ?: "" }.ifBlank { null })
        return null
    }

    // ---------- links ----------

    private fun link(raw: String, command: String): String? {
        val v = Guard.uri(raw, fromAgent = true, userCommand = command, seen = seen.tokens(), screenText = NodeGuard.visibleText(svc))
        return when (v.kind) {
            Guard.Kind.ALLOW -> null
            Guard.Kind.DENY -> { JLog.i("GUARD", "link recusado (${raw.substringBefore(':').take(20)}:)"); v.message }
            Guard.Kind.CONFIRM -> confirm("link", v.message, "url:" + v.host, null)
        }
    }

    // ---------- ferramenta quick (comando rápido escrito pelo modelo) ----------

    private fun quick(cmdText: String, command: String): String? {
        val cmd = try { CommandParser.parse(cmdText) } catch (_: Exception) { null } ?: return null
        val touches = cmd is Cmd.Tap || cmd is Cmd.Type || cmd is Cmd.Field || cmd is Cmd.Number || cmd is Cmd.OpenApp ||
                cmd is Cmd.WebSearch || cmd is Cmd.Camera
        if (touches && protectApps() && Guard.isProtectedApp(NodeGuard.foregroundPkg(svc))) return Guard.PROTECTED_REFUSAL
        return when (cmd) {
            is Cmd.OpenUrl -> link(cmd.url, command)
            is Cmd.Number -> "Recusado: pelo agente, use tap com o id do elemento (os números da tela são só para o usuário)."
            is Cmd.Type -> type(null, cmd.text, submit = cmd.submit)
            is Cmd.Field -> when (cmd.action) {
                "send" -> { val f = NodeGuard.focusedEditable(svc); confirm("enviar", "Enviar", f?.packageName?.toString() ?: NodeGuard.foregroundPkg(svc), null, draft = f?.let { NodeGuard.draftNear(svc, it) }) }
                "enter" -> type(null, "", submit = true)
                else -> null
            }
            is Cmd.Tap -> find?.invoke(cmd.target)?.let { touch(it) }
            is Cmd.OpenApp -> find?.invoke(cmd.name)?.let { n -> Guard.sensitive(NodeGuard.pieces(n), agent = true)?.let { touch(n) } }
            else -> null
        }
    }
}
