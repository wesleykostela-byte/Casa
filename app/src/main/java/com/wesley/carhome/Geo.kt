package com.wesley.carhome

import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

data class Place(val lat: Double, val lon: Double, val name: String)

/**
 * Descobre as coordenadas de um endereço ou lugar com nome, usando o Nominatim
 * (OpenStreetMap, gratuito). Com as coordenadas, o Waze começa a navegar sem
 * pedir toque na tela. Se não achar, devolve null e o app cai na busca normal.
 */
object Geo {
    private val http = Net.client(7)
    private const val UA = "JarvisCarro/1.0 (app pessoal de carro)"

    /** Um resultado do Nominatim (o que a escolha precisa). */
    internal class Cand(
        val lat: Double,
        val lon: Double,
        val display: String,
        val name: String,
        val category: String,
        val type: String,
        val addressType: String,
    )

    /**
     * `near`: onde o carro está, para preferir resultados por perto (ex.: "Shopping Pátio" da sua
     * cidade, e não o de outro estado). Sem ela, busca no Brasil todo.
     *
     * v85: pede até 5 resultados e, quando o pedido é uma cidade ("Cáceres, MT", "Porto Velho"), prefere a cidade: em
     * 13/12, perto de Cuiabá, "Cáceres, MT" virou a "Rua Cáceres" do bairro (só vinha o primeiro resultado, puxado para
     * perto do carro). Com o estado dito, a busca não é puxada para perto do carro.
     */
    fun lookup(query: String, near: CarLocation.Here? = null): Place? {
        return try {
            pick(ask(query, near) ?: return null, query)?.let { place(it, query) }
        } catch (e: Exception) {
            null
        }
    }

    /** v130: os lugares achados, para escolher na tela (o primeiro é o que [lookup] usaria); null = sem resposta. */
    fun search(query: String, near: CarLocation.Here? = null): List<Place>? = try {
        ask(query, near)?.let { all ->
            val first = pick(all, query)
            (listOfNotNull(first) + all.filter { it !== first }).map { place(it, query) }
                .distinctBy { "%.3f %.3f".format(Locale.US, it.lat, it.lon) }
        }
    } catch (e: Exception) {
        null
    }

    private fun place(c: Cand, query: String): Place {
        val name = c.display.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString(", ")
        return Place(c.lat, c.lon, name.ifBlank { query })
    }

    /** Os resultados do Nominatim; null = ele não respondeu. */
    private fun ask(query: String, near: CarLocation.Here?): List<Cand>? {
        val state = hasState(query)
        var url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=5&countrycodes=br" +
            "&accept-language=pt-BR&q=" + URLEncoder.encode(query, "UTF-8")
        if (near != null && !state) {
            // caixa de ~1 grau (uns 110 km) em volta do carro: só dá preferência, não limita
            url += "&viewbox=" + String.format(
                Locale.US, "%.4f,%.4f,%.4f,%.4f",
                near.lon - 0.5, near.lat + 0.5, near.lon + 0.5, near.lat - 0.5,
            )
        }
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        return http.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) parseSearch(resp.body?.string().orEmpty()) else null
        }
    }

    /** Os resultados da busca (formato jsonv2); os que não dão para ler ficam de fora. */
    internal fun parseSearch(json: String): List<Cand> {
        val arr = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
        val out = mutableListOf<Cand>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lat = o.optString("lat").toDoubleOrNull() ?: continue
            val lon = o.optString("lon").toDoubleOrNull() ?: continue
            out += Cand(
                lat, lon, o.optString("display_name"), o.optString("name"),
                // o formato json antigo chama a categoria de "class"
                o.optString("category").ifBlank { o.optString("class") }, o.optString("type"), o.optString("addresstype"),
            )
        }
        return out
    }

    private val CITY_TYPES = setOf("city", "town", "village", "municipality", "hamlet", "administrative")

    /** Um resultado que é uma cidade (ou o município). */
    internal fun isCity(c: Cand): Boolean =
        c.addressType in CITY_TYPES || c.type in setOf("city", "town", "village", "municipality") ||
            (c.category == "boundary" && c.type == "administrative") || (c.category == "place" && c.type in CITY_TYPES)

    /**
     * v85: qual resultado usar. Se o pedido é uma cidade ("Cidade, UF", ou só o nome de uma cidade) e algum resultado é
     * uma cidade com esse nome, fica com ela; com o estado dito, qualquer cidade da lista serve antes de uma rua. Fora
     * isso, o primeiro (o mais relevante para o Nominatim).
     */
    internal fun pick(results: List<Cand>, query: String): Cand? {
        if (results.isEmpty()) return null
        if (looksLikeCity(query)) {
            val wanted = parts(query).first()
            results.firstOrNull { isCity(it) && norm(it.name.ifBlank { it.display.substringBefore(',') }) == wanted }?.let { return it }
            if (hasState(query)) results.firstOrNull { isCity(it) }?.let { return it }
        }
        return results.first()
    }

    private val UF = setOf(
        "ac", "al", "ap", "am", "ba", "ce", "df", "es", "go", "ma", "mt", "ms", "mg", "pa", "pb", "pr", "pe", "pi", "rj",
        "rn", "rs", "ro", "rr", "sc", "sp", "se", "to",
    )
    private val STATES = setOf(
        "acre", "alagoas", "amapa", "amazonas", "bahia", "ceara", "distrito federal", "espirito santo", "goias", "maranhao",
        "mato grosso", "mato grosso do sul", "minas gerais", "para", "paraiba", "parana", "pernambuco", "piaui",
        "rio de janeiro", "rio grande do norte", "rio grande do sul", "rondonia", "roraima", "santa catarina", "sao paulo",
        "sergipe", "tocantins",
    )

    /** Palavras de endereço ou de lugar: com elas, o pedido não é uma cidade. */
    private val NOT_CITY = Regex(
        "\\b(rua|r|avenida|av|travessa|tv|alameda|al|rodovia|estrada|br|praca|largo|quadra|qd|lote|lt|bairro|setor|" +
            "shopping|posto|mercado|supermercado|farmacia|hospital|escola|restaurante|padaria|hotel|igreja|aeroporto|" +
            "rodoviaria|parque|condominio|loja|centro comercial|universidade|faculdade|banco|clinica|academia)\\b",
    )

    /** As partes do pedido: separadas por vírgula ou por " - " (o hífen dentro do nome, como em Guajará-Mirim, fica). */
    private fun parts(query: String): List<String> =
        query.split(Regex("\\s*,\\s*|\\s+-\\s+")).map { norm(it) }.filter { it.isNotEmpty() }

    /** O pedido diz o estado no fim ("..., MT", "... - Mato Grosso")? */
    internal fun hasState(query: String): Boolean {
        val p = parts(query)
        if (p.size < 2) return false
        val last = p.last().removePrefix("estado de ").removePrefix("estado do ").trim()
        return last in UF || last in STATES
    }

    /** O pedido parece uma cidade: "Cidade, UF" ou só um nome, sem número e sem palavra de endereço ou de lugar. */
    internal fun looksLikeCity(query: String): Boolean {
        val p = parts(query)
        if (p.isEmpty() || query.any { it.isDigit() }) return false
        val head = p.first()
        if (NOT_CITY.containsMatchIn(head)) return false
        if (p.size >= 2 && !hasState(query)) return false
        return head.split(' ').size <= 5
    }

    /** Sem acento, minúsculo e com um espaço entre as palavras (para comparar nomes). */
    internal fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase(Locale.ROOT)
            .replace(Regex("[.]"), " ").replace(Regex("\\s+"), " ").trim()

    /** A cidade e o estado de uma posição (v85). */
    data class Area(val city: String, val region: String?)

    /**
     * v85: a cidade de uma posição pelo Nominatim, para quando o Android não dá o nome (nesta central nunca dá). Vai só a
     * posição arredondada a uns 100 m (3 casas) e só volta a cidade e o estado; nada disso vai para o registro. Quem
     * chama limita a frequência (a regra de uso do Nominatim é no máximo um pedido por segundo).
     */
    fun reverse(lat: Double, lon: Double): Area? {
        return try {
            val url = String.format(
                Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=10&accept-language=pt-BR&lat=%.3f&lon=%.3f",
                lat, lon,
            )
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseReverse(resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            null
        }
    }

    /** A cidade e o estado da resposta do reverse (separada para os testes); null = sem cidade. */
    internal fun parseReverse(json: String): Area? {
        val o = try { JSONObject(json) } catch (e: Exception) { return null }
        val a = o.optJSONObject("address") ?: return null
        val city = listOf("city", "town", "village", "municipality", "city_district")
            .map { a.optString(it) }.firstOrNull { it.isNotBlank() } ?: return null
        return Area(city, a.optString("state").ifBlank { null })
    }
}
