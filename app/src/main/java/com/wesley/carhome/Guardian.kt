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
            if (reason != "relógio ajustado") {
                // v74: na partida, se o volante já estava pronto (destravado com o carro desligado), fica anotado
                val ready = reason == "carro ligado" && WhatsAppSender.isRunning()
                KeepAlive.log(context, "aviso do sistema: $reason" + if (ready) " (volante já pronto)" else "")
            }
            // viagem nova: o volante pode ser destravado de novo (a central não reinicia entre viagens)
            if (reason == "carro ligado") KeepAlive.newTrip(context)
            KeepAlive.start(context, reason)
            // uma posição já na partida (v74): o app pode não fechar mais na partida, e em viagem a posição só entra
            // nas contas a cada hora
            if (reason == "carro ligado") CarLocation.onCarStart(context)
            // a voz carrega uns 20 s depois de o carro ligar ou de o volante destravar (v73): na partida de 13/12 ela só
            // carregou quando a janelinha foi chamada e levou 9 s. Se o Jarvis fechar para destravar antes disso, nada
            // se perde: o aviso de "destravado" da nova abertura agenda de novo.
            if (reason == "carro ligado" || reason == "destravado") LocalTts.warmUpLater(context, 20_000L)
            // a BYD liga de novo a inicialização automática do Jarvis a cada atualização (v74): o Jarvis desliga sozinho
            if (reason == "app atualizado") InicioAutomatico.afterUpdate(context)
            // e, se ficou pendente (carro andando na hora), tenta de novo uns 40 s depois da partida, parado
            if (reason == "carro ligado") InicioAutomatico.afterCarStart(context)
        } catch (e: Throwable) { }
    }
}
