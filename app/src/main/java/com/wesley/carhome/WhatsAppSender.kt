package com.wesley.carhome

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Serviço de acessibilidade do app. Faz só o que o app pede, na hora em que pede:
 *  1. aperta "Enviar" no WhatsApp quando você manda mensagem ao Jarvis;
 *  2. toca no lugar escolhido na lista do Waze, a seu pedido;
 *  3. percebe dois toques no mudo do volante para chamar a voz.
 * Fora desses momentos ele ignora tudo o que passa na tela.
 * (O nome da classe ficou "WhatsAppSender" para a liberação já feita continuar valendo.)
 *
 * v85: olhar e tocar nas telas dos outros apps (WhatsApp, Waze, a tela da BYD) roda numa thread só para isso
 * ([work]). Até a v84 rodava na thread da tela do Jarvis: ler o Waze a cada 2 s (a plaquinha de velocidade) e conferir
 * o WhatsApp a cada 0,6 s seguravam a tela e a janelinha por instantes, porque cada pedaço da tela do outro app é uma
 * pergunta ao processo dele. As teclas do volante e os avisos de tela continuam na thread da tela.
 */
class WhatsAppSender : AccessibilityService() {

    /** A thread da tela: só para os avisos (Toast) e o que é agendado para depois. */
    val handler = Handler(Looper.getMainLooper())

    /** A thread que olha e toca nas telas dos outros apps (v85). */
    private val workThread = HandlerThread("volante-telas").also { it.start() }
    val work = Handler(workThread.looper)

    private var lastWakeDown = 0L

    /** Já há uma busca do botão na fila: vários avisos de tela seguidos viram uma busca só. */
    private val stepQueued = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        KeepAlive.log(this, "serviço do volante conectado")
        try { KeepAlive.start(applicationContext, "serviço do volante conectado") } catch (e: Throwable) { }
        // um envio armado enquanto o serviço estava parado continua sendo conferido
        taskRef.get()?.let { t -> if (!t.clicked && !t.cancelled) work.post { pollSend(t) } }
        // v85: a chave da inicialização automática da BYD (pendente depois de uma atualização) pode ser desligada assim
        // que o volante volta: em 13/12, às 20:27, ele voltou com o carro parado em P no posto, e a próxima conferência
        // (a de cada minuto) já pegou o carro andando. Espera uns segundos para as leituras do carro chegarem.
        val app = applicationContext
        handler.postDelayed({
            try { InicioAutomatico.maybeRun(app, "serviço do volante voltou") } catch (e: Throwable) { }
        }, AUTO_START_DELAY_MS)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        KeepAlive.log(this, "o sistema desligou o serviço do volante")
        // v85: desligado é parado (antes continuava "rodando" até o sistema destruir o serviço)
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        work.removeCallbacksAndMessages(null)
        try { workThread.quitSafely() } catch (e: Throwable) { }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) noteFront(event)
        val t = taskRef.get() ?: return
        if (SystemClock.elapsedRealtime() > t.deadline) { taskRef.compareAndSet(t, null); return }
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in t.packages) return
        // v85: a busca do botão roda na thread das telas, uma de cada vez (com o envio armado na hora em que ela roda)
        if (stepQueued.compareAndSet(false, true)) {
            work.post {
                stepQueued.set(false)
                taskRef.get()?.let { step(it) }
            }
        }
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

    /** Procura o botão da vez na tela e aperta. Roda na thread das telas (avisos de tela e o relógio do [pollSend]). */
    private fun step(t: Task) {
        if (taskRef.get() !== t || t.cancelled) return
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg !in t.packages) return

        if (!t.clicked) {
            val button = findTarget(root, pkg, t) ?: return
            // desarmado enquanto procurava: não toca
            if (taskRef.get() !== t || t.cancelled) return
            if (!clickNode(button)) return
            t.clicked = true
            t.latch.countDown()
            if (t.whatsapp) {
                val secs = (SystemClock.elapsedRealtime() - t.createdAt) / 1000
                Registro.i("whatsapp", "apertei enviar $secs s depois de abrir" + if (t.gaveUp) " (depois do tempo de espera da resposta)" else "")
                if (t.gaveUp) handler.post {
                    try { Toast.makeText(this, "Mensagem enviada ao Jarvis.", Toast.LENGTH_LONG).show() } catch (e: Exception) { }
                }
            }
            if (t.confirm.isBlank()) {
                taskRef.compareAndSet(t, null)
                // dá tempo de o comando sair e então deixa o app
                leaveApp(t, 0, if (t.whatsapp) 800L else 2500L)
            } else {
                // espera o aviso do app (ex.: "portão aberto") para apertar o botão de confirmação
                t.confirmDeadline = SystemClock.elapsedRealtime() + 7000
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
            taskRef.compareAndSet(t, null)
            leaveApp(t, 0, 900L)
        }
    }

    /**
     * Mensagem ao Jarvis: além dos avisos de mudança de tela, confere a tela a cada 0,6 s até apertar
     * "Enviar" ou o prazo acabar (o WhatsApp Business às vezes demora para abrir a conversa).
     * v85: se a tela sair do WhatsApp depois de ele ter aparecido (você abriu outro app), desiste: o "Enviar" de
     * qualquer outra conversa aberta depois não pode ser apertado por engano.
     */
    private fun pollSend(t: Task) {
        work.postDelayed({
            if (taskRef.get() !== t || t.clicked || t.cancelled) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            if (now > t.deadline) {
                if (taskRef.compareAndSet(t, null)) {
                    Registro.w(
                        "whatsapp",
                        "o botão de enviar não apareceu em ${(t.deadline - t.createdAt) / 1000} s " +
                            "(na frente: ${front ?: "?"} / ${frontScreen ?: "?"})",
                    )
                }
                return@postDelayed
            }
            val f = front
            when (leftApp(t.packages, f, t.seenApp, t.awayAt, now)) {
                Away.SEEN -> { t.seenApp = true; t.awayAt = 0L }
                Away.STARTED -> t.awayAt = now
                Away.GIVE_UP -> {
                    if (taskRef.compareAndSet(t, null)) {
                        t.cancelled = true
                        t.latch.countDown()
                        Registro.w("whatsapp", "a tela saiu do WhatsApp antes de o Enviar aparecer (na frente: ${f ?: "?"}): não aperto mais")
                    }
                    return@postDelayed
                }
                Away.NONE -> { }
            }
            step(t)
            if (taskRef.get() === t && !t.clicked && !t.cancelled) pollSend(t)
        }, 600)
    }

    /** Enquanto espera o aviso, confere a tela a cada meio segundo; se ele não vier, sai do app assim mesmo. */
    private fun pollConfirm(t: Task) {
        work.postDelayed({
            if (taskRef.get() !== t) return@postDelayed
            if (SystemClock.elapsedRealtime() > t.confirmDeadline) {
                taskRef.compareAndSet(t, null)
                leaveApp(t, 0, 300L)
            } else {
                step(t)
                if (taskRef.get() === t) pollConfirm(t)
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

    /**
     * O primeiro item (de cima para baixo) que passa no [test]. v85: olha no máximo [MAX_VISIT] itens da tela (antes só
     * a profundidade tinha limite; uma tela grande era percorrida inteira).
     */
    fun findNode(node: AccessibilityNodeInfo?, depth: Int = 0, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        findCapped(node, depth, intArrayOf(MAX_VISIT), test)

    private fun findCapped(
        node: AccessibilityNodeInfo?,
        depth: Int,
        left: IntArray,
        test: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 30 || left[0] <= 0) return null
        left[0]--
        if (test(node)) return node
        for (i in 0 until node.childCount) {
            if (left[0] <= 0) return null
            val found = findCapped(node.getChild(i), depth + 1, left, test)
            if (found != null) return found
        }
        return null
    }

    /**
     * Toca, na tela de [pkg], no primeiro item cujo texto bate com um dos [wanted] (primeiro igual, depois "contém").
     * Roda na thread das telas. [late] = quem pediu já desistiu de esperar: aí não toca.
     */
    private fun clickIn(pkg: String, wanted: List<String>, late: AtomicBoolean): String? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg) return null
        for (exact in listOf(true, false)) {
            for (w in wanted) {
                // v85: "contém" só com 4 letras ou mais ("Ir" casava com "Direita" e "Sair"; "Go" com "Google")
                if (!exact && w.length < MIN_CONTAINS) continue
                val node = findNode(root) { n ->
                    val t = n.text?.toString()?.trim()?.lowercase().orEmpty()
                    val d = n.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                    n.isVisibleToUser && (if (exact) (t == w || d == w) else (t.contains(w) || (w.length > 4 && d.contains(w))))
                }
                if (node != null) {
                    if (late.get()) return null
                    if (clickNode(node)) return node.text?.toString() ?: w
                }
            }
        }
        return null
    }

    /**
     * Sai do app que foi aberto para o clique. Voltando para a tela do Casa no Carro
     * (uso pela tela cheia) ou só fechando o app aberto (uso pela janelinha, para
     * continuar no Waze ou onde você estava).
     */
    private fun leaveApp(t: Task, step: Int, delay: Long) {
        work.postDelayed({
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
        /** Prazo pelo relógio desde que a central ligou (v85: o horário do carro pode pular). */
        val deadline: Long,
        val confirm: String = "",
        val latch: CountDownLatch = CountDownLatch(1),
    ) {
        val createdAt = SystemClock.elapsedRealtime()
        @Volatile var clicked = false
        @Volatile var confirmDeadline = 0L
        /** Quem pediu já parou de esperar (respondeu que estava demorando); se apertar depois, avisa na tela. */
        @Volatile var gaveUp = false
        /** Desarmado (falhou ao abrir, saiu do WhatsApp, outro envio armado por cima): não aperta mais. */
        @Volatile var cancelled = false
        /** O app do envio já apareceu na frente nesta vez. */
        @Volatile var seenApp = false
        /** Desde quando a tela está fora do app do envio (0 = está nele). */
        @Volatile var awayAt = 0L
    }

    /** O que fazer com o envio armado conforme o app da frente (v85). */
    internal enum class Away { NONE, SEEN, STARTED, GIVE_UP }

    companion object {
        val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
        const val BUSINESS = "com.whatsapp.w4b"

        /** Quantos itens da tela uma busca olha no máximo (v85). */
        const val MAX_VISIT = 1_000
        /** Quantos itens a leitura dos textos da tela (Waze, BYD) olha no máximo (v85). */
        const val MAX_VISIT_TEXTS = 600
        /** "Contém" só vale com candidatos deste tamanho para cima (v85). */
        const val MIN_CONTAINS = 4
        /** Fora do WhatsApp por tanto tempo, depois de ele ter aparecido: o envio armado é desfeito (v85). */
        const val AWAY_MS = 5_000L
        private const val AUTO_START_DELAY_MS = 8_000L

        fun label(pkg: String) = if (pkg == BUSINESS) "WhatsApp Business" else "WhatsApp"

        @Volatile private var instance: WhatsAppSender? = null
        /** O envio armado agora (v85: trocado só com compareAndSet, sem apagar um envio armado ao mesmo tempo). */
        private val taskRef = AtomicReference<Task?>(null)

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
         * A tela saiu do app do envio? [seen] = ele já apareceu nesta vez; [awayAt] = desde quando está fora (0 = não
         * está). Só desiste depois de [AWAY_MS] fora, para uma janela rápida por cima (um aviso) não desarmar.
         */
        internal fun leftApp(packages: List<String>, front: String?, seen: Boolean, awayAt: Long, now: Long): Away = when {
            front == null -> Away.NONE
            front in packages -> if (seen && awayAt == 0L) Away.NONE else Away.SEEN
            !seen -> Away.NONE
            awayAt == 0L -> Away.STARTED
            now - awayAt >= AWAY_MS -> Away.GIVE_UP
            else -> Away.NONE
        }

        /**
         * Prepara o serviço para apertar "Enviar" na próxima tela do WhatsApp, por até [timeoutMs]
         * (até a v45 eram 15 s, e com o WhatsApp Business lento o botão aparecia depois do prazo).
         */
        fun arm(timeoutMs: Long = 45_000) {
            val t = Task(WHATSAPP_PACKAGES, "", true, SystemClock.elapsedRealtime() + timeoutMs)
            val old = taskRef.getAndSet(t)
            // o envio de antes, se ainda não saiu, não é mais apertado (quem esperava por ele fica sabendo)
            if (old != null && !old.clicked) {
                old.cancelled = true
                old.latch.countDown()
            }
            armed = t
            instance?.let { s -> s.work.post { s.pollSend(t) } }
        }

        /**
         * Desfaz o envio armado (v85): quem armou não conseguiu abrir o WhatsApp. Sem isso o serviço ficava até 2 minutos
         * pronto para apertar o "Enviar" de qualquer conversa que aparecesse.
         */
        fun disarm() {
            val t = taskRef.getAndSet(null)
            for (x in listOfNotNull(t, armed).distinct()) {
                if (!x.clicked) {
                    x.cancelled = true
                    x.latch.countDown()
                }
            }
        }

        /** O último envio armado já terminou (apertou Enviar, foi desfeito ou o prazo acabou)? */
        fun armedDone(): Boolean = armed?.let { it.clicked || it.cancelled || SystemClock.elapsedRealtime() > it.deadline } ?: true

        /**
         * Espera o "Enviar" ser apertado por até [timeoutMs]. Se o tempo acabar, o serviço continua
         * tentando até o prazo do [arm] e, se conseguir depois, avisa na tela.
         */
        fun awaitSent(timeoutMs: Long): Boolean {
            val t = armed ?: return false
            if (!t.clicked && !t.cancelled) {
                try { t.latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { }
            }
            val ok = t.clicked
            if (!ok && !t.cancelled) t.gaveUp = true
            return ok
        }

        /**
         * Roda [block] na thread das telas e espera até [timeoutMs] (v85). Se a espera acabar antes de o bloco começar, ele
         * não roda mais; [block] recebe o aviso de "quem pediu desistiu" para não tocar em nada depois disso. O resultado
         * só volta inteiro (nada de lista ainda sendo preenchida: em 13/12 a v84 podia devolver uma lista que a outra
         * thread ainda enchia, e a saída de casa caía com erro).
         */
        private fun <T> onWork(service: WhatsAppSender, timeoutMs: Long, block: (AtomicBoolean) -> T?): T? =
            runOn(service.work, timeoutMs, block)

        /** O mesmo que [onWork], em qualquer [handler] (separado para os testes). */
        internal fun <T> runOn(handler: Handler, timeoutMs: Long, block: (AtomicBoolean) -> T?): T? {
            // já na thread do [handler]: roda direto (esperar a si mesma travaria)
            if (Looper.myLooper() == handler.looper) {
                return try { block(AtomicBoolean(false)) } catch (e: Exception) { null }
            }
            val result = AtomicReference<T?>(null)
            val late = AtomicBoolean(false)
            val done = CountDownLatch(1)
            val posted = handler.post {
                try {
                    if (!late.get()) result.set(block(late))
                } catch (e: Exception) {
                } finally {
                    done.countDown()
                }
            }
            if (!posted) return null
            val finished = try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { false }
            if (!finished) {
                late.set(true)
                return null
            }
            return result.get()
        }

        /**
         * Roda [block] na thread das telas com a tela da frente, se ela for do pacote [pkg] (v74, para a tela da BYD de
         * inicialização automática). Null se a tela da frente for de outro app, se o serviço estiver parado ou se demorar.
         */
        fun <T> withFront(pkg: String, timeoutMs: Long = 4_000, block: (AccessibilityNodeInfo) -> T): T? {
            val service = instance ?: return null
            return onWork<T>(service, timeoutMs) { _ ->
                val root = service.rootInActiveWindow
                if (root != null && root.packageName?.toString() == pkg) block(root) else null
            }
        }

        /**
         * Os textos da tela da frente do [pkg], cada um com os ids da view e dos pais (v79, para ler o limite de
         * velocidade do Waze). Null = outro app na frente, serviço parado ou demorou.
         */
        fun frontNodes(pkg: String, max: Int = 400): List<Limite.Node>? = withFront(pkg, 2_000) { root ->
            val out = mutableListOf<Limite.Node>()
            var left = MAX_VISIT_TEXTS
            fun walk(n: AccessibilityNodeInfo?, path: String, depth: Int) {
                if (n == null || depth > 40 || out.size >= max || left <= 0) return
                left--
                val id = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
                val p = when {
                    id.isEmpty() -> path
                    path.isEmpty() -> id
                    else -> "$path/$id"
                }
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                // v85: só o que aparece na tela (um limite escondido do Waze não fica "valendo")
                if ((t.isNotEmpty() || d.isNotEmpty()) && n.isVisibleToUser) out += Limite.Node(p, t, d)
                for (i in 0 until n.childCount) {
                    if (out.size >= max || left <= 0) return
                    walk(n.getChild(i), p, depth + 1)
                }
            }
            walk(root, "", 0)
            out.toList()
        }

        /** O app da janela ativa agora (null = serviço parado ou sem janela). */
        fun activePackage(): String? {
            val service = instance ?: return null
            return onWork<String>(service, 3_000) { _ -> service.rootInActiveWindow?.packageName?.toString() }
        }

        /** O "voltar" do sistema (como a seta de voltar da tela). */
        fun pressBack(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_BACK) ?: false

        /**
         * Textos visíveis do app que está na frente, se for o pacote pedido (sem abrir nada). Vazia se for outro app,
         * se o serviço estiver parado ou se demorar mais de 4 s (v85: nunca uma lista ainda sendo preenchida).
         */
        fun frontTexts(pkg: String): List<String> = withFront(pkg, 4_000) { root -> textsOf(root) } ?: emptyList()

        /** Os textos de uma tela, de cima para baixo, olhando no máximo [MAX_VISIT_TEXTS] itens. */
        private fun textsOf(root: AccessibilityNodeInfo): List<String> {
            val out = mutableListOf<String>()
            var left = MAX_VISIT_TEXTS
            fun walk(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 40 || left <= 0) return
                left--
                val t = n.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) out.add(t)
                for (i in 0 until n.childCount) {
                    if (left <= 0) return
                    walk(n.getChild(i), depth + 1)
                }
            }
            walk(root, 0)
            return out.toList()
        }

        /**
         * Toca, no app que está na frente, no primeiro item cujo texto bate com um dos candidatos
         * (primeiro igual, depois "contém"). Tenta por até `timeoutMs`. Não sai do app.
         * v85: se uma tentativa demorar mais de 4 s, desiste em vez de mandar outra por cima (dava dois toques no Waze).
         */
        fun clickFront(pkg: String, candidates: List<String>, timeoutMs: Long): String? {
            if (instance == null) return null
            val wanted = candidates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (wanted.isEmpty()) return null
            val end = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < end) {
                val service = instance ?: return null
                val clicked = AtomicReference<String?>(null)
                val late = AtomicBoolean(false)
                val done = CountDownLatch(1)
                val posted = service.work.post {
                    try {
                        if (!late.get()) clicked.set(service.clickIn(pkg, wanted, late))
                    } catch (e: Exception) {
                    } finally {
                        done.countDown()
                    }
                }
                if (!posted) return null
                val finished = try { done.await(4, TimeUnit.SECONDS) } catch (e: InterruptedException) { false }
                if (!finished) {
                    late.set(true)
                    return null
                }
                clicked.get()?.let { return it }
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
