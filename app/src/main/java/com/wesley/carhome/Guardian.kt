package com.wesley.carhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executors

/**
 * Quando o carro liga (ou o app abre), confere se o serviço do volante e do portão está
 * rodando. A central da BYD costuma desligá-lo ao reiniciar; se estiver parado, religa
 * pelo ADB da própria central, sem você precisar entrar em Configurações.
 */
object Guardian {
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var running = false

    fun check(ctx: Context, reason: String, delayMs: Long = 0) {
        val app = ctx.applicationContext
        if (running) return
        running = true
        exec.execute {
            try {
                if (delayMs > 0) Thread.sleep(delayMs)
                val cfg = Config(app)
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
                // dá um tempo para o sistema subir o serviço sozinho
                for (i in 0 until 6) {
                    if (WhatsAppSender.isRunning()) {
                        cfg.lastGuard = "$time ($reason): serviço do volante rodando"
                        return@execute
                    }
                    Thread.sleep(1000)
                }
                cfg.lastGuard = "$time ($reason): serviço parado; religando pelo ADB..."
                val out = try { LocalAdb.grantJarvisAccess(app) } catch (e: Throwable) { "falhou: ${e.message}" }
                Thread.sleep(2500)
                cfg.lastGuard = "$time ($reason): religado pelo ADB -> " +
                    (if (WhatsAppSender.isRunning()) "rodando" else "ainda parado (${out.take(120)})")
            } catch (e: Throwable) {
                Config(app).lastGuard = "erro ao conferir o serviço: ${e.message}"
            } finally {
                running = false
            }
        }
    }
}

/** Recebe o aviso de que a central terminou de ligar. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Guardian.check(context, "carro ligado", delayMs = 20_000)
    }
}
