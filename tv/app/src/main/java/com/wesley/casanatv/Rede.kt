package com.wesley.casanatv

// Vindo do app "Casa na TV" (com.wesley.casatv, v124/v125 do main), que o Wesley vai apagar: a ponte agora mora no Casa.

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** v124: o endereço do Fire Stick no Tailscale (o que vai no app do carro) e o teste da câmera. */
object Rede {
    /** O endereço 100.x deste aparelho no Tailscale; null = o Tailscale não está ligado aqui. */
    fun tailscaleIp(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val fromLinks = try {
            cm?.allNetworks.orEmpty().mapNotNull { cm?.getLinkProperties(it) }.flatMap { it.linkAddresses }.map { it.address }
        } catch (e: Exception) {
            emptyList()
        }
        fromLinks.firstOrNull { isTailscale(it) }?.let { return it.hostAddress }
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }
                .firstOrNull { isTailscale(it) }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }

    private fun isTailscale(a: InetAddress): Boolean {
        if (a !is Inet4Address) return false
        val b = a.address
        return (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xff) in 64..127
    }

    /** A câmera responde? (só abre e fecha a conexão) Volta o motivo quando não. */
    fun testar(host: String, port: Int, timeoutMs: Int = 3_000): String? = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}
