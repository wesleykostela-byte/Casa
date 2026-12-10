package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import java.util.Locale

/** Onde o carro está (último ponto conhecido pelo GPS da central), para pedidos "perto de mim". */
object CarLocation {
    data class Here(val lat: Double, val lon: Double, val city: String?, val region: String?, val street: String?)

    @Volatile private var cached: Here? = null
    @Volatile private var cachedAt = 0L

    @SuppressLint("MissingPermission")
    fun get(ctx: Context): Here? {
        if (System.currentTimeMillis() - cachedAt < 60_000) cached?.let { return it }
        val fine = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (provider in try { lm.getProviders(true) } catch (e: Exception) { emptyList<String>() }) {
            val l = try { lm.getLastKnownLocation(provider) } catch (e: Exception) { null } ?: continue
            if (best == null || l.time > best!!.time) best = l
        }
        val l = best ?: return null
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
        return here
    }
}
