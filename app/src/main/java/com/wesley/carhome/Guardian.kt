package com.wesley.carhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Quando o carro liga (ou o app abre), confere se o serviço do volante e do portão está
 * rodando. A central da BYD costuma desligá-lo ao reiniciar; se estiver parado, religa
 * pelo ADB da própria central, sem você precisar entrar em Configurações.
 */
object Guardian {
    fun check(ctx: Context, reason: String, delayMs: Long = 0) {
        KeepAlive.start(ctx, reason)
    }
}

/** Recebe o aviso de que a central terminou de ligar. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val reason = when (intent?.action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> "app atualizado"
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> "relógio ajustado"
            else -> "carro ligado"
        }
        KeepAlive.start(context, reason)
    }
}
