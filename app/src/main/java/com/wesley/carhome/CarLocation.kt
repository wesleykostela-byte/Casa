package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Onde o carro está AGORA. Pede uma posição nova ao GPS da central (até ~6 s) e, se não vier,
 * usa a última conhecida, desde que recente. Guarda em Config.lastLocation o que aconteceu.
 */
object CarLocation {
    data class Here(val lat: Double, val lon: Double, val city: String?, val region: String?, val street: String?)

    @Volatile private var cached: Here? = null
    @Volatile private var cachedAt = 0L
    private val exec = Executors.newSingleThreadExecutor()

    @SuppressLint("MissingPermission")
    fun get(ctx: Context): Here? {
        val cfg = Config(ctx)
        if (System.currentTimeMillis() - cachedAt < 20_000) cached?.let { return it }
        val fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            cfg.lastLocation = "sem permissão de localização (toque em Liberar pelo ADB)"
            return null
        }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }
        if (providers.isEmpty()) {
            cfg.lastLocation = "a central não tem nenhum provedor de localização ligado"
            return null
        }

        // 1) posição nova
        var fresh: Location? = null
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.FUSED_PROVIDER)
            .filter { it in providers }) {
            fresh = current(lm, provider, 6000)
            if (fresh != null) break
        }
        // 2) última conhecida, se tiver até 10 minutos
        var source = "agora"
        var best = fresh
        if (best == null) {
            for (provider in providers) {
                val l = try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null } ?: continue
                if (best == null || l.time > best.time) best = l
            }
            val age = best?.let { (System.currentTimeMillis() - it.time) / 60000 }
            if (best == null || (age != null && age > 10)) {
                cfg.lastLocation = "GPS sem posição (provedores: ${providers.joinToString()}; última de ${age ?: "-"} min atrás)"
                return null
            }
            source = "de $age min atrás"
        }
        val l = best!!
        var city: String? = null
        var region: String? = null
        var street: String? = null
        try {
            @Suppress("DEPRECATION")
            val a = Geocoder(ctx, Locale("pt", "BR")).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()
            if (a != null) {
                city = a.subAdminArea ?: a.locality
                region = a.adminArea
                street = listOfNotNull(a.thoroughfare, a.subLocality).joinToString(", ").ifBlank { null }
            }
        } catch (e: Exception) { }
        val here = Here(l.latitude, l.longitude, city, region, street)
        cached = here
        cachedAt = System.currentTimeMillis()
        val time = java.text.SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")).format(java.util.Date())
        cfg.lastLocation = "$time: " + "%.5f, %.5f".format(Locale.US, l.latitude, l.longitude) +
            " ($source, ${l.provider})" + (city?.let { " em $it" } ?: " (sem nome da cidade)")
        return here
    }

    @SuppressLint("MissingPermission")
    private fun current(lm: LocationManager, provider: String, timeoutMs: Long): Location? {
        val latch = CountDownLatch(1)
        var result: Location? = null
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(provider, null, exec) { loc -> result = loc; latch.countDown() }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) { result = location; latch.countDown() }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                    override fun onProviderEnabled(p: String) {}
                    override fun onProviderDisabled(p: String) { latch.countDown() }
                }
                Handler(Looper.getMainLooper()).post {
                    try {
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    } catch (e: Exception) { latch.countDown() }
                }
                if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    Handler(Looper.getMainLooper()).post { try { lm.removeUpdates(listener) } catch (e: Exception) { } }
                }
                return result
            }
        } catch (e: Exception) {
            return null
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }
}
