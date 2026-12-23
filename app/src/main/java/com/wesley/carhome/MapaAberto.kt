package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos

/**
 * v130: as ruas em volta da rota, do mapa aberto (OpenStreetMap), em pedaços do OpenFreeMap: grátis e sem chave. Com uma
 * rota aberta no Jarvis, o mapa do TomTom ([MapaRuas]) fica de fora: os termos dele não deixam usar o mapa para guiar.
 *
 * Os pedaços do caminho (600 m para cada lado) são baixados quando a rota começa e ficam guardados no aparelho: sem sinal
 * no meio da viagem, o desenho continua. Sem nenhum (sem internet desde o começo), vale o mapa de velocidades que já está
 * no carro ([MapaLimites]), com as ruas principais.
 *
 * As regras do OpenFreeMap: no máximo 3.000 pedaços e 50 MB de uma vez e 4 pedidos juntos, o app identificado, e o crédito
 * na tela ("OpenFreeMap © OpenMapTiles", dados do OpenStreetMap).
 */
internal object MapaAberto {
    private const val TAG = "rota"
    private const val TILEJSON = "https://tiles.openfreemap.org/planet"
    private const val UA = "JarvisCarro/1.0 (app pessoal de carro)"

    /** O maior zoom do OpenFreeMap: uns 2,4 km de lado. */
    const val ZOOM = 14
    const val CREDITO = "mapa: OpenFreeMap © OpenMapTiles, OpenStreetMap"

    /** O que é baixado para cada lado do caminho, e quantos km dele de cada vez (o resto vem com a viagem). */
    private const val FOLGA_M = 600.0
    internal const val TRECHO_M = 200_000.0

    private const val MAX_MEMORIA = 16
    private const val MAX_DISCO = 40L * 1024 * 1024
    private const val VALE_MS = 60L * 24 * 60 * 60_000L
    private const val MODELO_VALE_MS = 7L * 24 * 60 * 60_000L
    private const val FALHOU_MS = 30_000L

    /** As vias de um pedaço e, separadas, as linhas com nome (o mapa aberto guarda os nomes em outra camada). */
    class Pedaco(val vias: List<MapaRuas.Via>, val nomes: List<MapaRuas.Via>)

    private val CAMADAS = setOf("transportation", "transportation_name")

    // ---------- as contas (sem Android) ----------

    /** A classe da via para o desenho (0 a maior), como em [MapaRuas.classeDe]; null = fica de fora. */
    fun classeDe(classe: String?, alca: Boolean): Int? = when (classe) {
        // as alças e os acessos são estreitos, mesmo os de rodovia
        "motorway", "trunk" -> if (alca) 3 else 0
        "primary" -> if (alca) 3 else 1
        "secondary" -> if (alca) 3 else 2
        "tertiary" -> 3
        "minor" -> 4
        else -> null
    }

    /** Lê um pedaço do OpenFreeMap (o esquema do OpenMapTiles). */
    fun ler(bytes: ByteArray, z: Int, x: Int, y: Int): Pedaco {
        val vias = ArrayList<MapaRuas.Via>()
        val nomes = ArrayList<MapaRuas.Via>()
        for (c in MapaRuas.lerMvt(bytes, CAMADAS)) {
            for (f in c.feicoes) {
                if (f.tipo != 2) continue
                val classe = classeDe(f.tags["class"] as? String, (f.tags["ramp"] as? Number)?.toInt() == 1) ?: continue
                val mao = (f.tags["oneway"] as? Number)?.toInt() ?: 0
                if (c.nome == "transportation") {
                    for (l in f.linhas) vias += MapaRuas.Via(MapaRuas.mercDe(l, z, x, y, c.extent), classe, null, mao)
                } else {
                    val nome = listOf("name", "name:latin", "ref").firstNotNullOfOrNull { k -> (f.tags[k] as? String)?.takeIf { it.isNotBlank() } } ?: continue
                    for (l in f.linhas) nomes += MapaRuas.Via(MapaRuas.mercDe(l, z, x, y, c.extent), classe, nome, mao)
                }
            }
        }
        return Pedaco(vias, nomes)
    }

    /** Os pedaços que o caminho atravessa entre [de] e [ate] metros (com a folga dos lados), na ordem da viagem. */
    fun doCaminho(rota: Rota, de: Double = 0.0, ate: Double = Double.MAX_VALUE): List<Long> {
        val out = LinkedHashSet<Long>()
        val p = DoubleArray(2)
        var m = de.coerceIn(0.0, rota.totalM)
        val fim = minOf(ate, rota.totalM)
        while (true) {
            rota.ponto(m, p)
            val f = FOLGA_M / cos(Math.toRadians(p[0]))
            val mx = MapaRuas.mercX(p[1])
            val my = MapaRuas.mercY(p[0])
            // o do carro primeiro, depois os vizinhos que a folga alcança
            out += MapaRuas.chave(ZOOM, MapaRuas.pedacoX(mx, ZOOM), MapaRuas.pedacoY(my, ZOOM))
            for (dx in LADOS) for (dy in LADOS) out += MapaRuas.chave(ZOOM, MapaRuas.pedacoX(mx + dx * f, ZOOM), MapaRuas.pedacoY(my + dy * f, ZOOM))
            if (m >= fim) break
            m = minOf(m + 250.0, fim)
        }
        return out.toList()
    }

    private val LADOS = intArrayOf(-1, 1)

    // ---------- os pedaços guardados ----------

    /** Os lidos por último (só a linha da rota mexe aqui). */
    private val memoria = object : LinkedHashMap<Long, Pedaco>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pedaco>): Boolean = size > MAX_MEMORIA
    }
    private val exec = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ruas-abertas").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val pedidos = ConcurrentHashMap.newKeySet<Long>()
    private val falhou = ConcurrentHashMap<Long, Long>()
    /** Cada rota nova cancela os downloads da anterior. */
    private val vez = AtomicInteger(0)
    @Volatile private var modelo: String? = null
    /** Nos testes, nada de internet. */
    @Volatile internal var baixar = android.os.Build.FINGERPRINT != "robolectric"

    private fun pasta(ctx: Context) = File(ctx.cacheDir, "ruas-abertas")

    private fun arquivo(ctx: Context, k: Long): File {
        val (z, x, y) = MapaRuas.partes(k)
        return File(pasta(ctx), "${z}_${x}_$y.pbf")
    }

    private fun guardado(ctx: Context, k: Long): Boolean {
        val f = arquivo(ctx, k)
        return f.length() > 0L && System.currentTimeMillis() - f.lastModified() < VALE_MS
    }

    /**
     * Os pedaços da vista de [lat], [lon] olhando para [rumo] que já estão no aparelho; os que faltam são pedidos em segundo
     * plano. [escala] = o quanto a câmera está afastada. Roda na linha da rota.
     */
    fun perto(ctx: Context, lat: Double, lon: Double, rumo: Double, escala: Double): List<Pedaco> {
        val out = ArrayList<Pedaco>(6)
        for (k in daVista(lat, lon, rumo, escala)) {
            val p = memoria[k] ?: doDisco(ctx, k)
            if (p != null) out += p else pede(ctx, k)
        }
        return out
    }

    fun daVista(lat: Double, lon: Double, rumo: Double, escala: Double): List<Long> = MapaRuas.pedacosDaVista(
        lat, lon, rumo, MapaRuas.LADO_M * escala, ZOOM, MapaRuas.FRENTE_M * escala, MapaRuas.ATRAS_M * escala,
    )

    private fun doDisco(ctx: Context, k: Long): Pedaco? {
        val f = arquivo(ctx, k)
        if (f.length() <= 0L) return null
        val (z, x, y) = MapaRuas.partes(k)
        return try {
            ler(f.readBytes(), z, x, y).also { memoria[k] = it }
        } catch (e: Exception) {
            f.delete()
            null
        }
    }

    /** Um pedaço só, para agora (o carro saiu do caminho baixado). */
    private fun pede(ctx: Context, k: Long) {
        if (!baixar) return
        val f = falhou[k]
        if (f != null && SystemClock.elapsedRealtime() - f < FALHOU_MS) return
        if (!pedidos.add(k)) return
        exec.execute {
            try {
                baixa(ctx, k)
            } catch (e: Exception) {
                falhou[k] = SystemClock.elapsedRealtime()
            } finally {
                pedidos.remove(k)
            }
        }
    }

    /**
     * Baixa os pedaços do caminho entre [de] metros e uns 200 km adiante que ainda não estão no aparelho, dois por vez. Uma
     * rota nova cancela a anterior.
     */
    fun prepara(ctx: Context, rota: Rota, de: Double) {
        if (!baixar) return
        val minha = vez.incrementAndGet()
        exec.execute {
            try {
                val todos = doCaminho(rota, de, de + TRECHO_M)
                val faltam = todos.filter { !guardado(ctx, it) }
                if (faltam.isEmpty()) return@execute
                val inicio = SystemClock.elapsedRealtime()
                val resta = AtomicInteger(faltam.size)
                val bons = AtomicInteger(0)
                val kb = AtomicInteger(0)
                for (k in faltam) exec.execute {
                    try {
                        if (vez.get() == minha) {
                            kb.addAndGet((baixa(ctx, k) + 512) / 1024)
                            bons.incrementAndGet()
                        }
                    } catch (e: Exception) {
                        falhou[k] = SystemClock.elapsedRealtime()
                    } finally {
                        if (resta.decrementAndGet() == 0 && vez.get() == minha) {
                            val s = (SystemClock.elapsedRealtime() - inicio) / 1000
                            Registro.i(
                                TAG,
                                "ruas do caminho: ${bons.get()} de ${faltam.size} pedaços baixados (${kb.get()} KB em $s s), ${todos.size - faltam.size} já estavam no aparelho",
                            )
                            limpa(ctx)
                        }
                    }
                }
            } catch (e: Exception) {
                Falhas.anota("ruas do caminho", e)
            }
        }
    }

    /** Baixa e guarda um pedaço; devolve o tamanho. */
    private fun baixa(ctx: Context, k: Long): Int {
        if (guardado(ctx, k)) return 0
        val (z, x, y) = MapaRuas.partes(k)
        var r = pega(endereco(ctx, false).replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y"))
        // o mapa é refeito toda semana e o endereço antigo deixa de valer
        if (r == null) r = pega(endereco(ctx, true).replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y"))
        val b = r ?: throw IOException("sem o pedaço")
        // só guarda o que dá para ler
        ler(b, z, x, y)
        val f = arquivo(ctx, k)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".${Thread.currentThread().id}.tmp")
        tmp.writeBytes(b)
        if (!tmp.renameTo(f)) tmp.delete()
        return b.size
    }

    /** O corpo da resposta; null = não existe (404). Outro erro sobe. */
    private fun pega(url: String): ByteArray? {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", UA).build()
        Net.client(callTimeoutSeconds = 25L, readTimeoutSeconds = 12L).newCall(req).execute().use { resp ->
            if (resp.code == 404 || resp.code == 410) return null
            if (resp.code != 200) throw IOException("HTTP ${resp.code}")
            return resp.body?.bytes() ?: throw IOException("vazio")
        }
    }

    /** O modelo do endereço dos pedaços, do TileJSON (guardado por uma semana). */
    @Synchronized
    private fun endereco(ctx: Context, deNovo: Boolean): String {
        val p = Config.prefsOf(ctx)
        val agora = System.currentTimeMillis()
        if (!deNovo) {
            modelo?.let { return it }
            val g = p.getString(CHAVE_MODELO, "").orEmpty()
            if (g.startsWith("https://tiles.openfreemap.org/") && agora - p.getLong("$CHAVE_MODELO-em", 0L) in 0 until MODELO_VALE_MS) {
                modelo = g
                return g
            }
        }
        val txt = String(pega(TILEJSON) ?: throw IOException("sem o TileJSON"), Charsets.UTF_8)
        val u = JSONObject(txt).optJSONArray("tiles")?.optString(0).orEmpty()
        if (!u.startsWith("https://tiles.openfreemap.org/") || "{z}" !in u) throw IOException("TileJSON estranho")
        p.edit().putString(CHAVE_MODELO, u).putLong("$CHAVE_MODELO-em", agora).apply()
        modelo = u
        return u
    }

    private const val CHAVE_MODELO = "v130_ruas_modelo"

    /** Apaga os mais antigos quando a pasta passa do limite. */
    private fun limpa(ctx: Context) {
        val fs = pasta(ctx).listFiles() ?: return
        var total = fs.sumOf { it.length() }
        if (total <= MAX_DISCO) return
        for (f in fs.sortedBy { it.lastModified() }) {
            total -= f.length()
            f.delete()
            if (total <= MAX_DISCO * 3 / 4) break
        }
    }

    // ---------- a reserva sem internet: o mapa de velocidades que já está no carro ----------

    private var daArea: Limite.Area? = null
    private var viasDaArea: List<MapaRuas.Via> = emptyList()

    /** As ruas principais do mapa de velocidades guardado, perto de [lat], [lon] (sem nome); vazio = também não tem. */
    fun reserva(ctx: Context, lat: Double, lon: Double): List<MapaRuas.Via> {
        val a = try { MapaLimites.area(ctx, lat, lon).area } catch (e: Exception) { null } ?: return emptyList()
        if (a !== daArea) {
            viasDaArea = a.ways.mapNotNull { w -> classeDoOsm(w.highway)?.let { MapaRuas.Via(merc(w.lat, w.lon), it, null, w.oneway) } }
            daArea = a
        }
        return viasDaArea
    }

    internal fun classeDoOsm(highway: String): Int? {
        val alca = highway.endsWith("_link")
        return when (highway.removeSuffix("_link")) {
            "motorway", "trunk" -> if (alca) 3 else 0
            "primary" -> if (alca) 3 else 1
            "secondary" -> if (alca) 3 else 2
            "tertiary" -> 3
            "unclassified", "residential", "living_street", "road" -> 4
            else -> null
        }
    }

    private fun merc(lat: DoubleArray, lon: DoubleArray): DoubleArray {
        val out = DoubleArray(lat.size * 2)
        for (i in lat.indices) {
            out[2 * i] = MapaRuas.mercX(lon[i])
            out[2 * i + 1] = MapaRuas.mercY(lat[i])
        }
        return out
    }

    /** Para os testes: um pedaço já lido, como se tivesse vindo da internet. */
    internal fun paraTeste(k: Long, p: Pedaco?) {
        if (p == null) memoria.clear() else memoria[k] = p
    }
}
