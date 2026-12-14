package com.wesley.carhome

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A chave do Jarvis em Ferramentas utilitárias > "Desativar inicialização automática", a tela da BYD
 * (com.byd.appstartmanagement). Ali, chave ligada (azul) = o app NÃO inicia sozinho; a do Jarvis precisa ficar desligada
 * (cinza). A BYD liga essa chave de novo a cada atualização do app, e o Wesley desligava à mão (pedido de 13/12: fazer
 * como o Electro faz).
 *
 * Depois de cada atualização (e pelo botão em Configurações), com o carro parado em P:
 *  1. abre a tela da BYD;
 *  2. acha a linha "Jarvis" (rolando a lista, se precisar);
 *  3. se a chave dela está ligada, toca nela uma vez e confere que desligou; se já está desligada, não toca em nada;
 *  4. volta para a tela de antes.
 * Só nessa tela da BYD, só na linha do Jarvis e só para desligar: nunca liga, nunca mexe em outro app. Se algo não for
 * como o esperado (outra tela, duas linhas Jarvis, nenhuma chave ou mais de uma, uma pergunta da BYD depois do toque),
 * para sem tocar em mais nada, anota no registro o que viu e avisa para fazer à mão.
 */
object InicioAutomatico {
    const val BYD_PKG = "com.byd.appstartmanagement"
    private const val TAG = "inicialização automática"

    /** Espera depois da atualização: a BYD liga a chave ao instalar, e você ainda está na tela do instalador. */
    private const val AFTER_UPDATE_MS = 25_000L
    private const val AFTER_START_MS = 40_000L
    /** Tentativas que abriram a tela e não conseguiram por acaso, por versão (a segunda fica para a próxima partida). */
    const val MAX_TRIES = 2

    private val running = AtomicBoolean(false)
    @Volatile private var handler: Handler? = null

    // ---------- o que o Jarvis vê da tela (separado para os testes, sem a tela de verdade) ----------

    /** Um item da tela: um texto, uma chave, uma linha da lista. */
    interface Item {
        val text: String?
        val checkable: Boolean
        val checked: Boolean
        val clickable: Boolean
        val scrollable: Boolean
        val className: String?
        val parent: Item?
        fun children(): List<Item>
        fun click(): Boolean
        fun scrollForward(): Boolean
    }

    sealed class Row {
        /** A linha do Jarvis: o caminho da linha até a chave (a chave é o último). */
        class Found(val path: List<Item>) : Row() {
            val switch: Item get() = path.last()
            val checked: Boolean get() = switch.checked
            /** Onde tocar: a própria chave ou, se ela não aceita toque, o mais perto dela dentro da linha. */
            val target: Item? get() = path.lastOrNull { it.clickable }
        }

        /** Não está na parte da lista que aparece; [seen] = os textos que apareceram. */
        class Missing(val seen: List<String>) : Row()

        /** Algo fora do esperado: não toca em nada. */
        class Problem(val why: String) : Row()
    }

    /**
     * Acha a linha [label] e a chave dela. Exige exatamente uma linha com esse nome e, subindo a partir do nome, o
     * primeiro pedaço da tela que tem alguma chave precisa ter exatamente uma (a da linha).
     */
    internal fun findRow(root: Item, label: String): Row {
        val wanted = label.trim()
        val texts = mutableListOf<String>()
        val matches = mutableListOf<Item>()
        fun walk(n: Item, depth: Int) {
            if (depth > 40) return
            val t = n.text?.trim().orEmpty()
            if (t.isNotEmpty()) {
                texts += t
                if (t.equals(wanted, ignoreCase = true)) matches += n
            }
            for (c in n.children()) walk(c, depth + 1)
        }
        walk(root, 0)
        if (matches.isEmpty()) return Row.Missing(texts.distinct().take(25))
        if (matches.size > 1) return Row.Problem("${matches.size} linhas com o nome $wanted")
        var anc: Item? = matches[0]
        for (level in 1..5) {
            anc = anc?.parent ?: break
            val paths = switchPaths(anc)
            if (paths.size == 1) return Row.Found(paths[0])
            if (paths.size > 1) return Row.Problem("${paths.size} chaves junto do nome $wanted")
        }
        return Row.Problem("a linha do $wanted não tem chave")
    }

    /** Os caminhos de [root] até cada item que liga e desliga (chave, caixa de marcar). */
    internal fun switchPaths(root: Item): List<List<Item>> {
        val out = mutableListOf<List<Item>>()
        fun walk(n: Item, path: List<Item>, depth: Int) {
            if (depth > 12) return
            val p = path + n
            if (n.checkable) {
                out += p
                return
            }
            for (c in n.children()) walk(c, p, depth + 1)
        }
        walk(root, emptyList(), 0)
        return out
    }

    /** A primeira lista que rola (de cima para baixo, por nível). */
    internal fun firstScrollable(root: Item): Item? {
        val queue = ArrayDeque<Pair<Item, Int>>()
        queue.add(root to 0)
        while (queue.isNotEmpty()) {
            val (n, depth) = queue.removeFirst()
            if (n.scrollable) return n
            if (depth < 20) for (c in n.children()) queue.add(c to depth + 1)
        }
        return null
    }

    /** Um item de verdade da tela, pelo serviço de acessibilidade. */
    private class NodeItem(val n: AccessibilityNodeInfo) : Item {
        override val text: String? get() = n.text?.toString()
        override val checkable: Boolean get() = n.isCheckable
        override val checked: Boolean get() = n.isChecked
        override val clickable: Boolean get() = n.isClickable && n.isEnabled
        override val scrollable: Boolean get() = n.isScrollable
        override val className: String? get() = n.className?.toString()
        override val parent: Item? get() = n.parent?.let { NodeItem(it) }
        override fun children(): List<Item> = (0 until n.childCount).mapNotNull { i -> n.getChild(i)?.let { NodeItem(it) } }
        override fun click(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        override fun scrollForward(): Boolean = n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    // ---------- resultado ----------

    enum class Kind {
        /** A chave do Jarvis está desligada agora (desligada pelo Jarvis ou já estava). */
        DONE,
        /** Não deu para tentar agora (carro andando, serviço do volante parado, conversa aberta): tenta depois. */
        LATER,
        /** Abriu a tela e algo deu errado por acaso (a tela demorou, o toque não pegou): conta como tentativa. */
        FAILED,
        /** A tela não é como o esperado (sem a linha, duas linhas, outra chave, uma pergunta): não tenta de novo sozinho. */
        STOPPED,
        /** Esta central não tem a tela, ou ela não abre: não adianta tentar de novo nesta versão. */
        IMPOSSIBLE,
    }

    class Result(val kind: Kind, val text: String, val changed: Boolean = false) {
        val ok: Boolean get() = kind == Kind.DONE
    }

    // ---------- quando ----------

    private fun bg(): Handler = handler ?: synchronized(this) {
        handler ?: Handler(HandlerThread("inicio-automatico").also { it.start() }.looper).also { handler = it }
    }

    private fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
    } catch (e: Exception) {
        "?"
    }

    private fun sinceUpdateMs(ctx: Context): Long = try {
        System.currentTimeMillis() - ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    /** Tentativas que falharam nesta versão (guardadas como "versão:quantas"). */
    internal fun triesFor(saved: String, version: String): Int =
        saved.substringAfterLast(':', "").toIntOrNull()?.takeIf { saved.substringBeforeLast(':') == version } ?: 0

    /** Falta conferir nesta versão (e ainda não esgotou as tentativas)? */
    fun pending(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val v = version(app)
        return cfg.autoStartVersion != v && triesFor(cfg.autoStartTries, v) < MAX_TRIES
    }

    /** O app acabou de ser atualizado (aviso do sistema): confere a chave uns 25 s depois. */
    fun afterUpdate(ctx: Context) {
        val app = ctx.applicationContext
        bg().postDelayed({ maybeRun(app, "depois da atualização") }, AFTER_UPDATE_MS)
    }

    /** O carro ligou: se ficou pendente, tenta uns 40 s depois, com o carro parado em P. */
    fun afterCarStart(ctx: Context) {
        val app = ctx.applicationContext
        if (!pending(app)) return
        bg().postDelayed({ maybeRun(app, "na partida") }, AFTER_START_MS)
    }

    /**
     * Tenta agora, se estiver pendente. As conferências de cada minuto do serviço fixo tentam enquanto estiver pendente
     * (v84): com o carro andando ou fora de P, a tentativa só anota "depois" e não mexe na tela. Antes eram só os 10
     * minutos depois da atualização, e em 13/12 as duas atualizações foram instaladas com o carro andando: a chave ficou
     * ligada até a próxima partida.
     */
    fun maybeRun(ctx: Context, why: String) {
        val app = ctx.applicationContext
        if (running.get() || !pending(app)) return
        if (why == "conferência" && !checkAllowed(sinceUpdateMs(app))) return
        bg().post {
            if (!pending(app)) return@post
            val r = run(app)
            record(app, r, why, manual = false)
        }
    }

    /** A conferência de cada minuto pode tentar? Só depois dos primeiros 25 s da atualização (a tentativa da atualização vem antes). */
    internal fun checkAllowed(sinceUpdateMs: Long): Boolean = sinceUpdateMs >= AFTER_UPDATE_MS

    /** Pelo botão em Configurações (fora da thread da tela). */
    fun runFromButton(ctx: Context): Result {
        val app = ctx.applicationContext
        val r = run(app)
        record(app, r, "botão em Configurações", manual = true)
        return r
    }

    /** O último "não deu agora" anotado (as conferências de cada minuto não repetem a mesma linha). */
    @Volatile private var lastLater: String? = null

    /** Guarda o resultado, anota no registro e avisa (só o que precisa de você). */
    private fun record(app: Context, r: Result, why: String, manual: Boolean) {
        if (r.kind == Kind.LATER && !manual) {
            if (r.text == lastLater) return
            lastLater = r.text
        } else {
            lastLater = null
        }
        val cfg = Config(app)
        val v = version(app)
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR")).format(Date())
        var lastTry = false
        when (r.kind) {
            Kind.DONE, Kind.IMPOSSIBLE, Kind.STOPPED -> cfg.autoStartVersion = v
            Kind.FAILED -> {
                val n = triesFor(cfg.autoStartTries, v) + 1
                cfg.autoStartTries = "$v:$n"
                lastTry = n >= MAX_TRIES
            }
            Kind.LATER -> { }
        }
        cfg.autoStartLast = "$stamp, versão $v ($why): ${r.text}"
        if (r.kind == Kind.DONE) Registro.i(TAG, "${r.text} ($why)") else Registro.w(TAG, "${r.text} ($why)")
        if (manual) return
        val main = Handler(Looper.getMainLooper())
        when {
            r.kind == Kind.DONE && r.changed -> main.post {
                try { Toast.makeText(app, "Desliguei a inicialização automática do Jarvis na tela da BYD.", Toast.LENGTH_LONG).show() } catch (e: Exception) { }
            }
            r.kind == Kind.IMPOSSIBLE || r.kind == Kind.STOPPED || lastTry -> main.post {
                OverlayService.notice(
                    app,
                    "Não consegui desligar a inicialização automática do Jarvis na tela da BYD. " +
                        "Desligue à mão em Ferramentas utilitárias, Desativar inicialização automática.",
                )
            }
        }
    }

    // ---------- o trabalho ----------

    /** Por que não dá para abrir a tela da BYD agora (null = dá). */
    internal fun blockedNow(): String? {
        if (OverlayService.running || Brain.hasQuestion()) return "a janelinha de voz está aberta"
        val s = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxByOrNull { it.gotAt }
        if (s != null && SystemClock.elapsedRealtime() - s.gotAt < 2 * 60_000L) {
            if ((s.speed ?: 0.0) >= 3.0) return "o carro está andando (só com ele parado em P)"
            if (s.on == true && s.gear != null && s.gear != "P") return "o carro não está em P (só com ele parado em P)"
        }
        return null
    }

    /** A tela da BYD a abrir: a de início do app, ou a única tela aberta a outros apps. */
    internal fun findScreen(pm: PackageManager): ComponentName? {
        try { pm.getLaunchIntentForPackage(BYD_PKG)?.component?.let { return it } } catch (e: Exception) { }
        val main = try { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).setPackage(BYD_PKG), 0) } catch (e: Exception) { emptyList() }
        main.map { it.activityInfo }.firstOrNull { it.exported }?.let { return ComponentName(it.packageName, it.name) }
        val acts = (try { pm.getPackageInfo(BYD_PKG, PackageManager.GET_ACTIVITIES).activities?.toList() } catch (e: Exception) { null }).orEmpty()
        return acts.filter { it.exported && it.permission == null }.singleOrNull()?.let { ComponentName(it.packageName, it.name) }
    }

    /** As telas do app da BYD, para o registro quando não der para abrir. */
    internal fun describeActivities(pm: PackageManager): String {
        val acts = (try { pm.getPackageInfo(BYD_PKG, PackageManager.GET_ACTIVITIES).activities?.toList() } catch (e: Exception) { null }).orEmpty()
        if (acts.isEmpty()) return "nenhuma tela listada"
        return acts.take(12).joinToString { a ->
            a.name.removePrefix(BYD_PKG) + (if (a.exported) "" else " (fechada)") + (a.permission?.let { " [pede $it]" } ?: "")
        }
    }

    /** Faz a conferência inteira (fora da thread da tela). Uma de cada vez. */
    private fun run(app: Context): Result {
        if (!running.compareAndSet(false, true)) return Result(Kind.LATER, "já estou conferindo a chave")
        try {
            val pm = app.packageManager
            val installed = try { pm.getPackageInfo(BYD_PKG, 0); true } catch (e: Exception) { false }
            if (!installed) return Result(Kind.IMPOSSIBLE, "esta central não tem a tela da BYD de inicialização automática")
            if (!WhatsAppSender.isRunning()) return Result(Kind.LATER, "o serviço do volante está parado (é ele que toca na tela)")
            blockedNow()?.let { return Result(Kind.LATER, it) }
            val screen = findScreen(pm)
                ?: return Result(Kind.IMPOSSIBLE, "não achei como abrir a tela da BYD (telas: ${describeActivities(pm)})")
            val label = (try { app.applicationInfo.loadLabel(pm).toString().trim() } catch (e: Exception) { "" }).ifBlank { "Jarvis" }
            val t0 = SystemClock.elapsedRealtime()
            try {
                app.startActivity(Intent().setComponent(screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                return Result(
                    Kind.IMPOSSIBLE,
                    "a BYD não deixou abrir a tela ${screen.className.removePrefix(BYD_PKG)} (${e.javaClass.simpleName}; telas: ${describeActivities(pm)})",
                )
            }
            val r = try { onScreen(label, pm) } finally { leave() }
            val secs = KeepAlive.seconds(SystemClock.elapsedRealtime() - t0)
            return Result(r.kind, "${r.text} ($secs s)", r.changed)
        } catch (e: Throwable) {
            return Result(Kind.FAILED, "erro: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            running.set(false)
        }
    }

    /** Com a tela da BYD aberta: acha a linha, desliga se precisar e confere. */
    private fun onScreen(label: String, pm: PackageManager): Result {
        var row: Row? = null
        var appearedAt = 0L
        var scrolls = 0
        var lastSeen: List<String>? = null
        val end = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < end) {
            val r = WhatsAppSender.withFront(BYD_PKG) { root -> findRow(NodeItem(root), label) }
            if (r == null) {
                Thread.sleep(400)
                continue
            }
            if (appearedAt == 0L) appearedAt = SystemClock.elapsedRealtime()
            row = r
            if (r is Row.Missing) {
                // a lista pode demorar a carregar: espera até 2,5 s antes de rolar; rola até 8 vezes, enquanto ela mudar
                if (SystemClock.elapsedRealtime() - appearedAt < 2_500L) {
                    Thread.sleep(400)
                    continue
                }
                if (scrolls < 8 && r.seen != lastSeen) {
                    lastSeen = r.seen
                    val scrolled = WhatsAppSender.withFront(BYD_PKG) { root -> firstScrollable(NodeItem(root))?.scrollForward() ?: false } ?: false
                    if (scrolled) {
                        scrolls++
                        Thread.sleep(600)
                        continue
                    }
                }
            }
            break
        }
        val found = when (val r = row) {
            null -> return Result(Kind.FAILED, "a tela da BYD não apareceu em 10 s (telas: ${describeActivities(pm)})")
            is Row.Missing -> return Result(Kind.STOPPED, "não achei o $label na lista da BYD (vi: ${r.seen.take(12).joinToString(", ")})")
            is Row.Problem -> return Result(Kind.STOPPED, "nada tocado: ${r.why}")
            is Row.Found -> r
        }
        val kind = found.switch.className?.substringAfterLast('.') ?: "?"
        if (!found.checked) return Result(Kind.DONE, "a chave do $label já estava desligada; não toquei em nada")
        // toca uma vez, com a tela de agora (e só se continuar ligada)
        val clicked = WhatsAppSender.withFront(BYD_PKG) { root ->
            val now = findRow(NodeItem(root), label)
            now is Row.Found && now.checked && now.target?.click() == true
        } ?: false
        if (!clicked) return Result(Kind.FAILED, "não consegui tocar na chave do $label ($kind)")
        // confere por até 2 s
        val checkEnd = SystemClock.elapsedRealtime() + 2_000L
        while (SystemClock.elapsedRealtime() < checkEnd) {
            Thread.sleep(500)
            val after = WhatsAppSender.withFront(BYD_PKG) { root -> findRow(NodeItem(root), label) }
            if (after is Row.Found && !after.checked) {
                return Result(Kind.DONE, "a chave do $label estava ligada; toquei uma vez e ela desligou ($kind)", changed = true)
            }
            if (after !is Row.Found) {
                // outra coisa na frente (uma pergunta da BYD?): não responde nada
                val seen = WhatsAppSender.frontTexts(BYD_PKG).take(8)
                return Result(
                    Kind.STOPPED,
                    if (seen.isEmpty()) "depois do toque a tela da BYD saiu da frente; confira a chave à mão"
                    else "depois do toque apareceu outra coisa na tela da BYD (${seen.joinToString(" / ")}); não respondi nada",
                )
            }
        }
        return Result(Kind.STOPPED, "toquei na chave do $label, mas ela continuou ligada ($kind)")
    }

    /** Fecha a tela da BYD (o voltar do sistema), só se ela estiver na frente; no máximo duas vezes. */
    private fun leave() {
        for (i in 0 until 2) {
            if (WhatsAppSender.activePackage() != BYD_PKG) return
            WhatsAppSender.pressBack()
            Thread.sleep(700)
        }
    }
}
