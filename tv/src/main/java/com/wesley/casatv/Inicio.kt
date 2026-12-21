package com.wesley.casatv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** v124: liga a ponte quando o Fire Stick liga e depois de cada atualização do app. */
class Inicio : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Estado.evento("ligando a ponte (${if (intent.action == Intent.ACTION_BOOT_COMPLETED) "o aparelho ligou" else "app atualizado"})")
                PonteService.start(context)
                // v125: o Tailscale também (num Android TV ele às vezes não volta sozinho depois de reiniciar)
                Tailscale.garantir(context, if (intent.action == Intent.ACTION_BOOT_COMPLETED) "o aparelho ligou" else "app atualizado")
            }
        }
    }
}
