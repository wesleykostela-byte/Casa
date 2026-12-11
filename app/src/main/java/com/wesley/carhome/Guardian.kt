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

/** Recebe o aviso de que a central terminou de ligar (e o de app atualizado). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            // Antes de a central "desbloquear" o armazenamento, o app não consegue nem ler as
            // configurações; o aviso de carro ligado chega de novo logo depois.
            val um = context.getSystemService(Context.USER_SERVICE) as android.os.UserManager
            if (!um.isUserUnlocked) return
            val action = intent?.action.orEmpty()
            val reason = when {
                action == Intent.ACTION_MY_PACKAGE_REPLACED -> "app atualizado"
                action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED -> "relógio ajustado"
                action.endsWith(".RELIGAR") -> "destravado"
                else -> "carro ligado"
            }
            if (reason != "relógio ajustado") KeepAlive.log(context, "aviso do sistema: $reason")
            KeepAlive.start(context, reason)
        } catch (e: Throwable) { }
    }
}
