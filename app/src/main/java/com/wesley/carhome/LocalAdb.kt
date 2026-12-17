package com.wesley.carhome

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Acesso ao ADB da própria central (porta 5555), para o que a tela de ajustes da BYD bloqueia. */
object LocalAdb {

    fun isOpen(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 1500) }
        true
    } catch (e: Exception) {
        false
    }

    /**
     * Conecta, roda o bloco e desconecta. Lança exceção com mensagem em português se não der.
     * v85: se o tempo acabar, a conexão é fechada na hora (antes ela ficava esperando, por exemplo o "Permitir depuração?"
     * que ninguém tocou, e o bloco podia rodar minutos depois, quando alguém tocasse: um "fechar e reabrir o Jarvis" que já
     * tinha dado errado acontecia do nada). A thread do ADB não segura o app aberto.
     */
    fun <T> run(ctx: Context, timeoutSeconds: Long, block: (Dadb) -> T): T {
        if (!isOpen()) throw IllegalStateException("O ADB da central está desligado (porta 5555 fechada).")
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "adb-local").apply { isDaemon = true } }
        val conn = AtomicReference<Dadb?>(null)
        val expired = AtomicBoolean(false)
        try {
            val work = executor.submit(Callable {
                val priv = File(ctx.filesDir, "adbkey")
                val pub = File(ctx.filesDir, "adbkey.pub")
                if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
                val adb = Dadb.create("127.0.0.1", 5555, AdbKeyPair.read(priv, pub))
                conn.set(adb)
                // o tempo acabou enquanto conectava: não roda nada
                if (expired.get()) {
                    try { adb.close() } catch (e: Throwable) { }
                    throw IllegalStateException("o tempo do ADB acabou")
                }
                adb.use { block(it) }
            })
            return work.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            expired.set(true)
            try { conn.get()?.close() } catch (x: Throwable) { }
            throw IllegalStateException("O ADB não respondeu. Apareceu \"Permitir depuração?\" na tela? Toque em Sempre permitir e tente de novo.")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw IllegalStateException("Falha no ADB: ${e.cause?.message ?: e.cause}")
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Dá ao app o acesso a notificações (ler respostas do Jarvis) e liga o serviço
     * de acessibilidade (apertar Enviar no WhatsApp), mantendo os serviços de
     * acessibilidade que já estavam ligados por outros apps.
     */
    fun grantJarvisAccess(ctx: Context): String {
        val pkg = ctx.packageName
        val listener = "$pkg/$pkg.JarvisListener"
        val sender = "$pkg/$pkg.WhatsAppSender"
        return run(ctx, 90) { adb ->
            val log = StringBuilder()

            val r1 = adb.shell("cmd notification allow_listener $listener 2>&1")
            log.append("Notificações: ").append(r1.allOutput.trim().ifBlank { "ok" }).append('\n')

            val current = adb.shell("settings get secure enabled_accessibility_services").output.trim()
            // v85: o nosso serviço em qualquer forma ("pacote/pacote.WhatsAppSender" ou "pacote/.WhatsAppSender"); antes só
            // a forma longa saía da lista e a curta ficava junto da nova
            val ours = current.split(':').map { it.trim() }.filter { it.startsWith("$pkg/") }
            val others = current.split(':').map { it.trim() }
                .filter { it.isNotEmpty() && it != "null" && !it.startsWith("$pkg/") }
            // Desliga e liga de novo o nosso serviço: é assim que o sistema passa a valer
            // as capacidades novas dele (ler teclas do volante, ver outros apps).
            if (ours.isNotEmpty()) {
                val off = if (others.isEmpty()) "''" else "'" + others.joinToString(":") + "'"
                adb.shell("settings put secure enabled_accessibility_services $off 2>&1")
                Thread.sleep(1500)
            }
            val value = (others + sender).joinToString(":")
            val r2 = adb.shell("settings put secure enabled_accessibility_services '$value' 2>&1; settings put secure accessibility_enabled 1 2>&1")
            log.append("Acessibilidade: ").append(r2.allOutput.trim().ifBlank { "ok (religada)" }).append('\n')

            // com isso o app religa sozinho o serviço do volante depois de reiniciar, sem precisar do ADB
            val r5 = adb.shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>&1; pm grant $pkg android.permission.POST_NOTIFICATIONS 2>&1; dumpsys deviceidle whitelist +$pkg 2>&1 | head -1; cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>&1; cmd appops set $pkg RUN_IN_BACKGROUND allow 2>&1")
            log.append("Religar sozinho: ").append(r5.allOutput.trim().lines().filter { it.isNotBlank() }.joinToString(" | ").ifBlank { "ok" }.take(200)).append('\n')

            // microfone e localização (para "restaurante perto de mim"), inclusive com o app em segundo
            // plano: a janelinha de voz por cima do Waze conta como segundo plano para o Android
            val r4 = adb.shell("pm grant $pkg android.permission.RECORD_AUDIO 2>&1; pm grant $pkg android.permission.ACCESS_FINE_LOCATION 2>&1; pm grant $pkg android.permission.ACCESS_COARSE_LOCATION 2>&1; pm grant $pkg android.permission.ACCESS_BACKGROUND_LOCATION 2>&1")
            log.append("Microfone e localização: ").append(r4.allOutput.trim().ifBlank { "ok" }).append('\n')

            // deixa o app vir para a frente quando é chamado pelo volante ou volta do WhatsApp
            val r3 = adb.shell("appops set $pkg SYSTEM_ALERT_WINDOW allow 2>&1")
            log.append("Abrir por cima: ").append(r3.allOutput.trim().ifBlank { "ok" }).append('\n')

            log.toString().trim()
        }
    }

    /** Dá ao app as permissões pedidas (as que o Android deixa o ADB dar). Devolve as mensagens de erro, se houver. */
    fun grant(ctx: Context, permissions: List<String>): String {
        val pkg = ctx.packageName
        return run(ctx, 40) { adb ->
            val cmd = permissions.joinToString("; ") { "pm grant $pkg $it 2>&1" }
            adb.shell(cmd).allOutput.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(200)
        }
    }

    /**
     * Destrava o serviço do volante quando o Android o deixa "ligado mas parado" (acontece ao
     * reiniciar o carro; desligar e ligar não resolve, só a parada forçada, que é o que a
     * atualização do app faz). O roteiro roda solto na central porque fechar o app derruba
     * esta conexão: fecha o app, liga o serviço de novo (o sistema reabre o app sozinho),
     * religa a leitura de notificações e avisa o app para subir o serviço fixo.
     */
    fun hardReset(ctx: Context, reopenScreen: Boolean): String {
        val pkg = ctx.packageName
        val sender = "$pkg/$pkg.WhatsAppSender"
        val listener = "$pkg/$pkg.JarvisListener"
        // v85: se a primeira pergunta ao ADB demorar até depois do prazo, o fechar e reabrir não acontece mais (quem pediu
        // já desistiu e anotou que não deu)
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
        return run(ctx, 30) { adb ->
            val current = adb.shell("settings get secure enabled_accessibility_services").output.trim()
            if (android.os.SystemClock.elapsedRealtime() > deadline) throw IllegalStateException("o ADB demorou demais; não fechei o app")
            val others = current.split(':').map { it.trim() }
                .filter { it.isNotEmpty() && it != "null" && !it.startsWith("$pkg/") }
            val value = (others + sender).joinToString(":")
            val steps = mutableListOf(
                "sleep 2",
                "am force-stop $pkg",
                "sleep 2",
                // v85: entre aspas simples (o roteiro já está dentro de aspas simples: '\''): com aspas duplas, um "$" no
                // nome do serviço de outro app (classe interna) era trocado pelo shell e estragava a lista
                "settings put secure enabled_accessibility_services " + shellQuoteInner(value),
                "settings put secure accessibility_enabled 1",
                "sleep 3",
                "cmd notification allow_listener $listener",
                "am broadcast --include-stopped-packages -a $pkg.RELIGAR -n $pkg/.ReligarReceiver",
            )
            if (reopenScreen) steps.add("am start -n $pkg/.MainActivity")
            val r = adb.shell("nohup sh -c '" + steps.joinToString("; ") + "' </dev/null >/dev/null 2>&1 &")
            r.allOutput.trim().ifBlank { "o Jarvis vai fechar e voltar em uns 10 segundos" }
        }
    }

    /**
     * Um valor entre aspas simples DENTRO de um roteiro que já está entre aspas simples (`sh -c '...'`), v85: fecha a
     * aspa de fora, põe uma aspa escapada, o valor e reabre: `'\''valor'\''`. O shell de dentro vê `'valor'` e não troca
     * nada (nem o "$" de classes internas). Nomes de serviço não têm aspas simples; se tiverem, saem.
     */
    internal fun shellQuoteInner(value: String): String = "'\\''" + value.replace("'", "") + "'\\''"

    /** Junta o que o sistema sabe do serviço do volante, para mandar ao Claude analisar. */
    fun wheelReport(ctx: Context): String {
        val pkg = ctx.packageName
        return run(ctx, 60) { adb ->
            val sb = StringBuilder()
            fun section(title: String, cmd: String, max: Int = 5000) {
                val out = try { adb.shell(cmd).allOutput.trim() } catch (e: Throwable) { "erro: ${e.message}" }
                sb.append("== ").append(title).append(" ==\n").append(out.takeLast(max)).append("\n\n")
            }
            section("Central", "getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.model; getprop ro.build.display.id; uptime")
            section("Acessibilidade ligada", "settings get secure enabled_accessibility_services; settings get secure accessibility_enabled")
            section("Estado da acessibilidade", "dumpsys accessibility | head -60", 4000)
            section("App", "dumpsys package $pkg | grep -iE 'versionName|stopped=|enabled=|WRITE_SECURE_SETTINGS|BOOT_COMPLETED' | head -20")
            section("WhatsApp instalados", "pm list packages | grep -i whatsapp")
            section("Processo", "dumpsys activity processes $pkg | grep -iE 'ProcessRecord|adj|state' | head -12")
            // quem está usando o processador e quanta memória sobra: para ver se a central está sobrecarregada e por quem
            // (em 12/12, 19:04, a carga estava em 16, o dobro dos 8 núcleos)
            section("Uso da central", "dumpsys cpuinfo | head -28; echo; grep -E 'MemTotal|MemAvailable|SwapTotal|SwapFree' /proc/meminfo", 4000)
            // sem as linhas de desenho de tela da BYD (debug_draw, DPfinishLw...): em 13/12 elas eram as 160 linhas inteiras
            section(
                "Registro do sistema",
                "logcat -d -b main,system,crash -v time 2>/dev/null | grep -iE '$pkg|AccessibilityManager|AccessibilityService|force.?stop|forceStop|BYDMgmt' | " +
                    "grep -vE '$NOISE' | tail -120",
                9000,
            )
            section("Eventos do app no sistema", "logcat -d -b events -v time 2>/dev/null | grep -iE '$pkg' | tail -40", 4000)
            sb.toString()
        }
    }

    /** Linhas do registro do sistema que só falam de desenhar a tela (a central da BYD escreve muitas). */
    private const val NOISE = "debug_draw|DPfinishLw|debug_focus|debug_input|ViewRootImpl|InputDispatcher|InputMonitor|AnimationUtils|WindowManager|Toast"

    /**
     * O retrato do sistema na hora em que o serviço do volante foi achado parado (v74), SÓ LEITURA: o que o Android diz
     * dos serviços do app (se está esperando a vez de religar, quem está ligado a ele), o estado da acessibilidade e as
     * linhas do registro do sistema sobre o app (quem fechou, quando reabriu). Leva 1 a 3 s.
     */
    fun wheelSnapshot(ctx: Context): String {
        val pkg = ctx.packageName
        return run(ctx, 25) { adb ->
            val sb = StringBuilder()
            fun section(title: String, cmd: String, max: Int) {
                val out = try { adb.shell(cmd).allOutput.trim() } catch (e: Throwable) { "erro: ${e.message}" }
                sb.append("== ").append(title).append(" ==\n").append(out.take(max)).append("\n\n")
            }
            section("Central", "uptime", 200)
            // v96: quem fecha o app à força ("Force stopping ... from pid N"): as linhas do sistema de TODOS os apps logo
            // antes (em 15/12 um processo de vida curta fechou o Jarvis meio segundo depois de o carro tirar a tela do
            // painel; o mesmo tipo de fechamento de quando o carro desliga). v97: em primeiro (no fim, o retrato cortado
            // em 14.000 letras deixava esta parte de fora)
            section(
                "Antes de fechar o app à força (todas as fontes)",
                // v106 (auditoria SEG-08): só as linhas do sistema que fecha e abre apps e as do próprio Jarvis (antes ia o
                // texto de todos os apps da central)
                "logcat -d -b main,system,events -v time 2>/dev/null | grep -vE '$NOISE' | " +
                    "grep -E 'ActivityManager|ActivityTaskManager|am_|Process|lowmemorykiller|PackageManager|$pkg' | " +
                    "grep -B 45 'Force stopping $pkg' | tail -60",
                6000,
            )
            section("Serviços do app no Android", "dumpsys activity services $pkg 2>&1 | head -150", 7000)
            section("Acessibilidade", "settings get secure enabled_accessibility_services; dumpsys accessibility 2>&1 | grep -v 'Window\\[' | head -30", 2500)
            section("Processo do app", "dumpsys activity processes $pkg 2>&1 | grep -iE 'ProcessRecord|curProcState|lastStateTime' | head -6", 800)
            section("Eventos do app no sistema", "logcat -d -b events -v time 2>/dev/null | grep -iE '$pkg' | tail -40", 4000)
            section(
                "Registro do sistema sobre o app",
                "logcat -d -b main,system,crash -v time 2>/dev/null | grep -iE '$pkg|WhatsAppSender|AccessibilityManager|BYDMgmt' | grep -vE '$NOISE' | tail -70",
                7000,
            )
            sb.toString()
        }
    }

    /**
     * Diagnóstico do carro, SÓ LEITURA: versão da central, pacotes da BYD (assistente de voz, D+),
     * serviços do carro e as classes do carro que o sistema oferece. Não manda comando nenhum ao
     * carro: nada de "service call", nada de intents para o assistente, nenhum método é chamado.
     */
    fun carReport(ctx: Context): String {
        val sb = StringBuilder()
        sb.append(helperReport(ctx))
        sb.append(classesReport())
        sb.append(diPlusReport())
        val shell = try {
            run(ctx, 90) { adb ->
                val out = StringBuilder()
                fun section(title: String, cmd: String, max: Int = 6000) {
                    val o = try { adb.shell(cmd).allOutput.trim() } catch (e: Throwable) { "erro: ${e.message}" }
                    out.append("== ").append(title).append(" ==\n").append(o.take(max)).append("\n\n")
                }
                section(
                    "Central",
                    "getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.model; " +
                        "getprop ro.product.device; getprop ro.board.platform; getprop ro.build.display.id",
                )
                section("Propriedades da BYD", "getprop | grep -iE 'byd|dilink|vehicle|carmodel|cartype|car_type' | head -80")
                section(
                    "Pacotes da BYD e de voz",
                    "pm list packages -f | grep -iE 'byd|voice|speech|dilink|diplus|vandi|vehicle|carsetting|climate|hvac' | head -150",
                )
                section("Serviços do carro", "service list | grep -iE 'auto|byd|vehicle|car|hvac|body' | head -80")
                section(
                    "Assistente de voz da BYD (serviços e ações que ele aceita)",
                    "for p in \$(pm list packages | grep -iE 'autovoice|byd.*voice|voice.*byd|bydvoice' | cut -d: -f2); do " +
                        "echo \"--- \$p\"; dumpsys package \$p | grep -iE 'versionName|Service|Receiver|Action:|exported|permission' | head -150; done",
                    12000,
                )
                section(
                    "Som: volumes e quem está com a vez",
                    "dumpsys audio | grep -iE 'focus|duck|STREAM_|volume|usage|mute|fade' | head -180",
                    12000,
                )
                section(
                    "Som: canais do carro",
                    "dumpsys media.audio_policy | grep -iE 'strategy|usage|stream|volume group|attributes' | head -180",
                    12000,
                )
                // v74: onde a BYD guarda a lista de "Desativar inicialização automática" (para um dia fazer pelo ADB, sem abrir
                // a tela). Só lê: a lista de telas e provedores do app da BYD, o que o serviço de gerência dela mostra sobre
                // início de apps e as configurações do sistema com esse assunto.
                section(
                    "Inicialização automática da BYD (só leitura)",
                    "dumpsys package ${InicioAutomatico.BYD_PKG} | grep -iE 'versionName|Activity|Action:|Category:|exported|Provider|authority|permission|sharedUser|userId=' | head -90; " +
                        "echo '--- gerência da BYD'; dumpsys BYDMgmt 2>&1 | grep -iE '${ctx.packageName}|autostart|auto_start|start|white|black|forbid|allow' | head -40; " +
                        "echo '--- configurações'; for t in global secure system; do settings list \$t 2>/dev/null | " +
                        "grep -iE 'autostart|auto_start|startmanage|start_manage|app_start|bootstart|self_start' | sed \"s/^/\$t: /\"; done | head -30",
                    9000,
                )
                section(
                    "Arquivos do carro",
                    "ls /system/framework 2>/dev/null | grep -iE 'byd|auto|vehicle'; ls -la /storage/emulated/0/energydata 2>/dev/null | head -20",
                )
                out.toString()
            }
        } catch (e: Throwable) {
            "== ADB ==\n${e.message}\n\n"
        }
        sb.append(shell)
        return sb.toString()
    }

    /**
     * Abre o ajudante do carro (se preciso) e mostra o que ele consegue ler, as partes do carro que abriram
     * e os métodos de cada uma. Só leitura: nenhum comando é mandado ao carro.
     */
    private fun helperReport(ctx: Context): String {
        val sb = StringBuilder("== Ajudante do carro ==\n")
        try {
            val read = CarLink.request(ctx, "ler", 25_000)
            sb.append("caminho: ").append(CarLink.route).append('\n')
            sb.append("resumo: ").append(CarState(read).summary()).append('\n')
            sb.append("leitura: ").append(read.toString().take(5000)).append('\n')
            val cat = CarLink.request(ctx, "catalogo", 25_000)
            sb.append("partes do carro:\n").append(cat.optString("texto").take(14000)).append('\n')
        } catch (e: Exception) {
            sb.append("falhou: ").append(e.message).append('\n')
        }
        // v87: o ACC, a assistência e os sensores: nomes, constantes e os valores de agora (só leitura; veja AccLeitor)
        try {
            val acc = CarLink.request(ctx, "acc_catalogo", 25_000)
            sb.append("ACC e sensores:\n").append(acc.optString("texto").take(120_000)).append('\n')
            for (dev in AccLeitor.FULL_DEVICES) {
                val r = CarLink.request(ctx, "acc_tudo $dev", 25_000)
                val v = r.optJSONObject("valores")
                sb.append("valores de ").append(dev)
                if (v == null) {
                    sb.append(": ").append(r.optString("problema").ifBlank { r.optString("erro") }).append('\n')
                } else {
                    sb.append(" (").append(r.optLong("ms_carro")).append(" ms): ")
                        .append(v.keys().asSequence().joinToString(" ") { k -> k.substringAfter('.') + "=" + v.optString(k) }).append('\n')
                }
            }
        } catch (e: Exception) {
            sb.append("ACC: falhou: ").append(e.message).append('\n')
        }
        sb.append("registro do ajudante:\n").append(CarLink.helperLog(ctx).takeLast(3000)).append("\n\n")
        return sb.toString()
    }

    /** As classes android.hardware.bydauto que existem nesta central e os nomes dos métodos (sem chamar nenhum). */
    private fun classesReport(): String {
        val sb = StringBuilder("== Classes do carro no sistema ==\n")
        val listed = try {
            @Suppress("DEPRECATION")
            val dex = dalvik.system.DexFile("/system/framework/framework.jar")
            val all = dex.entries().toList().filter { it.startsWith("android.hardware.bydauto") }
            dex.close()
            all
        } catch (e: Throwable) {
            sb.append("(não consegui listar o framework: ${e.javaClass.simpleName})\n")
            emptyList()
        }
        if (listed.isNotEmpty()) {
            sb.append("${listed.size} classes; as de aparelhos do carro:\n")
            listed.filter { it.endsWith("Device") || it.endsWith("FeatureIds") || it.contains("Manager") }
                .take(120).forEach { sb.append("  ").append(it).append('\n') }
        }
        val probe = (
            listOf(
                "ac.BYDAutoAcDevice", "bodywork.BYDAutoBodyworkDevice", "instrument.BYDAutoInstrumentDevice",
                "doorlock.BYDAutoDoorLockDevice", "panorama.BYDAutoPanoramaDevice", "setting.BYDAutoSettingDevice",
                "statistic.BYDAutoStatisticDevice", "speed.BYDAutoSpeedDevice", "energy.BYDAutoEnergyDevice",
                "engine.BYDAutoEngineDevice", "tyre.BYDAutoTyreDevice", "gearbox.BYDAutoGearboxDevice",
                "light.BYDAutoLightDevice", "charging.BYDAutoChargingDevice", "BYDAutoFeatureIds",
            ).map { "android.hardware.bydauto.$it" } + listed.filter { it.endsWith("Device") }
            ).distinct().take(40)
        for (name in probe) {
            val c = try { Class.forName(name) } catch (e: Throwable) { null }
            if (c == null) { sb.append("- ").append(name.removePrefix("android.hardware.bydauto.")).append(": não existe\n"); continue }
            val methods = try { c.methods.map { it.name }.filter { it.startsWith("get") || it.startsWith("set") || it.startsWith("is") }.distinct().sorted() } catch (e: Throwable) { emptyList() }
            sb.append("- ").append(name.removePrefix("android.hardware.bydauto.")).append(": ${methods.size} métodos get/set: ")
                .append(methods.take(80).joinToString(" ")).append('\n')
        }
        // energia e motor: todas as constantes com o valor (qual número é o modo EV, por exemplo; ler não aciona nada)
        for (dev in listOf("energy.BYDAutoEnergyDevice", "engine.BYDAutoEngineDevice")) {
            try {
                val c = Class.forName("android.hardware.bydauto.$dev")
                val consts = c.fields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
                    .mapNotNull { f -> try { "${f.name}=${f.getInt(null)}" } catch (e: Throwable) { null } }.sorted()
                sb.append(dev.substringBefore('.')).append(": ${consts.size} constantes: ").append(consts.joinToString(" ").take(4000)).append('\n')
            } catch (e: Throwable) { }
        }
        // nomes e valores das funções do carro (constantes; ler não aciona nada)
        try {
            val ids = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds")
            val fields = ids.fields.filter { java.lang.reflect.Modifier.isStatic(it.modifiers) }
            sb.append("BYDAutoFeatureIds: ${fields.size} constantes; algumas: ")
                .append(fields.take(60).joinToString(" ") { "${it.name}=${try { it.get(null) } catch (e: Throwable) { "?" }}" }).append('\n')
        } catch (e: Throwable) { }
        return sb.append('\n').toString()
    }

    /**
     * O D+ (app que outros projetos usam para ler o carro) responde aqui? Só pergunta se a porta está aberta. v85: direto
     * pela porta (o Android bloqueia http sem criptografia no app, e a pergunta nem saía: "UnknownServiceException").
     */
    private fun diPlusReport(): String {
        val sb = StringBuilder("== D+ (porta 8988) ==\n")
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 8988), 3000)
                s.soTimeout = 3000
                s.getOutputStream().write("GET / HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
                s.getOutputStream().flush()
                val first = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1)).readLine()
                sb.append("respondeu: ").append(first?.take(80) ?: "(conexão aberta, sem resposta)").append('\n')
            }
        } catch (e: Exception) {
            sb.append("sem resposta (${e.javaClass.simpleName}: ${e.message})\n")
        }
        return sb.append('\n').toString()
    }
}
