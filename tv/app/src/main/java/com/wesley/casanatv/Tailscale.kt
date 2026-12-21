package com.wesley.casanatv

// Vindo do app "Casa na TV" (com.wesley.casatv, v124/v125 do main), que o Wesley vai apagar: a ponte agora mora no Casa.

import android.content.Context
import android.content.Intent

/**
 * v125 (pedido do Wesley em 20/12): o Tailscale do Fire Stick ligado sozinho. A ponte da câmera só é alcançada de fora pelo
 * Tailscale; num Android TV ele às vezes não volta sozinho depois de reiniciar. O Tailscale aceita um pedido para conectar
 * (a ação com.tailscale.ipn.CONNECT_VPN, no receptor IPNReceiver dele, a mesma que o Tasker usa): o Casa na TV manda quando o
 * Fire Stick liga e sempre que o endereço 100.x some do aparelho.
 */
object Tailscale {
    const val PKG = "com.tailscale.ipn"
    private const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
    private const val CONNECT = "com.tailscale.ipn.CONNECT_VPN"

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Pede para o Tailscale conectar. Falso = não está instalado (ou o pedido não saiu). */
    fun conectar(ctx: Context, porque: String): Boolean {
        val app = ctx.applicationContext
        if (!installed(app)) {
            Estado.evento("o Tailscale não está instalado neste aparelho")
            return false
        }
        return try {
            app.sendBroadcast(Intent(CONNECT).setClassName(PKG, RECEIVER))
            Estado.evento("pedi para o Tailscale conectar ($porque)")
            true
        } catch (e: Exception) {
            Estado.evento("não consegui pedir ao Tailscale para conectar: ${e.message}")
            false
        }
    }

    /** Liga se o endereço do Tailscale não estiver no aparelho. */
    fun garantir(ctx: Context, porque: String) {
        if (Rede.tailscaleIp(ctx) == null) conectar(ctx, porque)
    }
}
