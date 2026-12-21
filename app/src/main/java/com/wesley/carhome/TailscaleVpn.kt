package com.wesley.carhome

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * v125 (pedido do Wesley em 20/12: "tem que colocar o Tailscale pra iniciar sozinho também"): a câmera da garagem fora de casa
 * chega pela VPN de casa, o Tailscale; sem ele ligado, nem a ponte do Fire Stick responde. O Tailscale aceita um pedido para
 * conectar (a ação com.tailscale.ipn.CONNECT_VPN, no receptor IPNReceiver dele, a mesma que o Tasker usa). O app manda esse
 * pedido quando a central liga, quando o app abre e antes de abrir a câmera, só se o Tailscale estiver instalado, a opção
 * estiver ligada em Configurações e a VPN ainda não estiver de pé.
 */
object TailscaleVpn {
    const val PKG = "com.tailscale.ipn"
    const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
    const val CONNECT = "com.tailscale.ipn.CONNECT_VPN"
    private const val TAG = "tailscale"
    /** Uma segunda conferência depois do pedido (na partida, a rede da central às vezes ainda não está de pé). */
    private const val RECHECK_MS = 45_000L

    private val main = Handler(Looper.getMainLooper())

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Há uma VPN de pé no aparelho (o Tailscale é a única desta central)? */
    @Suppress("DEPRECATION")
    fun vpnOn(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (e: Exception) {
        false
    }

    /** O pedido para conectar, direto para o receptor do Tailscale. */
    internal fun connectIntent(): Intent = Intent(CONNECT).setClassName(PKG, RECEIVER)

    /** Manda o pedido (sem olhar se a VPN já está de pé). Falso = não mandou (opção desligada ou Tailscale não instalado). */
    fun ask(ctx: Context, why: String): Boolean {
        val app = ctx.applicationContext
        if (!Config(app).tailscaleAuto || !installed(app)) return false
        return try {
            app.sendBroadcast(connectIntent())
            Registro.i(TAG, "pedi para o Tailscale conectar ($why)")
            true
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui pedir ao Tailscale para conectar: ${e.message}")
            false
        }
    }

    /** Liga o Tailscale se a VPN não estiver de pé, e confere de novo depois de [RECHECK_MS]. */
    fun ensure(ctx: Context, why: String) {
        val app = ctx.applicationContext
        if (vpnOn(app)) return
        if (!ask(app, why)) return
        main.postDelayed({
            if (!vpnOn(app)) ask(app, "$why; ainda sem a VPN depois de ${RECHECK_MS / 1000} s")
        }, RECHECK_MS)
    }

    /**
     * Para a câmera: liga o Tailscale (se preciso) e espera a VPN ficar de pé, até [maxMs]. Verdadeiro = a VPN está de pé.
     * Espera parado: só fora da linha principal.
     */
    fun ensureAndWait(ctx: Context, maxMs: Long, why: String): Boolean {
        val app = ctx.applicationContext
        if (vpnOn(app)) return true
        if (!ask(app, why)) return false
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < maxMs) {
            try {
                Thread.sleep(250L)
            } catch (e: InterruptedException) {
                return vpnOn(app)
            }
            if (vpnOn(app)) {
                Registro.i(TAG, "a VPN ficou de pé em ${SystemClock.elapsedRealtime() - start} ms")
                return true
            }
        }
        Registro.w(TAG, "a VPN não ficou de pé em ${maxMs / 1000} s")
        return false
    }
}
