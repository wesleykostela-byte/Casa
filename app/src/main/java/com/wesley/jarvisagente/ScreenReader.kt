package com.wesley.jarvisagente

import android.os.SystemClock
import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Uma "foto" da tela: lista de elementos numerados + captura de imagem. */
class Observation(
    val nodes: List<AccessibilityNodeInfo>,
    val text: String,
    var imageBase64: String?,
    var imageW: Int,
    var imageH: Int,
    val screenW: Int,
    val screenH: Int,
    val foregroundPackage: String?,
    /** [A6b] Há app protegido (banco, carteira, senhas) na tela: nada dele foi lido e não se manda captura. */
    val protectedApp: Boolean = false
) {
    fun node(id: Int): AccessibilityNodeInfo? = nodes.getOrNull(id)
    /** Fator para converter coordenadas da imagem para pixels reais da tela. */
    val scale: Float get() = if (imageW > 0) screenW.toFloat() / imageW else 1f
}

class ScreenReader(private val service: AccessibilityService, private val protect: () -> Boolean = { true }) {

    /** Recebe o texto de cada observação (o GuardGate usa para conferir links que levam dados da tela). */
    @Volatile var onObserve: ((String) -> Unit)? = null

    /**
     * Esconde por um instante as camadas do próprio Jarvis (pílula, bolha, destaque) durante a captura, para o modelo
     * ver o app e não a pílula "Pensando…" por cima da barra do app. O Overlay implementa; opcional.
     */
    interface CaptureGuard {
        fun beforeCapture()
        fun afterCapture()
    }

    @Volatile var captureGuard: CaptureGuard? = null

    private val shotExecutor = Executors.newSingleThreadExecutor()
    private var lastShotAt = 0L

    // ---------- leitura adiantada ----------

    private val warmExec = Executors.newSingleThreadExecutor { r -> Thread(r, "jarvis-le-tela").apply { isDaemon = true } }
    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var warmedAt = 0L

    /**
     * Percorre a tela sem guardar nada, só para o Android deixar os elementos no cache do serviço. A primeira leitura de uma
     * tela é a cara (cada elemento vem do outro app; 261 ms no Tab S12 Ultra) e a seguinte sai em poucos milissegundos; o que
     * muda depois o próprio Android tira do cache pelos eventos. Chamada enquanto o usuário fala e enquanto a tela assenta
     * entre dois passos: quando a leitura de verdade começa, já está quase tudo ali. Não bloqueia; uma por vez.
     */
    fun warm(now: Boolean = false) {
        val t = System.currentTimeMillis()
        if (!now && t - warmedAt < WARM_EVERY_MS) return
        if (!warming.compareAndSet(false, true)) return
        warmedAt = t
        try { warmExec.execute { try { touchAll() } catch (_: Exception) {} finally { warming.set(false) } } }
        catch (_: Exception) { warming.set(false) }
    }

    private fun touchAll() {
        for ((root, label, _) in collectRoots()) {
            if (label == "teclado" || (protect() && Guard.isProtectedApp(root.packageName?.toString()))) continue
            var count = 0
            fun go(n: AccessibilityNodeInfo, depth: Int) {
                if (++count > 900 || depth > 40 || !n.isVisibleToUser) return
                for (i in 0 until n.childCount) n.getChild(i)?.let { go(it, depth + 1) }
            }
            go(root, 0)
        }
    }

    /** O app que o Jarvis acabou de abrir ainda não apareceu (recebe o pacote que está na frente): ver Actions.stillOpening. */
    @Volatile var arriving: (String?) -> Boolean = { false }

    /** Última janela que abriu ou app que o Jarvis abriu (uptime). */
    @Volatile var lastChangeAt: () -> Long = { 0L }
    @Volatile private var gaveUpAt = 0L

    /**
     * As janelas para ler agora. Com um app abrindo, por um instante não há janela de app nenhuma (ou ela ainda não tem
     * conteúdo): ler aí mandava para o Claude uma tela sem o app, e ele gastava um passo (e uma captura) à toa. E "abre os
     * contatos" seguido logo de outro pedido lia ainda o app antigo.
     */
    private fun rootsWithApp(): List<Triple<AccessibilityNodeInfo, String, Rect?>> {
        var roots = collectRoots()
        var waited = 0
        // Já esperei à toa nesta mesma tela (o Android esconde de nós as perguntas de permissão, por exemplo): não espero de novo.
        val useless = gaveUpAt > 0 && lastChangeAt() < gaveUpAt
        while (true) {
            val none = opening(roots)                  // sem app nenhum na tela não há o que ler: vale esperar mais
            if (!none && !arriving(front())) { gaveUpAt = 0L; break }
            if (waited >= (if (!none) APP_WAIT_MS else if (useless) 0 else NO_APP_WAIT_MS)) { if (none) gaveUpAt = SystemClock.uptimeMillis(); break }
            Thread.sleep(80); waited += 80
            roots = collectRoots()
        }
        if (waited > 0) JLog.i("TELA", "esperei $waited ms a janela do app aparecer")
        return roots
    }

    private fun front(): String? = try { service.rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }

    /**
     * Nenhum app na tela, e não é o painel de notificações, um aviso do sistema ("X não está respondendo", desligar), a tela do
     * próprio Jarvis nem o aparelho bloqueado.
     */
    private fun opening(roots: List<Triple<AccessibilityNodeInfo, String, Rect?>>): Boolean {
        if (roots.any { it.second == "app" }) return false
        val tall = realScreenSize().second * 6 / 10
        if (roots.any { (r, label, b) -> label != "teclado" && b != null && b.height() >= tall && r.childCount > 0 }) return false
        val own = service.packageName
        if (try { service.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == own ||
                    it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused && (it.root?.childCount ?: 0) > 0
                } } catch (_: Exception) { false }) return false
        return !locked()
    }

    private fun locked(): Boolean = try {
        service.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
    } catch (_: Exception) { false }

    fun observe(withImage: Boolean = true): Observation {
        val (sw, sh) = realScreenSize()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val sb = StringBuilder()
        var fgPkg: String? = null
        var protectedApp = false

        val roots = rootsWithApp()
        val apps = roots.count { it.second == "app" }
        val walkState = Walk(Rect(0, 0, sw, sh))
        for ((root, label, bounds) in roots) {
            if (fgPkg == null && label == "app") fgPkg = root.packageName?.toString()
            sb.append("== janela: ").append(label).append(" (").append(root.packageName).append(")")
            // Tela dividida / janela flutuante: diz onde fica cada app.
            if (apps > 1 && label == "app" && bounds != null)
                sb.append(" área (").append(bounds.left).append(',').append(bounds.top).append(")-(")
                    .append(bounds.right).append(',').append(bounds.bottom).append(')')
            sb.append(" ==\n")
            // Bancos, carteiras, autenticadores e cofres de senha: nada dessa janela sai do aparelho.
            if (protect() && Guard.isProtectedApp(root.packageName?.toString())) {
                protectedApp = true
                sb.append("(").append(Guard.PROTECTED_NOTE).append(". Diga ao usuário para fazer essa parte ele mesmo.)\n")
                continue
            }
            // Teclado: teclas e sugestões (área de transferência, senhas sugeridas) não vão para a nuvem.
            if (label == "teclado") { sb.append("(teclado aberto; teclas não listadas)\n"); continue }
            walk(root, 0, nodes, sb, walkState, "")
            if (nodes.size >= MAX_NODES) {
                sb.append("... (lista cortada)\n"); break
            }
        }
        if (nodes.isEmpty()) sb.append("(nenhum elemento legível na tela)\n")

        var b64: String? = null
        var iw = 0
        var ih = 0
        if (withImage && !protectedApp) {
            val img = captureImage()
            b64 = img.first; iw = img.second; ih = img.third
        }
        val text = sb.toString()
        try { onObserve?.invoke(text) } catch (_: Exception) { }
        return Observation(nodes, text, b64, iw, ih, sw, sh, fgPkg, protectedApp)
    }

    /** Anexa uma captura a uma observação já feita (imagem sob demanda). */
    fun attachImage(o: Observation): Observation {
        if (o.imageBase64 != null || o.protectedApp) return o   // [A6b] sem captura com app protegido na tela
        val img = captureImage()
        o.imageBase64 = img.first; o.imageW = img.second; o.imageH = img.third
        return o
    }

    /** Captura a tela reduzida (lado maior 1280 px) em JPEG base64. */
    fun captureImage(): Triple<String?, Int, Int> {
        var b64: String? = null
        var iw = 0
        var ih = 0
        val bmp = screenshot()
        if (bmp != null) {
            try {
                val maxSide = 1280f
                val s = minOf(1f, maxSide / maxOf(bmp.width, bmp.height))
                val scaled = if (s < 1f) Bitmap.createScaledBitmap(
                    bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true
                ) else bmp
                iw = scaled.width; ih = scaled.height
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                if (scaled !== bmp) scaled.recycle()
            } finally {
                bmp.recycle()
            }
        }
        return Triple(b64, iw, ih)
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val wm = service.getSystemService(android.view.WindowManager::class.java)
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    private fun collectRoots(): List<Triple<AccessibilityNodeInfo, String, Rect?>> {
        val result = ArrayList<Triple<AccessibilityNodeInfo, String, Rect?>>()
        val own = service.packageName
        try {
            val ws = service.windows.sortedByDescending { it.layer }
            for (w in ws) {
                val root = w.root ?: continue
                if (root.packageName?.toString() == own) continue
                val label = when (w.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "teclado"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "sistema"
                    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> continue
                    else -> "outra"
                }
                val r = Rect(); w.getBoundsInScreen(r)
                result.add(Triple(root, label, r))
            }
        } catch (_: Exception) { }
        if (result.isEmpty()) {
            service.rootInActiveWindow?.let { result.add(Triple(it, "app", null)) }
        }
        // Coloca a janela do app primeiro, depois teclado/sistema.
        return result.sortedBy { if (it.second == "app") 0 else 1 }
    }

    /** Estado de uma leitura da tela: limites da tela e o que já foi listado (para não repetir). */
    private class Walk(val screen: Rect) { val seen = HashSet<String>() }

    /**
     * Lista enxuta (ideias do Stardive): só o que está de fato na tela (4+ px visíveis), texto solto que só repete o
     * rótulo do controle em volta fica de fora, texto repetido no mesmo lugar sai, controle sem texto próprio leva os
     * textos de dentro como rótulo ("Wi-Fi · Casa") e os filhos não são listados, interruptor diz ligado/desligado.
     * Menos linhas = menos tokens = resposta mais rápida, e o modelo toca no controle certo em vez do texto dentro dele.
     */
    private fun walk(n: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>, sb: StringBuilder, w: Walk, above: String) {
        if (out.size >= MAX_NODES || depth > 40) return
        if (!n.isVisibleToUser) return
        val r = Rect(); n.getBoundsInScreen(r)
        // Campo de senha: o texto nunca sai do aparelho (o Android ainda pode expor o último caractere digitado).
        // Conteúdo de campo de senha/código/cartão não vai para a nuvem (nem com o "olhinho" ligado).
        val secret = n.isPassword || NodeGuard.isSecretField(n)
        val text = if (secret) (if (n.text.isNullOrEmpty()) "" else "‹oculto›") else n.text?.toString()?.trim().orEmpty()
        val desc = n.contentDescription?.toString()?.trim().orEmpty()
        val hint = n.hintText?.toString()?.trim().orEmpty()
        val control = n.isClickable || n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable
        val interesting = text.isNotEmpty() || desc.isNotEmpty() || control
        var context = above
        if (interesting && !r.isEmpty) {
            val vis = Rect(r)
            val onScreen = vis.intersect(w.screen) && vis.width() >= MIN_SIDE && vis.height() >= MIN_SIDE
            val own = text.ifEmpty { desc }
            val repeat = !control && own.isNotEmpty() && says(above, own)
            val dup = !control && onScreen && !repeat && !w.seen.add("$text|$desc|${r.flattenToString()}")
            if (onScreen && !repeat && !dup) {
                // Controle sem texto próprio e só com texto dentro: os textos viram o rótulo dele.
                val folded = if (control && text.isEmpty() && desc.isEmpty() && !n.isEditable && !n.isScrollable && !secret)
                    foldTexts(n) else null
                val id = out.size
                out.add(n)
                sb.append('[').append(id).append("] ")
                sb.append(shortClass(n.className?.toString()))
                if (folded != null) sb.append(" \"").append(folded).append('"')
                if (text.isNotEmpty()) sb.append(" \"").append(clip(text)).append('"')
                if (desc.isNotEmpty() && desc != text) sb.append(" desc=\"").append(clip(desc)).append('"')
                if (hint.isNotEmpty() && hint != text) sb.append(" dica=\"").append(clip(hint)).append('"')
                // Botão só com desenho: o nome interno é a única pista do que ele faz (antes o Claude via só "ImageView").
                if (folded == null && text.isEmpty() && desc.isEmpty() && hint.isEmpty() && !n.isScrollable && !secret)
                    IconNames.hint(NodeGuard.iconId(n))?.let { sb.append(" id=").append(it) }
                val flags = ArrayList<String>()
                if (n.isClickable) flags.add("clicável")
                if (n.isLongClickable) flags.add("toque-longo")
                if (n.isEditable) flags.add("editável")
                if (secret) flags.add("senha: não digitar")
                if (n.isPassword) flags.add("senha")
                if (n.isScrollable) flags.add("rolável")
                if (n.isCheckable) {
                    val cls = n.className?.toString().orEmpty()
                    val sw = cls.contains("Switch") || cls.contains("Toggle")
                    flags.add(if (sw) (if (n.isChecked) "ligado" else "desligado") else (if (n.isChecked) "marcado" else "desmarcado"))
                } else {
                    val st = try { n.stateDescription?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
                    if (st.isNotEmpty() && st.length <= 30 && st != text && st != desc) flags.add(st)
                }
                if (n.isSelected) flags.add("selecionado")
                if (n.isFocused) flags.add("em-foco")
                if (!n.isEnabled) flags.add("desativado")
                if (flags.isNotEmpty()) sb.append(" {").append(flags.joinToString(",")).append('}')
                sb.append(" @(").append(r.centerX()).append(',').append(r.centerY())
                    .append(' ').append(r.width()).append('x').append(r.height()).append(")\n")
                if (folded != null) return                      // os filhos (só texto) já estão no rótulo
                // Texto de dentro de um botão/linha clicável que só repete o rótulo dela não é listado de novo.
                // (Lista rolável não conta: o rótulo dela não diz o que há em cada item.)
                if (control && !n.isScrollable) context = own.ifEmpty { above }
            }
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, depth + 1, out, sb, w, context)
            if (out.size >= MAX_NODES) return
        }
    }

    /**
     * Textos de dentro de um controle sem texto próprio, para virar o rótulo dele. null = não junta: há outro controle
     * dentro (cada um precisa do seu id), campo secreto, texto demais ou fundo demais.
     */
    private fun foldTexts(n: AccessibilityNodeInfo): String? {
        val parts = ArrayList<String>()
        fun go(x: AccessibilityNodeInfo, depth: Int): Boolean {
            for (i in 0 until x.childCount) {
                val c = x.getChild(i) ?: continue
                if (!c.isVisibleToUser) continue
                if (c.isClickable || c.isEditable || c.isScrollable || c.isCheckable || c.isLongClickable) return false
                if (c.isPassword || NodeGuard.isSecretField(c)) return false
                val t = c.text?.toString()?.trim().orEmpty().ifEmpty { c.contentDescription?.toString()?.trim().orEmpty() }
                    .replace('\n', ' ')
                if (t.isNotEmpty() && t !in parts) parts.add(t)
                if (parts.size > 3) return false                // como NodeGuard.pieces: a trava enxerga os mesmos textos
                if (c.childCount > 0 && (depth >= 3 || !go(c, depth + 1))) return false
            }
            return true
        }
        if (!go(n, 0) || parts.isEmpty()) return null
        val joined = parts.joinToString(" · ")
        return if (joined.length <= 120) joined else null
    }

    /** O rótulo do controle em volta já diz este texto (inteiro ou como uma das partes "a · b", "a, b")? */
    private fun says(label: String, text: String): Boolean {
        if (label.isEmpty()) return false
        if (label == text) return true
        val pieces = label.split(" · ", ", ", "\n").map { it.trim() }
        if (text in pieces) return true
        return text.length >= 4 && label.contains(text)
    }

    private fun shortClass(c: String?): String = c?.substringAfterLast('.') ?: "View"
    private fun clip(s: String): String {
        val one = s.replace('\n', ' ')
        return if (one.length > 120) one.take(117) + "..." else one
    }

    /**
     * Captura de tela pelo serviço de acessibilidade (Android 11+), sem MediaProjection.
     * Interrupção (comando novo, "para") NÃO é engolida: propaga InterruptedException.
     */
    private fun screenshot(): Bitmap? {
        val wait = 400 - (System.currentTimeMillis() - lastShotAt)
        if (wait > 0) Thread.sleep(wait)   // o sistema recusa capturas seguidas (intervalo mínimo ~1/3 s)
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        val guard = captureGuard
        try {
            guard?.beforeCapture()
            try {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val hb = result.hardwareBuffer
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hw?.recycle()
                            } catch (_: Exception) {
                            } finally {
                                try { hb.close() } catch (_: Exception) { }   // dezenas de MB no tablet: não esperar o GC
                                latch.countDown()
                            }
                        }
                        override fun onFailure(errorCode: Int) { latch.countDown() }
                    })
            } catch (e: Exception) {
                latch.countDown()
            }
            latch.await(3, TimeUnit.SECONDS)
        } finally {
            guard?.afterCapture()
            lastShotAt = System.currentTimeMillis()
        }
        return bmp
    }

    companion object {
        const val MAX_NODES = 220
        /** Leitura adiantada: no máximo uma a cada tanto enquanto o usuário fala. */
        private const val WARM_EVERY_MS = 1_500L
        /** Quanto esperar a janela do app aparecer (só quando não há nenhuma na tela). */
        private const val APP_WAIT_MS = 1_200
        private const val NO_APP_WAIT_MS = 2_500
        /** Menos que isso visível (px) em qualquer direção: não dá para ver nem tocar com segurança. */
        private const val MIN_SIDE = 4
    }
}
