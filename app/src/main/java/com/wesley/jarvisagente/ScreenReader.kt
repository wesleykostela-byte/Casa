package com.wesley.jarvisagente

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

    fun observe(withImage: Boolean = true): Observation {
        val (sw, sh) = realScreenSize()
        val nodes = ArrayList<AccessibilityNodeInfo>()
        val sb = StringBuilder()
        var fgPkg: String? = null
        var protectedApp = false

        val roots = collectRoots()
        val apps = roots.count { it.second == "app" }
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
            walk(root, 0, nodes, sb)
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

    private fun walk(n: AccessibilityNodeInfo, depth: Int, out: MutableList<AccessibilityNodeInfo>, sb: StringBuilder) {
        if (out.size >= MAX_NODES || depth > 40) return
        if (!n.isVisibleToUser) return
        val r = Rect(); n.getBoundsInScreen(r)
        // Campo de senha: o texto nunca sai do aparelho (o Android ainda pode expor o último caractere digitado).
        // Conteúdo de campo de senha/código/cartão não vai para a nuvem (nem com o "olhinho" ligado).
        val secret = n.isPassword || NodeGuard.isSecretField(n)
        val text = if (secret) (if (n.text.isNullOrEmpty()) "" else "‹oculto›") else n.text?.toString()?.trim().orEmpty()
        val desc = n.contentDescription?.toString()?.trim().orEmpty()
        val hint = n.hintText?.toString()?.trim().orEmpty()
        val interesting = text.isNotEmpty() || desc.isNotEmpty() || n.isClickable ||
                n.isEditable || n.isScrollable || n.isCheckable || n.isLongClickable
        if (interesting && !r.isEmpty) {
            val id = out.size
            out.add(n)
            sb.append('[').append(id).append("] ")
            sb.append(shortClass(n.className?.toString()))
            if (text.isNotEmpty()) sb.append(" \"").append(clip(text)).append('"')
            if (desc.isNotEmpty() && desc != text) sb.append(" desc=\"").append(clip(desc)).append('"')
            if (hint.isNotEmpty() && hint != text) sb.append(" dica=\"").append(clip(hint)).append('"')
            val flags = ArrayList<String>()
            if (n.isClickable) flags.add("clicável")
            if (n.isLongClickable) flags.add("toque-longo")
            if (n.isEditable) flags.add("editável")
            if (secret) flags.add("senha: não digitar")
            if (n.isPassword) flags.add("senha")
            if (n.isScrollable) flags.add("rolável")
            if (n.isCheckable) flags.add(if (n.isChecked) "marcado" else "desmarcado")
            if (n.isSelected) flags.add("selecionado")
            if (n.isFocused) flags.add("em-foco")
            if (!n.isEnabled) flags.add("desativado")
            if (flags.isNotEmpty()) sb.append(" {").append(flags.joinToString(",")).append('}')
            sb.append(" @(").append(r.centerX()).append(',').append(r.centerY())
                .append(' ').append(r.width()).append('x').append(r.height()).append(")\n")
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, depth + 1, out, sb)
            if (out.size >= MAX_NODES) return
        }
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
    }
}
