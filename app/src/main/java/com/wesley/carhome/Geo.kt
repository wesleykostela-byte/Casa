package com.wesley.carhome

import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.Locale

data class Place(val lat: Double, val lon: Double, val name: String)

/**
 * Descobre as coordenadas de um endereço ou lugar com nome, usando o Nominatim
 * (OpenStreetMap, gratuito). Com as coordenadas, o Waze começa a navegar sem
 * pedir toque na tela. Se não achar, devolve null e o app cai na busca normal.
 */
object Geo {
    private val http = Net.client(7)

    /**
     * `near`: onde o carro está, para preferir resultados por perto (ex.: "Shopping Pátio" da sua
     * cidade, e não o de outro estado). Sem ela, busca no Brasil todo.
     */
    fun lookup(query: String, near: CarLocation.Here? = null): Place? {
        return try {
            var url = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=br" +
                "&accept-language=pt-BR&q=" + URLEncoder.encode(query, "UTF-8")
            if (near != null) {
                // caixa de ~1 grau (uns 110 km) em volta do carro: só dá preferência, não limita
                url += "&viewbox=" + String.format(
                    Locale.US, "%.4f,%.4f,%.4f,%.4f",
                    near.lon - 0.5, near.lat + 0.5, near.lon + 0.5, near.lat - 0.5,
                )
            }
            val req = Request.Builder().url(url)
                .header("User-Agent", "JarvisCarro/1.0 (app pessoal de carro)")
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
