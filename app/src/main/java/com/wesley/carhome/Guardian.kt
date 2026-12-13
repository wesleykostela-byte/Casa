package com.wesley.carhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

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
            // viagem nova: o volante pode ser destravado de novo (a central não reinicia entre viagens)
            if (reason == "carro ligado") KeepAlive.newTrip(context)
            KeepAlive.start(context, reason)
            // a voz carrega uns 20 s depois de o carro ligar ou de o volante destravar (v73): na partida de 13/12 ela só
            // carregou quando a janelinha foi chamada e levou 9 s. Se o Jarvis fechar para destravar antes disso, nada
            // se perde: o aviso de "destravado" da nova abertura agenda de novo.
            if (reason == "carro ligado" || reason == "destravado") LocalTts.warmUpLater(context, 20_000L)
        } catch (e: Throwable) { }
    }
}
