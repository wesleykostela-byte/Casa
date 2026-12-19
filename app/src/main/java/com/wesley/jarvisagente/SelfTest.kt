package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Autoteste do agente no aparelho, SEM efeitos irreversíveis: não toca em nada, não digita, não abre app.
 * Mede e grava no log (tag AUTOTESTE):
 *  1. parse de ~30 frases (tempo e se o resultado bate com a JVM — pega diferença de regex do Android);
 *  2. leitura da árvore de acessibilidade (tempo, nº de nós) pelo mesmo ScreenReader do Claude;
 *  3. captura de tela (tempo da captura e do JPEG);
 *  4. rolar e voltar (ação de rolagem + rolagem de volta) na lista da tela atual;
 *  5. mostrar e esconder os números e a grade (sobreposição);
 *  6. sonda de volume reversível (Android 17 ignora mudança de volume de app sem tela/FGS): sobe 1 nível e volta.
 *
 * Como ligar (coordenador): `SelfTest.run(this, local = { router.handle(it) }, progress = { overlay.status(it, 4000) })`
 * de uma thread de trabalho. Com [local] os passos 4 e 5 usam o caminho real do LocalRouter ("rola pra baixo",
 * "mostra os números"...) e medem o comando local de ponta a ponta. Sem [local] usa ações diretas de acessibilidade.
 * Se chamado na thread principal, roda numa thread própria e devolve logo "Autoteste iniciado".
 */
object SelfTest {

    @Volatile var running = false
        private set

    private val main = Handler(Looper.getMainLooper())

    /** Frase → resultado do CommandParser na JVM (v1.0.12). Diferença no aparelho = regex/ICU ou parser mudou. */
    private val FRASES = listOf(
        "volta" to "Global(action=back)",
        "tela inicial" to "Global(action=home)",
        "apps recentes" to "Global(action=recents)",
        "abre as notificações" to "Global(action=notifications)",
        "painel rápido" to "Global(action=quick_settings)",
        "tira um print" to "Global(action=screenshot)",
        "rola a tela para baixo" to "Scroll(dir=down, toEnd=false)",
        "volta pro topo" to "Scroll(dir=up, toEnd=true)",
        "abre o WhatsApp" to "OpenApp(name=WhatsApp)",
        "abre o YouTube" to "OpenApp(name=YouTube)",
        "liga a lanterna" to "Torch(on=true)",
        "desliga a lanterna" to "Torch(on=false)",
        "volume 30" to "Volume(mode=set, value=30)",
        "aumenta o volume" to "Volume(mode=up, value=-1)",
        "brilho 50" to "Brightness(mode=set, value=50)",
        "liga o wi-fi" to "Toggle(what=wifi, on=true)",
        "desliga o bluetooth" to "Toggle(what=bluetooth, on=false)",
        "modo silencioso" to "Ringer(mode=silent)",
        "que horas são" to "Info(kind=time)",
        "timer de 10 minutos" to "Timer(seconds=600, label=Jarvis)",
        "me acorda às 7 horas" to "Alarm(hour=7, minute=0, label=null)",
        "quanto é 15% de 200" to "Calc(expr=15 % de 200, value=30.0)",
        "toca em Configurações" to "Tap(target=Configurações, long=false)",
        "pesquisa receita de bolo" to "WebSearch(q=receita de bolo, engine=smart)",
        "mostra os números" to "Marks(mode=numbers)",
        "esconde os números" to "Marks(mode=hide)",
        "sete" to "Number(n=7, explicit=false, long=false)",
        "número 12" to "Number(n=12, explicit=true, long=false)",
        "manda mensagem pra Maria dizendo oi" to "Message(who=Maria, text=oi)",
        "qual a capital da França" to "-",
    )
    private val SEQUENCIAS = listOf(
        "volta e abre o whatsapp" to "Global(action=back) | OpenApp(name=whatsapp)",
        "volume 30 e brilho 50" to "Volume(mode=set, value=30) | Brightness(mode=set, value=50)",
        "toca em Conexões e depois em Wi-Fi" to "Tap(target=Conexões, long=false) | Tap(target=Wi-Fi, long=false)",
    )

    /**
     * @param service o serviço de acessibilidade ativo
     * @param local executor de comando local (ex.: `{ router.handle(it) }`); null = ações diretas
     * @param progress mostra o andamento (ex.: na bolha); null = `service.status`
     * @param delayMs espera antes de começar (ex.: tempo de a tela do app sumir)
     * @return o relatório (também vai para o log)
     */
    fun run(
        service: AgentService,
        local: ((String) -> Pair<String, Boolean>?)? = null,
        progress: ((String) -> Unit)? = null,
        delayMs: Long = 0,
    ): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread({ run(service, local, progress, delayMs) }, "jarvis-autoteste").start()
            return "Autoteste iniciado; o resultado vai para o log."
        }
        synchronized(this) {
            if (running) return "Autoteste já está rodando."
            running = true
        }
        val say: (String) -> Unit = progress ?: { t -> service.status(t) }
        val out = ArrayList<String>()
        fun log(s: String) { out.add(s); try { JLog.i("AUTOTESTE", s) } catch (_: Throwable) {} }
        fun passo(nome: String, f: () -> Unit) {
            try { f() } catch (e: InterruptedException) { throw e } catch (t: Throwable) {
                log("✗ $nome: erro ${t.javaClass.simpleName}: ${t.message?.take(120)}")
                try { JLog.e("AUTOTESTE", "Falha no passo $nome", t) } catch (_: Throwable) {}
            }
        }
        try {
            if (delayMs > 0) Thread.sleep(delayMs)
            log("=== Autoteste — Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})" +
                    (Diagnostico.oneUi()?.let { " · One UI $it" } ?: "") + " · ${Build.MODEL} · escuta(FGS)=${MicService.running} ===")
            say("Autoteste: comandos…"); passo("Comandos") { parse(::log) }
            say("Autoteste: lendo a tela…"); passo("Árvore") { arvore(service, ::log) }
            say("Autoteste: captura de tela…"); passo("Captura") { captura(service, ::log) }
            say("Autoteste: rolando…"); passo("Rolar") { rolar(service, local, ::log) }
            say("Autoteste: números…"); passo("Números") { numeros(service, local, ::log) }
            passo("Volume") { volume(service, ::log) }
            log("=== Autoteste concluído ===")
            say("Autoteste concluído (resultado no log).")
        } catch (_: InterruptedException) {
            log("Autoteste interrompido.")
        } finally {
            try { service.clearMarks() } catch (_: Throwable) {}
            running = false
        }
        return out.joinToString("\n")
    }

    // ---------- 1. parser ----------

    private fun parse(log: (String) -> Unit) {
        var difs = 0
        var locais = 0
        val tempos = ArrayList<Double>()
        repeat(3) { CommandParser.parse("volta") }   // aquece (compila os padrões)
        for ((frase, esperado) in FRASES) {
            val t0 = System.nanoTime()
            val c = CommandParser.parse(frase)
            tempos.add((System.nanoTime() - t0) / 1e6)
            val got = c?.toString() ?: "-"
            if (c != null) locais++
            if (got != esperado) { difs++; log("  ✗ \"$frase\": esperado $esperado, veio $got") }
        }
        for ((frase, esperado) in SEQUENCIAS) {
            val got = CommandParser.parseSequence(frase)?.joinToString(" | ") { it.second.toString() } ?: "-"
            if (got != esperado) { difs++; log("  ✗ sequência \"$frase\": esperado $esperado, veio $got") }
        }
        tempos.sort()
        val med = tempos[tempos.size / 2]; val max = tempos.last()
        log((if (difs == 0) "✓" else "✗") + " Comandos: ${FRASES.size} frases + ${SEQUENCIAS.size} sequências; $locais locais; " +
                "$difs diferença(s) da JVM; parse mediana ${"%.2f".format(med)} ms, pior ${"%.2f".format(max)} ms")
    }

    // ---------- 2. árvore ----------

    private fun arvore(service: AgentService, log: (String) -> Unit) {
        val reader = ScreenReader(service)   // observe(false) não usa a thread de captura
        val ts = ArrayList<Long>()
        var nos = 0; var chars = 0; var pkg: String? = null
        repeat(3) {
            val t0 = SystemClock.elapsedRealtime()
            val o = reader.observe(withImage = false)
            ts.add(SystemClock.elapsedRealtime() - t0)
            nos = o.nodes.size; chars = o.text.length; pkg = o.foregroundPackage
            Thread.sleep(150)
        }
        ts.sort()
        log((if (nos > 0) "✓" else "✗") + " Árvore: $nos elementos, ${chars / 1000} mil caracteres (~${chars / 4} tokens), app na frente: ${pkg ?: "?"}; " +
                "leitura mediana ${ts[1]} ms (${ts.joinToString("/")} ms)")
    }

    // ---------- 3. captura ----------

    private fun captura(service: AccessibilityService, log: (String) -> Unit) {
        val ex = Executors.newSingleThreadExecutor()
        try {
            var tentativa = 0
            while (true) {
                val latch = CountDownLatch(1)
                var bmp: Bitmap? = null
                var erro = 0
                val t0 = SystemClock.elapsedRealtime()
                service.takeScreenshot(Display.DEFAULT_DISPLAY, ex, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                        try {
                            val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                            bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            r.hardwareBuffer.close()
                        } catch (_: Throwable) {}
                        latch.countDown()
                    }
                    override fun onFailure(errorCode: Int) { erro = errorCode; latch.countDown() }
                })
                val ok = latch.await(4, TimeUnit.SECONDS)
                val tCap = SystemClock.elapsedRealtime() - t0
                val b = bmp
                if (b == null) {
                    // 3 = pedido rápido demais depois de outra captura: tenta de novo uma vez.
                    if (erro == 3 && tentativa++ == 0) { Thread.sleep(1100); continue }
                    val porque = when {
                        !ok -> "sem resposta em 4 s"
                        erro == 6 -> "a tela atual é protegida (app bloqueia captura)"
                        erro == 2 -> "sem permissão de captura (canTakeScreenshot)"
                        else -> "erro $erro"
                    }
                    log("✗ Captura: falhou ($porque) em $tCap ms")
                    return
                }
                val t1 = SystemClock.elapsedRealtime()
                val s = minOf(1f, 1280f / maxOf(b.width, b.height))
                val scaled = if (s < 1f) Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true) else b
                val bos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 72, bos)
                val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP).length
                val tJpg = SystemClock.elapsedRealtime() - t1
                log("✓ Captura: ${b.width}×${b.height} em $tCap ms; reduzir+JPEG ${scaled.width}×${scaled.height} em $tJpg ms (${b64 / 1024} KB em base64)")
                if (scaled !== b) scaled.recycle()
                b.recycle()
                return
            }
        } finally {
            ex.shutdown()
        }
    }

    // ---------- 4. rolar e voltar ----------

    /** Assinatura simples do conteúdo da tela, para saber se a rolagem mudou algo. */
    private fun assinatura(service: AccessibilityService): Int {
        val root = service.rootInActiveWindow ?: return 0
        var h = 17; var n = 0
        val fila = ArrayDeque<AccessibilityNodeInfo>(); fila.add(root)
        while (fila.isNotEmpty() && n < 400) {
            val x = fila.removeFirst(); n++
            val t = x.text?.toString() ?: x.contentDescription?.toString()
            if (t != null) h = h * 31 + t.hashCode()
            val r = Rect(); x.getBoundsInScreen(r); h = h * 31 + r.top
            for (i in 0 until x.childCount) x.getChild(i)?.let { fila.add(it) }
        }
        return h
    }

    private fun esperaMudar(service: AccessibilityService, antes: Int, maxMs: Long): Long? {
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < maxMs) {
            Thread.sleep(60)
            if (assinatura(service) != antes) return SystemClock.elapsedRealtime() - t0
        }
        return null
    }

    private fun maiorRolavel(service: AccessibilityService): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null; var area = 0L
        val fila = ArrayDeque<AccessibilityNodeInfo>(); fila.add(root)
        var n = 0
        while (fila.isNotEmpty() && n < 600) {
            val x = fila.removeFirst(); n++
            if (x.isScrollable && x.isVisibleToUser) {
                val r = Rect(); x.getBoundsInScreen(r)
                val a = r.width().toLong() * r.height()
                if (a > area) { area = a; best = x }
            }
            for (i in 0 until x.childCount) x.getChild(i)?.let { fila.add(it) }
        }
        return best
    }

    private fun rolar(service: AccessibilityService, local: ((String) -> Pair<String, Boolean>?)?, log: (String) -> Unit) {
        if (local != null) {
            val a0 = assinatura(service)
            val t0 = SystemClock.elapsedRealtime()
            val r1 = local("rola pra baixo")
            val tCmd = SystemClock.elapsedRealtime() - t0
            val mudou = esperaMudar(service, a0, 1500)
            Thread.sleep(400)
            val a1 = assinatura(service)
            val t1 = SystemClock.elapsedRealtime()
            local("rola pra cima")
            val tVolta = SystemClock.elapsedRealtime() - t1
            val voltou = esperaMudar(service, a1, 1500)
            log((if (r1 != null && mudou != null) "✓" else "•") + " Rolar (LocalRouter): \"rola pra baixo\" ${if (r1 == null) "não foi comando local" else "executou em $tCmd ms"}" +
                    ", tela ${if (mudou != null) "mudou em +$mudou ms" else "não mudou (sem lista rolável?)"}; \"rola pra cima\" $tVolta ms" +
                    (if (voltou != null) ", voltou em +$voltou ms" else ""))
            return
        }
        val alvo = maiorRolavel(service)
        if (alvo == null) { log("• Rolar: nenhuma lista rolável nesta tela (abra uma lista e rode de novo)"); return }
        val a0 = assinatura(service)
        val t0 = SystemClock.elapsedRealtime()
        val ok = alvo.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        val tAcao = SystemClock.elapsedRealtime() - t0
        val mudou = if (ok) esperaMudar(service, a0, 1500) else null
        Thread.sleep(400)
        val a1 = assinatura(service)
        val volta = alvo.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        val voltou = if (volta) esperaMudar(service, a1, 1500) else null
        log((if (ok && mudou != null) "✓" else "✗") + " Rolar (ação direta): ação ${if (ok) "aceita em $tAcao ms" else "recusada"}" +
                ", tela ${if (mudou != null) "mudou em +$mudou ms" else "não mudou"}; voltar ${if (volta) "ok" else "recusado"}" +
                (if (voltou != null) " (+$voltou ms)" else ""))
    }

    // ---------- 5. números e grade ----------

    private fun telaUtil(service: AccessibilityService): Rect {
        val b = service.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        return Rect(0, 0, b.width(), b.height())
    }

    private fun clicaveis(service: AccessibilityService): List<Rect> {
        val scr = telaUtil(service)
        val dens = service.resources.displayMetrics.density
        val min = (14 * dens).toInt()
        val out = ArrayList<Rect>()
        val roots = try {
            service.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                .mapNotNull { it.root }.filter { it.packageName?.toString() != service.packageName }
        } catch (_: Throwable) { emptyList() }.ifEmpty { listOfNotNull(service.rootInActiveWindow) }
        for (root in roots) {
            val fila = ArrayDeque<AccessibilityNodeInfo>(); fila.add(root)
            var n = 0
            while (fila.isNotEmpty() && n < 800 && out.size < 99) {
                val x = fila.removeFirst(); n++
                if (x.isVisibleToUser && x.isEnabled && (x.isClickable || x.isLongClickable || x.isCheckable || x.isEditable)) {
                    val r = Rect(); x.getBoundsInScreen(r)
                    if (r.intersect(scr) && r.width() >= min && r.height() >= min && out.none { it == r }) out.add(r)
                }
                for (i in 0 until x.childCount) x.getChild(i)?.let { fila.add(it) }
            }
        }
        return out
    }

    /** Espera a thread principal processar o que já foi postado (mede o atraso da sobreposição). */
    private fun esperaMain(): Long {
        val t0 = SystemClock.elapsedRealtime()
        val l = CountDownLatch(1)
        main.post { l.countDown() }
        l.await(2, TimeUnit.SECONDS)
        return SystemClock.elapsedRealtime() - t0
    }

    private fun numeros(service: AgentService, local: ((String) -> Pair<String, Boolean>?)?, log: (String) -> Unit) {
        if (local != null) {
            val t0 = SystemClock.elapsedRealtime()
            val r = local("mostra os números")
            val t = SystemClock.elapsedRealtime() - t0
            val desenho = esperaMain()
            Thread.sleep(1500)
            val t1 = SystemClock.elapsedRealtime()
            local("esconde os números")
            val tEsc = SystemClock.elapsedRealtime() - t1
            Thread.sleep(300)
            val t2 = SystemClock.elapsedRealtime()
            val g = local("mostra a grade")
            val tg = SystemClock.elapsedRealtime() - t2
            Thread.sleep(1200)
            local("esconde os números")
            log((if (r != null) "✓" else "✗") + " Números (LocalRouter): \"${r?.first ?: "não reconhecido"}\" em $t ms (+$desenho ms para desenhar); " +
                    "esconder $tEsc ms; grade ${if (g != null) "$tg ms" else "não reconhecida"}")
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val alvos = clicaveis(service)
        val tBusca = SystemClock.elapsedRealtime() - t0
        service.showMarks(alvos.mapIndexed { i, r -> (i + 1) to r }, false)
        val desenho = esperaMain()
        Thread.sleep(1500)
        service.clearMarks()
        val scr = telaUtil(service)
        val dens = service.resources.displayMetrics.density
        val cell = maxOf(64 * dens, Math.sqrt(scr.width().toDouble() * scr.height() / 140.0).toFloat())
        val cols = maxOf(2, Math.round(scr.width() / cell)); val rows = maxOf(2, Math.round(scr.height() / cell))
        val cw = scr.width().toFloat() / cols; val ch = scr.height().toFloat() / rows
        val grade = ArrayList<Pair<Int, Rect>>()
        var k = 1
        for (y in 0 until rows) for (x in 0 until cols)
            grade.add(k++ to Rect((x * cw).toInt(), (y * ch).toInt(), ((x + 1) * cw).toInt(), ((y + 1) * ch).toInt()))
        service.showMarks(grade, true)
        val dg = esperaMain()
        Thread.sleep(1200)
        service.clearMarks()
        log((if (alvos.isNotEmpty()) "✓" else "•") + " Números (sobreposição): ${alvos.size} alvos achados em $tBusca ms, desenho +$desenho ms; " +
                "grade ${cols}×$rows (+$dg ms)")
    }

    // ---------- 6. volume (Android 17) ----------

    /**
     * Sobe o volume de mídia 1 nível, lê de volta e restaura. No Android 17 a mudança de volume de app sem
     * atividade visível nem serviço em primeiro plano é ignorada em silêncio (background audio hardening).
     */
    private fun volume(service: AccessibilityService, log: (String) -> Unit) {
        val am = service.getSystemService(AudioManager::class.java)
        val s = AudioManager.STREAM_MUSIC
        if (am.isVolumeFixed) { log("• Volume: volume fixo neste aparelho (pulei)"); return }
        val cur = am.getStreamVolume(s); val max = am.getStreamMaxVolume(s)
        if (cur == 0 || am.isStreamMute(s)) { log("• Volume: mídia no mudo (pulei a sonda para não mexer no mudo)"); return }
        val alvo = if (cur < max) cur + 1 else cur - 1
        am.setStreamVolume(s, alvo, 0)
        Thread.sleep(250)
        val lido = am.getStreamVolume(s)
        am.setStreamVolume(s, cur, 0)
        Thread.sleep(200)
        val volta = am.getStreamVolume(s)
        val obedeceu = lido == alvo
        log((if (obedeceu) "✓" else "✗") + " Volume (sonda reversível, escuta/FGS=${MicService.running}, Android ${Build.VERSION.SDK_INT}): " +
                (if (obedeceu) "o sistema obedeceu" else "o sistema IGNOROU a mudança ($cur→$alvo leu $lido)" +
                        (if (Build.VERSION.SDK_INT >= 37) " — regra de áudio em segundo plano do Android 17: comandos de volume sem a escuta ligada não funcionam" else "")) +
                (if (volta != cur) "; ATENÇÃO: volume ficou em $volta (era $cur)" else ""))
    }
}
