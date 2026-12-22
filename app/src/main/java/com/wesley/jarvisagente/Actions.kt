package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ações físicas no aparelho: tocar, rolar, digitar, abrir apps, botões do sistema.
 * Chame FORA da thread principal (os gestos esperam a confirmação do sistema, que chega na thread principal).
 */
class Actions(private val service: AccessibilityService) {

    /**
     * Avisado antes/depois de cada gesto injetado. Quem tem janela TOCÁVEL por cima de tudo (a bolha, a pílula de
     * confirmação) usa isto para não receber o toque do próprio agente: um toque por coordenada embaixo da bolha
     * desligaria a escuta, e embaixo do "Sim" confirmaria sozinho uma ação sensível. O Overlay implementa.
     */
    interface GestureGuard {
        /** xs/ys = onde cada dedo encosta (só o primeiro toque decide qual janela recebe o gesto). Pode bloquear ~50 ms. */
        fun beforeGesture(xs: FloatArray, ys: FloatArray)
        fun afterGesture()
    }

    @Volatile var guard: GestureGuard? = null

    // ---------- tela ----------

    /** Tela inteira (na rotação atual). */
    fun screenBounds(): Rect = service.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    /**
     * Janela do app ativo (tela dividida, janela flutuante, DeX); sem ela, a tela inteira.
     * Na tela dividida lado a lado, o meio da TELA é a divisória: gestos têm de ser feitos dentro da janela do app.
     */
    fun appBounds(): Rect {
        val scr = screenBounds()
        try {
            val ws = service.windows
            val w = ws.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
                ?: ws.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }
                ?: ws.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (w != null) {
                val r = Rect(); w.getBoundsInScreen(r)
                val min = 120 * service.resources.displayMetrics.density
                if (r.intersect(scr) && r.width() >= min && r.height() >= min) return r
            }
        } catch (_: Exception) { }
        return scr
    }

    // ---------- elementos ----------

    /**
     * O nó ainda existe, está visível e mostra o mesmo texto? (atualiza os dados dele). Nó velho = a tela mudou desde
     * que foi lido. O texto importa porque uma lista que rolou REAPROVEITA a mesma view para outro item: refresh()
     * dá certo, mas o item é outro (ex.: o Claude manda "rola" e "toca no [12]" da mesma observação).
     * Campo editável pode mudar de texto (não conta).
     */
    fun fresh(n: AccessibilityNodeInfo): Boolean = try {
        val before = if (n.isEditable) null else n.text?.toString()?.takeIf { it.isNotBlank() }
        n.refresh() && n.isVisibleToUser && (before == null || n.text?.toString() == before)
    } catch (_: Exception) { false }

    /** Parte do nó que está dentro da tela; null se estiver toda fora. */
    fun visibleRect(n: AccessibilityNodeInfo): Rect? {
        val r = Rect(); n.getBoundsInScreen(r)
        return if (r.intersect(screenBounds()) && r.width() > 0 && r.height() > 0) r else null
    }

    /**
     * Toca num elemento. Devolve false, SEM tocar, se o nó sumiu (tela mudou), está fora da tela, está desativado,
     * ou se o toque por coordenada cairia em outra janela que está por cima dele.
     * Ordem: ACTION_CLICK no próprio nó; senão no ancestral clicável mais próximo (até 6 níveis), desde que não seja
     * um contêiner do tamanho da tela; senão toque por coordenada no centro da parte visível do nó.
     */
    fun tapNode(n: AccessibilityNodeInfo): Boolean {
        if (!fresh(n)) return false
        val r = visibleRect(n) ?: return false
        val scr = screenBounds()
        val half = scr.width().toLong() * scr.height() / 2
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable) {
                if (!cur.isEnabled) return false                         // botão desativado: não sobe para o pai
                val cr = Rect(); cur.getBoundsInScreen(cr)
                val huge = hops > 0 && cr.width().toLong() * cr.height() > half
                if (!huge && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break                                                    // contêiner gigante ou clique recusado
            }
            cur = cur.parent; hops++
        }
        if (coveredAt(n, r.centerX(), r.centerY())) return false
        return tapXY(r.exactCenterX(), r.exactCenterY())
    }

    /** Toque longo (mesmas regras do tapNode). */
    fun longPressNode(n: AccessibilityNodeInfo): Boolean {
        if (!fresh(n)) return false
        val r = visibleRect(n) ?: return false
        val scr = screenBounds()
        val half = scr.width().toLong() * scr.height() / 2
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 3) {
            if (cur.isLongClickable) {
                if (!cur.isEnabled) return false
                val cr = Rect(); cur.getBoundsInScreen(cr)
                val huge = hops > 0 && cr.width().toLong() * cr.height() > half   // ex.: área de trabalho do launcher
                if (!huge && cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
                break
            }
            cur = cur.parent; hops++
        }
        if (coveredAt(n, r.centerX(), r.centerY())) return false
        return gesture(r.exactCenterX(), r.exactCenterY(), r.exactCenterX(), r.exactCenterY(), 800)
    }

    /** O ponto (x,y) do nó está embaixo de outra janela (diálogo, teclado, painel)? Só para toques por coordenada. */
    private fun coveredAt(n: AccessibilityNodeInfo, x: Int, y: Int): Boolean = try {
        val mine = n.window
        if (mine == null) false else service.windows.any { w ->
            w.id != mine.id && w.layer > mine.layer && w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    Rect().also { w.getBoundsInScreen(it) }.contains(x, y)
        }
    } catch (_: Exception) { false }

    /**
     * Escreve o texto no campo, SUBSTITUINDO o que houver (ferramenta type_text do Claude).
     * Recusa campo de senha (o agente nunca digita senhas) e nó que sumiu.
     */
    fun typeText(n: AccessibilityNodeInfo, text: String, submit: Boolean): Boolean {
        if (!fresh(n)) return false
        var target = n
        if (!target.isEditable) findEditable(n, 0)?.let { target = it }
        if (target.isPassword) return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val ok = putText(target, text)
        if (submit && ok) {
            Thread.sleep(250)
            target.refresh()
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    /**
     * Insere no cursor (ou no lugar do trecho selecionado), como um teclado faria: "digita X" não apaga mais o que já
     * estava escrito. atEnd = no fim ("acrescenta X"). Campo vazio ou mostrando só a dica = escreve o texto.
     * Recusa campo de senha.
     */
    fun insertText(n: AccessibilityNodeInfo, text: String, atEnd: Boolean = false): Boolean {
        if (!fresh(n) || !n.isEditable || n.isPassword) return false
        val raw = n.text?.toString().orEmpty()
        val hint = n.hintText?.toString()
        val showingHint = n.isShowingHintText || (hint != null && raw == hint)
        val cur = if (showingHint) "" else raw
        val a = if (atEnd) cur.length else n.textSelectionStart
        val b = if (atEnd) cur.length else n.textSelectionEnd
        val (value, caret) = TextInsert.insert(cur, a, b, text)
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!setText(n, value)) return false
        if (caret < value.length) {
            n.refresh()
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
            })
        }
        return true
    }

    /** Quando a última janela abriu ou fechou (uptime). Quem recebe os eventos da tela é o LocalRouter. */
    @Volatile var windowAt: () -> Long = { 0L }

    /**
     * Troca o texto do campo por [value] e confere se ficou: tela que ainda está abrindo aceita o texto e não guarda, ou guarda e
     * apaga logo depois, e o app respondia "feito" com o campo vazio. Tela trocada por outra depois de escrever conta como escrito.
     */
    fun putText(n: AccessibilityNodeInfo, value: String): Boolean {
        fun shown() = if (n.isShowingHintText) "" else n.text?.toString().orEmpty()
        n.refresh()
        val before = shown()
        if (value == before) return true
        fun kept() = !n.refresh() || shown() != before
        val opening = SystemClock.uptimeMillis() - windowAt() < 2_500
        repeat(4) { i ->
            setText(n, value)
            var ok = kept()
            val end = SystemClock.uptimeMillis() + 300
            while (!ok && SystemClock.uptimeMillis() < end) { Thread.sleep(50); ok = kept() }
            if (ok && opening) { Thread.sleep(300); ok = kept() }
            if (ok) { if (i > 0) JLog.i("ACAO", "O campo só guardou o texto na ${i + 1}ª vez"); return true }
        }
        JLog.i("ACAO", "O campo não guardou o texto")
        return false
    }

    private fun setText(n: AccessibilityNodeInfo, text: String): Boolean =
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })

    /**
     * Campo onde "digita X" deve escrever: o que tem o foco de entrada (em qualquer janela); sem foco, o ÚNICO campo
     * editável visível da janela ativa. Vários campos e nenhum com foco = null (não adivinha: o Claude decide).
     */
    fun focusedEditable(): AccessibilityNodeInfo? {
        try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { f ->
                if (f.isEditable && f.packageName?.toString() != service.packageName) return f
            }
        } catch (_: Exception) { }
        val root = service.rootInActiveWindow ?: return null
        if (root.packageName?.toString() == service.packageName) return null
        var found: AccessibilityNodeInfo? = null
        var count = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>(); stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 800) {
            val n = stack.removeLast(); visited++
            if (!n.isVisibleToUser) continue
            if (n.isEditable) { count++; if (found == null) found = n; if (count > 1) return null; continue }
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.addLast(it) }
        }
        return found
    }

    private fun findEditable(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        if (depth > 12) return null
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findEditable(c, depth + 1)?.let { return it }
        }
        return null
    }

    /** Rola o contêiner do nó (ação de acessibilidade na direção certa); sem contêiner, desliza dentro da janela do app. */
    fun scroll(direction: String, node: AccessibilityNodeInfo?): Boolean {
        if (node != null && fresh(node)) {
            var cur: AccessibilityNodeInfo? = node
            var hops = 0
            while (cur != null && hops < 8) {
                if (cur.isScrollable) {
                    if (scrollNode(cur, direction)) return true
                    val r = visibleRect(cur)
                    return if (r != null && r.width() > 200 && r.height() > 200) swipeIn(r, direction) else swipe(direction)
                }
                cur = cur.parent; hops++
            }
        }
        return swipeOrColumn(direction)
    }

    /** Hora (uptime) da última vez que algo ROLOU num app; o AgentService liga aos eventos de acessibilidade. */
    @Volatile var lastMoveAt: () -> Long = { 0L }

    /**
     * Desliza no meio do app (o caminho rápido de sempre). Se NADA se mexeu, a coluna do meio não rola: na tela larga do tablet
     * (Configurações, e-mail, conversas) a lista fica na coluna da esquerda. Aí rola a coluna que ainda pode andar.
     */
    fun swipeOrColumn(direction: String): Boolean {
        val t0 = SystemClock.uptimeMillis()
        val ok = swipe(direction)
        if (direction != "down" && direction != "up") return ok
        val end = SystemClock.uptimeMillis() + 260          // os eventos chegam com até 100 ms de atraso
        while (SystemClock.uptimeMillis() < end) { if (lastMoveAt() >= t0) return ok; Thread.sleep(20) }
        val col = scrollables(direction).firstOrNull() ?: return ok
        return scrollNode(col, direction) || ok
    }

    /** Nada andou desde [since] porque a lista da tela acabou (só volta para o outro lado). */
    fun ended(direction: String, since: Long): Boolean =
        lastMoveAt() < since && scrollables(direction).isEmpty() && scrollables(if (direction == "down") "up" else "down").isNotEmpty()

    /**
     * Listas da janela do app ativo que ainda andam nessa direção, a que está no meio da tela primeiro e depois da maior para a
     * menor. Uma lista dentro de outra não entra (rola a de fora).
     */
    fun scrollables(direction: String): List<AccessibilityNodeInfo> {
        val root = service.rootInActiveWindow ?: return emptyList()
        val scr = screenBounds()
        val found = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        var count = 0
        fun go(n: AccessibilityNodeInfo, depth: Int) {
            if (++count > 1200 || depth > 40 || !n.isVisibleToUser) return
            if (n.isScrollable && canScroll(n, direction)) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.intersect(scr) && r.width() >= scr.width() / 8 && r.height() >= scr.height() / 5) { found.add(n to r); return }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { go(it, depth + 1) }
        }
        go(root, 0)
        val b = appBounds()
        return found.sortedWith(compareByDescending<Pair<AccessibilityNodeInfo, Rect>> { it.second.contains(b.centerX(), b.centerY()) }
            .thenByDescending { it.second.width().toLong() * it.second.height() }).map { it.first }
    }

    /** O contêiner diz que ainda anda nessa direção? (as listas do Android só oferecem a ação enquanto há o que ver) */
    fun canScroll(n: AccessibilityNodeInfo, direction: String): Boolean {
        val exact = when (direction) {
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
        }
        val generic = if (direction == "down" || direction == "right") AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
                      else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
        val ids = n.actionList.map { it.id }
        if (exact.id in ids) return true
        // para os lados: quem oferece as direções exatas e não esta já chegou no fim
        if (direction == "left" || direction == "right") return generic.id in ids &&
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id !in ids && AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id !in ids
        // só "para frente/para trás": pode ser um carrossel deitado; a direção exata existe nas listas que andam nos dois sentidos
        val sideways = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in ids || AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in ids ||
                (n.collectionInfo?.let { it.rowCount == 1 && it.columnCount > 1 } ?: false)
        return generic.id in ids && !sideways
    }

    /** ACTION_SCROLL_DOWN/UP/LEFT/RIGHT quando o contêiner oferece; senão para frente/para trás. */
    fun scrollNode(n: AccessibilityNodeInfo, direction: String): Boolean {
        val dirAction = when (direction) {
            "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            else -> return false
        }
        if (n.actionList.any { it.id == dirAction.id } && n.performAction(dirAction.id)) return true
        val generic = if (direction == "down" || direction == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                      else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        return n.performAction(generic)
    }

    /**
     * Rola a lista até acabar. Para quando ela não oferece mais a ação OU quando aceita e não sai do lugar: há telas (a das
     * Configurações, por exemplo) que aceitam "rolar para cima" já no topo, e o app repetia a ação 40 vezes à toa (4 a 11 s).
     */
    fun scrollToEnd(n: AccessibilityNodeInfo, direction: String) {
        var still = 0
        var sig = childrenSig(n)
        for (i in 0 until 60) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val t0 = SystemClock.uptimeMillis()
            if (!scrollNode(n, direction)) return
            val end = t0 + 260                                     // o evento chega com até 100 ms de atraso
            while (SystemClock.uptimeMillis() < end && lastMoveAt() < t0) Thread.sleep(15)
            if (lastMoveAt() >= t0) { still = 0; Thread.sleep(40) }
            else {
                val now = childrenSig(n)                           // app que rola sem avisar: olha se os itens mudaram de lugar
                if (now != sig) still = 0 else if (++still >= 2) return
                sig = now
            }
            try { if (!n.refresh() || !canScroll(n, direction)) return } catch (_: Exception) { return }
        }
    }

    /** Onde estão e o que dizem os primeiros itens da lista (lidos de novo no app). */
    private fun childrenSig(n: AccessibilityNodeInfo): Int = try {
        var h = n.childCount
        val r = Rect()
        for (i in 0 until minOf(3, n.childCount)) {
            val c = n.getChild(i) ?: continue
            c.refresh(); c.getBoundsInScreen(r)
            h = (h * 31 + r.top) * 31 + r.left
            h = h * 31 + (c.text?.hashCode() ?: c.contentDescription?.hashCode() ?: 0)
        }
        h
    } catch (_: Exception) { 0 }

    /** "down" = ver o conteúdo de baixo (o dedo sobe). Feito dentro da janela do app ativo. */
    fun swipe(direction: String): Boolean = swipeIn(appBounds(), direction)

    /** Deslize dentro de um retângulo (janela do app, painel rápido, lista). */
    fun swipeIn(b: Rect, direction: String): Boolean {
        val l = b.left.toFloat(); val t = b.top.toFloat(); val w = b.width().toFloat(); val h = b.height().toFloat()
        return when (direction) {
            "down" -> gesture(l + w / 2, t + h * 0.72f, l + w / 2, t + h * 0.30f, 350)
            "up" -> gesture(l + w / 2, t + h * 0.30f, l + w / 2, t + h * 0.72f, 350)
            "right" -> gesture(l + w * 0.80f, t + h / 2, l + w * 0.20f, t + h / 2, 300)
            "left" -> gesture(l + w * 0.20f, t + h / 2, l + w * 0.80f, t + h / 2, 300)
            else -> false
        }
    }

    fun tapXY(x: Float, y: Float): Boolean = gesture(x, y, x, y, 60)

    /** Pinça com dois dedos no centro da janela do app ativo (zoom). */
    fun pinch(zoomIn: Boolean): Boolean {
        val b = appBounds()
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val side = minOf(b.width(), b.height()).toFloat()
        val near = side * 0.08f; val far = side * 0.38f
        val s = if (zoomIn) near else far
        val e = if (zoomIn) far else near
        val maxX = (screenBounds().width() - 1).toFloat().coerceAtLeast(0f)
        fun clampX(v: Float) = v.coerceIn(0f, maxX)
        val p1 = Path().apply { moveTo(clampX(cx - s), cy); lineTo(clampX(cx - e), cy) }
        val p2 = Path().apply { moveTo(clampX(cx + s), cy); lineTo(clampX(cx + e), cy) }
        return try {
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p1, 0, 400))
                .addStroke(GestureDescription.StrokeDescription(p2, 0, 400))
                .build()
            dispatch(g, floatArrayOf(clampX(cx - s), clampX(cx + s)), floatArrayOf(cy, cy), 400)
        } catch (e: IllegalArgumentException) { false } catch (e: IllegalStateException) { false }
    }

    /**
     * Um dedo de (x1,y1) a (x2,y2). Coordenadas são limitadas à tela: a documentação de StrokeDescription exige
     * caminho sem coordenada negativa (senão lança exceção).
     */
    fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val scr = screenBounds()
        val mx = (scr.width() - 1).toFloat().coerceAtLeast(0f); val my = (scr.height() - 1).toFloat().coerceAtLeast(0f)
        val ax = x1.coerceIn(0f, mx); val ay = y1.coerceIn(0f, my)
        val bx = x2.coerceIn(0f, mx); val by = y2.coerceIn(0f, my)
        val d = durationMs.coerceIn(1L, 59_000L)
        return try {
            val path = Path().apply { moveTo(ax, ay); if (ax != bx || ay != by) lineTo(bx, by) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, d))
                .build()
            dispatch(g, floatArrayOf(ax), floatArrayOf(ay), d)
        } catch (e: IllegalArgumentException) { false } catch (e: IllegalStateException) { false }
    }

    private fun dispatch(g: GestureDescription, xs: FloatArray, ys: FloatArray, durationMs: Long): Boolean {
        val gd = guard
        try {
            gd?.beforeGesture(xs, ys)
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val dispatched = service.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { ok.set(true); latch.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
            }, null)
            if (!dispatched) return false
            latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
            return ok.get()
        } finally {
            gd?.afterGesture()
        }
    }

    // ---------- sistema ----------

    fun global(action: Int): Boolean = service.performGlobalAction(action)

    fun back() = global(AccessibilityService.GLOBAL_ACTION_BACK)
    fun home(): Boolean {
        val from = frontPkg()
        return global(AccessibilityService.GLOBAL_ACTION_HOME).also { if (it) lastLaunch = Launch(HOME, from, SystemClock.uptimeMillis()) }
    }
    fun recents() = global(AccessibilityService.GLOBAL_ACTION_RECENTS)
    fun notifications() = global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
    fun quickSettings() = global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
    fun takeScreenshotToGallery() = global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)

    /** Fecha o painel de notificações/rápido. GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE só existe no Android 12+. */
    fun dismissShade(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return back()
        if (global(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)) return true
        // O Android recusa a ação enquanto não anota que o painel abriu ("abre as notificações" e logo "fecha"): aí o voltar fecha.
        return shadeOpen() && back()
    }

    /** O painel de notificações (ou o rápido) está aberto: a janela dele toma a tela, a barra de status é só uma faixa. */
    fun shadeOpen(): Boolean = try {
        val scr = screenBounds()
        service.windows.any { w ->
            val r = Rect(); w.getBoundsInScreen(r)
            w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM && r.height() > scr.height() * 0.4 &&
                w.root?.packageName?.toString() == "com.android.systemui"
        }
    } catch (_: Exception) { false }

    data class AppEntry(val label: String, val norm: String, val pkg: String)

    @Volatile private var appsCache: List<AppEntry>? = null
    @Volatile private var appsAt = 0L

    /** Apps com ícone. Guardado por 60 s (ler os rótulos de ~200 apps custa dezenas de ms a cada "abre X"). */
    fun installedApps(): List<AppEntry> {
        val now = SystemClock.elapsedRealtime()
        appsCache?.let { if (now - appsAt < 60_000) return it }
        val pm = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val infos = if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
                    else @Suppress("DEPRECATION") pm.queryIntentActivities(intent, 0)   // ResolveInfoFlags é API 33; minSdk é 30
        val list = infos.map {
            val label = it.loadLabel(pm).toString()
            AppEntry(label, normalize(label), it.activityInfo.packageName)
        }.distinctBy { it.pkg }
        appsCache = list; appsAt = now
        return list
    }

    /** Procura o app pelo nome falado. strict = só aceita casamento quase exato. */
    fun findApp(name: String, strict: Boolean): AppEntry? {
        val whole = normalize(name).removePrefix("app ").removePrefix("aplicativo ").trim()
        if (whole.isEmpty()) return null
        val apps = installedApps()
        apps.firstOrNull { it.pkg == name.trim() }?.let { return it }
        apps.firstOrNull { it.norm == whole }?.let { return it }          // "Meu Vivo", "Meus arquivos": o nome é esse mesmo
        val q = whole.replace(LEAD_ART, "")
        apps.firstOrNull { it.norm == q }?.let { return it }
        ALIASES[q]?.let { alias -> apps.firstOrNull { a -> alias.any { a.pkg == it || a.norm == it } }?.let { return it } }
        if (strict) return null
        apps.filter { it.norm.startsWith(q) || q.startsWith(it.norm) }.minByOrNull { it.norm.length }?.let { return it }
        return apps.filter { it.norm.contains(q) }.minByOrNull { it.norm.length }
    }

    fun launch(app: AppEntry): Boolean {
        if (launchPackage(app.pkg)) return true
        appsCache = null   // app desinstalado/desativado desde a última leitura
        return false
    }

    /** Traz o app para a frente (se já está aberto, volta à tarefa dele como o launcher faz). */
    fun launchPackage(pkg: String): Boolean {
        // o próprio Jarvis tem dois ícones ("Jarvis Ouvir" liga e desliga a escuta): por voz, é sempre a tela dele
        val i = if (pkg == service.packageName) Intent(service, MainActivity::class.java)
                else service.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val from = frontPkg()
        return try { service.startActivity(i); lastLaunch = Launch(pkg, from, SystemClock.uptimeMillis()); onLaunch(pkg); true } catch (_: Exception) { false }
    }

    /** O que o Jarvis acabou de abrir ([pkg]; HOME = tela inicial) e o que estava na frente antes. */
    class Launch(val pkg: String, val from: String?, val at: Long)

    @Volatile private var lastLaunch: Launch? = null
    @Volatile var onLaunch: (String) -> Unit = {}

    /**
     * App que o Jarvis mandou abrir há menos de 2,5 s. Enquanto a janela dele não aparece, quem está na frente ainda é o app
     * antigo, e o comando seguinte ("fecha", "volta pro app anterior", "resolve isso") mirava o app errado.
     */
    fun justLaunched(): String? = lastLaunch?.takeIf { SystemClock.uptimeMillis() - it.at < 2_500 }?.pkg

    fun lastLaunchAt(): Long = lastLaunch?.at ?: 0L

    /** O app que o Jarvis abriu ainda não apareceu: na frente continua o de antes. */
    fun stillOpening(front: String?): Boolean {
        val l = lastLaunch ?: return false
        if (SystemClock.uptimeMillis() - l.at >= 2_500 || l.pkg == l.from || l.pkg == HOME) return false
        return front == null || (front == l.from && front != l.pkg)
    }

    private fun frontPkg(): String? = try {
        service.rootInActiveWindow?.packageName?.toString()?.takeIf { it != service.packageName }
    } catch (_: Exception) { null }

    fun openUri(uri: String): Boolean {
        // [A6b] intent:, file:, content:, javascript:, pagamento, tel: com */# etc. nunca abrem, peça quem pedir.
        if (Guard.uri(uri, fromAgent = false).kind == Guard.Kind.DENY) { JLog.i("ACOES", "link recusado (${uri.substringBefore(':').take(20)}:)"); return false }
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            service.startActivity(i); true
        } catch (_: Exception) { false }
    }

    fun openSettings(action: String): Boolean = try {
        service.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    fun setAlarm(hour: Int, minute: Int, label: String? = null): Boolean {
        if (hour !in 0..23 || minute !in 0..59) return false
        return try {
            service.startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .apply { if (!label.isNullOrBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (_: Exception) { false }
    }

    /** EXTRA_LENGTH aceita de 1 a 86.400 s (24 h). */
    fun setTimer(seconds: Int, label: String? = null): Boolean {
        if (seconds !in 1..86_400) return false
        return try {
            service.startActivity(Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .apply { if (!label.isNullOrBlank() && label != "Jarvis") putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
        } catch (_: Exception) { false }
    }

    /** [A6b] Elemento real que está em (x, y): o GuardGate confere toques por coordenada (tap_xy) por ele. */
    fun nodeAt(x: Float, y: Float): AccessibilityNodeInfo? = NodeGuard.nodeAt(service, x, y)

    fun copyText(text: String) {
        val cm = service.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Jarvis", text))
    }

    fun torch(on: Boolean): Boolean {
        return try {
            val cm = service.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, on); true
        } catch (_: Exception) { false }
    }

    fun volume(up: Boolean) {
        val am = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    companion object {
        /** Em [Launch]: a tela inicial (o launcher do aparelho). */
        const val HOME = "(tela inicial)"

        /** "o YouTube", "as configurações": o artigo não faz parte do nome do app. */
        private val LEAD_ART = Regex("""^(?:o|a|os|as|meu|minha|meus|minhas)\s+(?=\S{3})""")

        fun normalize(s: String): String {
            val n = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
                .replace("\\p{M}+".toRegex(), "")
            return n.replace("[^a-z0-9 ]".toRegex(), " ").replace("\\s+".toRegex(), " ").trim()
        }

        /** Nomes falados comuns → pacotes ou rótulos normalizados. */
        val ALIASES = mapOf(
            "jarvis" to listOf("com.wesley.jarvisagente"),
            "email" to listOf("com.google.android.gm"),
            "e mail" to listOf("com.google.android.gm"),
            "emails" to listOf("com.google.android.gm"),
            "meu email" to listOf("com.google.android.gm"),
            "meu e mail" to listOf("com.google.android.gm"),
            "maps" to listOf("com.google.android.apps.maps"),
            "google maps" to listOf("com.google.android.apps.maps"),
            "mapa" to listOf("com.google.android.apps.maps"),
            "mapas" to listOf("com.google.android.apps.maps"),
            "zap" to listOf("com.whatsapp"),
            "whats" to listOf("com.whatsapp"),
            "whatsapp" to listOf("com.whatsapp"),
            "insta" to listOf("com.instagram.android"),
            "youtube" to listOf("com.google.android.youtube"),
            "x" to listOf("com.twitter.android"),
            "twitter" to listOf("com.twitter.android"),
            "relogio" to listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock"),
            "camera" to listOf("com.sec.android.app.camera"),
            "configuracoes" to listOf("com.android.settings"),
            "ajustes" to listOf("com.android.settings"),
            "galeria" to listOf("com.sec.android.gallery3d"),
            "calculadora" to listOf("com.sec.android.app.popupcalculator"),
            "chrome" to listOf("com.android.chrome"),
            "spotify" to listOf("com.spotify.music"),
            "agenda" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
            "calendario" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
            "telefone" to listOf("com.samsung.android.dialer", "com.google.android.dialer"),
            "mensagens" to listOf("com.samsung.android.messaging", "com.google.android.apps.messaging"),
            "teams" to listOf("com.microsoft.teams"),
            "outlook" to listOf("com.microsoft.office.outlook"),
            "dji" to listOf("dji.go.v5", "dji.pilot2"),
            "notas" to listOf("com.samsung.android.app.notes"),
            "bloco de notas" to listOf("com.samsung.android.app.notes"),
            "meus arquivos" to listOf("com.sec.android.app.myfiles"),
            "arquivos" to listOf("com.sec.android.app.myfiles", "com.google.android.apps.nbu.files"),
            "loja" to listOf("com.android.vending"),
            "play store" to listOf("com.android.vending"),
            "galaxy store" to listOf("com.sec.android.app.samsungapps"),
            "gravador" to listOf("com.sec.android.app.voicenote"),
            "saude" to listOf("com.sec.android.app.shealth"),
            "smartthings" to listOf("com.samsung.android.oneconnect")
        )
    }
}
