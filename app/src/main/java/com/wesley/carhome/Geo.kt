package com.wesley.carhome

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class Place(val lat: Double, val lon: Double, val name: String)

/**
 * Descobre as coordenadas de um endereço ou lugar com nome, usando o Nominatim
 * (OpenStreetMap, gratuito). Com as coordenadas, o Waze começa a navegar sem
 * pedir toque na tela. Se não achar, devolve null e o app cai na busca normal.
 */
object Geo {
    private val http = OkHttpClient.Builder().callTimeout(7, TimeUnit.SECONDS).build()

    fun lookup(query: String): Place? {
        return try {
            val url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=br" +
                "&accept-language=pt-BR&q=" + URLEncoder.encode(query, "UTF-8")
            val req = Request.Builder().url(url)
                .header("User-Agent", "CasaNoCarro/1.0 (app pessoal de carro)")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONArray(resp.body?.string().orEmpty())
                if (arr.length() == 0) return null
                val o = arr.getJSONObject(0)
                val name = o.optString("display_name").split(",").map { it.trim() }
                    .filter { it.isNotEmpty() }.take(3).joinToString(", ")
                Place(o.getString("lat").toDouble(), o.getString("lon").toDouble(), name.ifBlank { query })
            }
        } catch (e: Exception) {
            null
        }
    }
}
