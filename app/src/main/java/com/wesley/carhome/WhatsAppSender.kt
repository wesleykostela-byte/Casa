package com.wesley.carhome

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Serviço de acessibilidade do app. Faz só o que o app pede, na hora em que pede:
 *  1. aperta "Enviar" no WhatsApp quando você manda mensagem ao Jarvis;
 *  2. toca no lugar escolhido na lista do Waze, a seu pedido;
 *  3. percebe dois toques no mudo do volante para chamar a voz.
 * Fora desses momentos ele ignora tudo o que passa na tela.
 * (O nome da classe ficou "WhatsAppSender" para a liberação já feita continuar valendo.)
 */
class WhatsAppSender : AccessibilityService() {

    val handler = Handler(Looper.getMainLooper())
    private var lastWakeDown = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        KeepAlive.log(this, "serviço do volante conectado")
        try { KeepAlive.start(applicationContext, "serviço do volante conectado") } catch (e: Throwable) { }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        KeepAlive.log(this, "o sistema desligou o serviço do volante")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) noteFront(event)
        val t = task ?: return
        if (System.currentTimeMillis() > t.deadline) { task = null; return }
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in t.packages) return
        step(t)
    }

    private val activityCache = HashMap<String, Boolean>()

    /**
     * Guarda o app que está na tela (só telas de verdade, não janelinhas por cima): ao abrir o app de radar junto
     * com o carro, o Jarvis volta para ele ([AutoApp]).
     */
    private fun noteFront(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        val cls = e.className?.toString() ?: return
        if (pkg == "com.android.systemui") return
        val isActivity = activityCache.getOrPut("$pkg/$cls") {
            try {
                packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0)
                true
            } catch (x: Exception) {
                false
            }
        }
        if (!isActivity) return
        front = pkg
        frontAt = System.currentTimeMillis()
        frontScreen = cls.substringAfterLast('.')
    }

    /** Procura o botão da vez na tela e aperta. Chamado a cada mudança de tela e também por um relógio. */
    private fun step(t: Task) {
        if (task !== t) return
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg !in t.packages) return

        if (!t.clicked) {
            val button = findTarget(root, pkg, t) ?: return
            if (!clickNode(button)) return
            t.clicked = true
            t.latch.countDown()
            if (t.whatsapp) {
                val secs = (System.currentTimeMillis() - t.createdAt) / 1000
                Registro.i("whatsapp", "apertei enviar $secs s depois de abrir" + if (t.gaveUp) " (depois do tempo de espera da resposta)" else "")
                if (t.gaveUp) {
                    try { Toast.makeText(this, "Mensagem enviada ao Jarvis.", Toast.LENGTH_LONG).show() } catch (e: Exception) { }
                }
            }
            if (t.confirm.isBlank()) {
                task = null
                // dá tempo de o comando sair e então deixa o app
                leaveApp(t, 0, if (t.whatsapp) 800L else 2500L)
            } else {
                // espera o aviso do app (ex.: "portão aberto") para apertar o botão de confirmação
                t.confirmDeadline = SystemClock.uptimeMillis() + 7000
                pollConfirm(t)
            }
            return
        }

        val wanted = t.confirm.trim().lowercase()
        val ok = findNode(root) { n ->
            val text = n.text?.toString()?.trim()?.lowercase().orEmpty()
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            n.isEnabled && (text == wanted || desc == wanted)
        } ?: return
        if (clickNode(ok)) {
            task = null
            leaveApp(t, 0, 900L)
        }
    }

    /**
     * Mensagem ao Jarvis: além dos avisos de mudança de tela, confere a tela a cada 0,6 s até apertar
     * "Enviar" ou o prazo acabar (o WhatsApp Business às vezes demora para abrir a conversa).
     */
    private fun pollSend(t: Task) {
        handler.postDelayed({
            if (task !== t || t.clicked) return@postDelayed
            if (System.currentTimeMillis() > t.deadline) {
                task = null
                Registro.w(
                    "whatsapp",
                    "o botão de enviar não apareceu em ${(t.deadline - t.createdAt) / 1000} s " +
                        "(na frente: ${front ?: "?"} / ${frontScreen ?: "?"})",
                )
                return@postDelayed
            }
            step(t)
            if (task === t && !t.clicked) pollSend(t)
        }, 600)
    }

    /** Enquanto espera o aviso, confere a tela a cada meio segundo; se ele não vier, sai do app assim mesmo. */
    private fun pollConfirm(t: Task) {
        handler.postDelayed({
            if (task !== t) return@postDelayed
            if (SystemClock.uptimeMillis() > t.confirmDeadline) {
                task = null
                leaveApp(t, 0, 300L)
            } else {
                step(t)
                if (task === t) pollConfirm(t)
            }
        }, 500)
    }

    private fun findTarget(root: AccessibilityNodeInfo, pkg: String, t: Task): AccessibilityNodeInfo? {
        if (t.whatsapp) {
            return root.findAccessibilityNodeInfosByViewId("$pkg:id/send")?.firstOrNull { it.isEnabled }
                ?: findNode(root) { n ->
                    val d = n.contentDescription?.toString()?.trim()?.lowercase()
                    n.isClickable && n.isEnabled && (d == "enviar" || d == "send")
                }
                // ao mandar um arquivo (o registro), o WhatsApp pergunta "Enviar para ...?" com um botão ENVIAR
                ?: findNode(root) { n ->
                    val text = n.text?.toString()?.trim()?.lowercase()
                    n.isClickable && n.isEnabled && n.className?.toString()?.endsWith("Button") == true &&
                        (text == "enviar" || text == "send")
                }
        }
        val wanted = t.text.trim().lowercase()
        if (wanted.isEmpty()) return null
        return findNode(root) { n ->
            val text = n.text?.toString()?.trim()?.lowercase().orEmpty()
            val desc = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            val id = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            n.isEnabled && (text == wanted || desc == wanted || id == wanted)
        } ?: findNode(root) { n ->
            val text = n.text?.toString()?.lowercase().orEmpty()
            val desc = n.contentDescription?.toString()?.lowercase().orEmpty()
            n.isEnabled && (text.contains(wanted) || desc.contains(wanted))
        }
    }

    /** Clica no item ou, se ele não for clicável, no "pai" clicável mais próximo. */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth < 8) {
            if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
            depth++
        }
        return false
    }

    fun findNode(node: AccessibilityNodeInfo?, depth: Int = 0, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (test(node)) return node
        for (i in 0 until node.childCount) {
            val found = findNode(node.getChild(i), depth + 1, test)
            if (found != null) return found
        }
        return null
    }

    /**
     * Sai do app que foi aberto para o clique. Voltando para a tela do Casa no Carro
     * (uso pela tela cheia) ou só fechando o app aberto (uso pela janelinha, para
     * continuar no Waze ou onde você estava).
     */
    private fun leaveApp(t: Task, step: Int, delay: Long) {
        handler.postDelayed({
            val front = try { rootInActiveWindow?.packageName?.toString() } catch (e: Exception) { null }
            if (front != null && front !in t.packages) return@postDelayed   // já saiu
            when {
                step == 0 && returnToApp -> {
                    val back = Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    try { startActivity(back) } catch (e: Exception) { }
                    leaveApp(t, 1, 800)
                }
                step <= 3 -> { performGlobalAction(GLOBAL_ACTION_BACK); leaveApp(t, step + 1, 700) }
                else -> performGlobalAction(GLOBAL_ACTION_HOME)
            }
        }, delay)
    }

    // ---------- teclas do volante ----------

    /**
     * Dois toques seguidos na tecla de mudo chamam a janelinha de voz.
     * A tecla NÃO é bloqueada: o carro continua tratando o mudo normalmente.
     */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val cfg = Config(this)
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
            cfg.lastKeySeen = "código ${event.keyCode} (${KeyEvent.keyCodeToString(event.keyCode)}) às $time"
            if (cfg.wheelWake && event.keyCode in cfg.wakeKeys()) {
                val now = SystemClock.uptimeMillis()
                if (now - lastWakeDown in 1..1200) {
                    lastWakeDown = 0
                    cfg.lastWake = "dois toques vistos às $time; chamando a janelinha..."
                    OverlayService.start(this)
                } else {
                    lastWakeDown = now
                }
            }
        }
        return false
    }

    override fun onInterrupt() {}

    private class Task(
        val packages: List<String>,
        val text: String,
        val whatsapp: Boolean,
        val deadline: Long,
        val confirm: String = "",
        val latch: CountDownLatch = CountDownLatch(1),
    ) {
        val createdAt = System.currentTimeMillis()
        @Volatile var clicked = false
        @Volatile var confirmDeadline = 0L
        /** Quem pediu já parou de esperar (respondeu que estava demorando); se apertar depois, avisa na tela. */
        @Volatile var gaveUp = false
    }

    companion object {
        val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
        const val BUSINESS = "com.whatsapp.w4b"

        fun label(pkg: String) = if (pkg == BUSINESS) "WhatsApp Business" else "WhatsApp"

        @Volatile private var instance: WhatsAppSender? = null
        @Volatile private var task: Task? = null

        /** O app na tela (pacote) e quando o serviço viu; null = ainda não viu nenhum. */
        @Volatile var front: String? = null
            private set
        @Volatile var frontAt = 0L
        /** A tela (atividade) da frente, para o registro quando o "Enviar" não aparece. */
        @Volatile var frontScreen: String? = null
            private set

        /** true = depois do clique, volta para a tela do Casa no Carro; false = só fecha o app aberto. */
        @Volatile var returnToApp = true

        /** A última mensagem armada (continua aqui mesmo depois do clique, para quem espera saber). */
        @Volatile private var armed: Task? = null

        /**
         * Prepara o serviço para apertar "Enviar" na próxima tela do WhatsApp, por até [timeoutMs]
         * (até a v45 eram 15 s, e com o WhatsApp Business lento o botão aparecia depois do prazo).
         */
        fun arm(timeoutMs: Long = 45_000) {
            val t = Task(WHATSAPP_PACKAGES, "", true, System.currentTimeMillis() + timeoutMs)
            task = t
            armed = t
            instance?.let { s -> s.handler.post { s.pollSend(t) } }
        }

        /** O último envio armado já terminou (apertou Enviar ou o prazo acabou)? */
        fun armedDone(): Boolean = armed?.let { it.clicked || System.currentTimeMillis() > it.deadline } ?: true

        /**
         * Espera o "Enviar" ser apertado por até [timeoutMs]. Se o tempo acabar, o serviço continua
         * tentando até o prazo do [arm] e, se conseguir depois, avisa na tela.
         */
        fun awaitSent(timeoutMs: Long): Boolean {
            val t = armed ?: return false
            val ok = t.clicked || t.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!ok) t.gaveUp = true
            return ok
        }

        /**
         * Roda [block] na thread do serviço com a tela da frente, se ela for do pacote [pkg] (v74, para a tela da BYD de
         * inicialização automática). Null se a tela da frente for de outro app, se o serviço estiver parado ou se demorar.
         */
        fun <T> withFront(pkg: String, timeoutMs: Long = 4_000, block: (AccessibilityNodeInfo) -> T): T? {
            val service = instance ?: return null
            var result: T? = null
            val done = CountDownLatch(1)
            service.handler.post {
                try {
                    val root = service.rootInActiveWindow
                    if (root != null && root.packageName?.toString() == pkg) result = block(root)
                } catch (e: Exception) { }
                done.countDown()
            }
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
            return result
        }

        /**
         * Os textos da tela da frente do [pkg], cada um com os ids da view e dos pais (v79, para ler o limite de
         * velocidade do Waze). Null = outro app na frente, serviço parado ou demorou.
         */
        fun frontNodes(pkg: String, max: Int = 400): List<Limite.Node>? = withFront(pkg, 2_000) { root ->
            val out = mutableListOf<Limite.Node>()
            fun walk(n: AccessibilityNodeInfo?, path: String, depth: Int) {
                if (n == null || depth > 40 || out.size >= max) return
                val id = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
                val p = when {
                    id.isEmpty() -> path
                    path.isEmpty() -> id
                    else -> "$path/$id"
                }
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() || d.isNotEmpty()) out += Limite.Node(p, t, d)
                for (i in 0 until n.childCount) walk(n.getChild(i), p, depth + 1)
            }
            walk(root, "", 0)
            out
        }

        /** O app da janela ativa agora (null = serviço parado ou sem janela). */
        fun activePackage(): String? {
            val service = instance ?: return null
            var pkg: String? = null
            val done = CountDownLatch(1)
            service.handler.post {
                try { pkg = service.rootInActiveWindow?.packageName?.toString() } catch (e: Exception) { }
                done.countDown()
            }
            done.await(3, TimeUnit.SECONDS)
            return pkg
        }

        /** O "voltar" do sistema (como a seta de voltar da tela). */
        fun pressBack(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_BACK) ?: false

        /** Textos visíveis do app que está na frente, se for o pacote pedido (sem abrir nada). */
        fun frontTexts(pkg: String): List<String> {
            val service = instance ?: return emptyList()
            val out = mutableListOf<String>()
            val done = CountDownLatch(1)
            service.handler.post {
                try {
                    val root = service.rootInActiveWindow
                    if (root != null && root.packageName?.toString() == pkg) {
                        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                            if (n == null || depth > 40) return
                            val t = n.text?.toString()?.trim().orEmpty()
                            if (t.isNotEmpty()) out.add(t)
                            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
                        }
                        walk(root, 0)
                    }
                } catch (e: Exception) { }
                done.countDown()
            }
            done.await(4, TimeUnit.SECONDS)
            return out
        }

        /**
         * Toca, no app que está na frente, no primeiro item cujo texto bate com um dos candidatos
         * (primeiro igual, depois "contém"). Tenta por até `timeoutMs`. Não sai do app.
         */
        fun clickFront(pkg: String, candidates: List<String>, timeoutMs: Long): String? {
            val service = instance ?: return null
            val wanted = candidates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (wanted.isEmpty()) return null
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                var clicked: String? = null
                val done = CountDownLatch(1)
                service.handler.post {
                    try {
                        val root = service.rootInActiveWindow
                        if (root != null && root.packageName?.toString() == pkg) {
                            for (exact in listOf(true, false)) {
                                for (w in wanted) {
                                    val node = service.findNode(root) { n ->
                                        val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
                                        val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                                        n.isVisibleToUser && (if (exact) (t == w || d == w) else (t.contains(w) || (w.length > 4 && d.contains(w))))
                                    }
                                    if (node != null && service.clickNode(node)) { clicked = node.text?.toString() ?: w; break }
                                }
                                if (clicked != null) break
                            }
                        }
                    } catch (e: Exception) { }
                    done.countDown()
                }
                done.await(4, TimeUnit.SECONDS)
                if (clicked != null) return clicked
                Thread.sleep(500)
            }
            return null
        }

        /** true só se o serviço está ligado E rodando agora (depois de reiniciar o carro ele pode estar só "ligado"). */
        fun isRunning(): Boolean = instance != null

        /**
         * Se o serviço está parado, tenta religar e espera até ~10 s (sem fechar o app para destravar,
         * porque há um pedido em andamento). Devolve true se ele estiver rodando. Não chame na thread da tela.
         */
        fun ensureRunning(ctx: Context): Boolean {
            if (instance != null) return true
            KeepAlive.ensureWheelService(ctx, "pedido do app", allowHardReset = false)
            val end = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < end) {
                if (instance != null) return true
                Thread.sleep(300)
            }
            return instance != null
        }

        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.contains(ctx.packageName + "/")
        }
    }
}
