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

            // microfone e localização (para "restaurante perto de mim")
            val r4 = adb.shell("pm grant $pkg android.permission.RECORD_AUDIO 2>&1; pm grant $pkg android.permission.ACCESS_FINE_LOCATION 2>&1; pm grant $pkg android.permission.ACCESS_COARSE_LOCATION 2>&1")
            log.append("Microfone e localização: ").append(r4.allOutput.trim().ifBlank { "ok" }).append('\n')

            // deixa o app vir para a frente quando é chamado pelo volante ou volta do WhatsApp
            val r3 = adb.shell("appops set $pkg SYSTEM_ALERT_WINDOW allow 2>&1")
            log.append("Abrir por cima: ").append(r3.allOutput.trim().ifBlank { "ok" }).append('\n')

            log.toString().trim()
        }
    }
}
