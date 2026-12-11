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

/** Acesso ao ADB da própria central (porta 5555), para o que a tela de ajustes da BYD bloqueia. */
object LocalAdb {

    fun isOpen(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 1500) }
        true
    } catch (e: Exception) {
        false
    }

    /** Conecta, roda o bloco e desconecta. Lança exceção com mensagem em português se não der. */
    fun <T> run(ctx: Context, timeoutSeconds: Long, block: (Dadb) -> T): T {
        if (!isOpen()) throw IllegalStateException("O ADB da central está desligado (porta 5555 fechada).")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val work = executor.submit(Callable {
                val priv = File(ctx.filesDir, "adbkey")
                val pub = File(ctx.filesDir, "adbkey.pub")
                if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
                Dadb.create("127.0.0.1", 5555, AdbKeyPair.read(priv, pub)).use { block(it) }
            })
            return work.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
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
            val others = current.split(':').map { it.trim() }
                .filter { it.isNotEmpty() && it != "null" && !it.equals(sender, ignoreCase = true) }
            // Desliga e liga de novo o nosso serviço: é assim que o sistema passa a valer
            // as capacidades novas dele (ler teclas do volante, ver outros apps).
            if (current.contains(sender, ignoreCase = true)) {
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
        return run(ctx, 30) { adb ->
            val current = adb.shell("settings get secure enabled_accessibility_services").output.trim()
            val others = current.split(':').map { it.trim() }
                .filter { it.isNotEmpty() && it != "null" && !it.startsWith("$pkg/") }
            val value = (others + sender).joinToString(":")
            val steps = mutableListOf(
                "sleep 2",
                "am force-stop $pkg",
                "sleep 2",
                "settings put secure enabled_accessibility_services \"$value\"",
                "settings put secure accessibility_enabled 1",
                "sleep 3",
                "cmd notification allow_listener $listener",
                "am broadcast --include-stopped-packages -a $pkg.RELIGAR -n $pkg/.BootReceiver",
            )
            if (reopenScreen) steps.add("am start -n $pkg/.MainActivity")
            val r = adb.shell("nohup sh -c '" + steps.joinToString("; ") + "' </dev/null >/dev/null 2>&1 &")
            r.allOutput.trim().ifBlank { "o Jarvis vai fechar e voltar em uns 10 segundos" }
        }
    }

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
            section(
                "Registro do sistema",
                "logcat -d -b main,system,crash -v time 2>/dev/null | grep -iE '$pkg|AccessibilityManager|AccessibilityService|force.?stop|forceStop' | tail -160",
                9000,
            )
            sb.toString()
        }
    }
}
