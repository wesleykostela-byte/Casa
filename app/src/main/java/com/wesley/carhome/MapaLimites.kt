package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.cos
import kotlin.math.floor

/**
 * O mapa de velocidades guardado no carro (v81, pedido do Wesley em 13/12). Na viagem de volta de Cuiabá, o servidor
 * gratuito do mapa aberto (Overpass) respondeu uma vez em quatro horas; os dados existiam (as 53 posições daquela vez
 * tinham limite), o servidor é que não dava conta. Agora o GitHub monta, uma vez por mês, os limites do Brasil inteiro
 * a partir do OpenStreetMap (tools/limites.py e .github/workflows/mapa.yml), em quadradinhos de 0,25° (uns 27 km), num
 * arquivo só na release "mapa-limites". O app baixa o índice e só os quadradinhos por onde o carro passa (pedindo
 * pedaços do arquivo), guarda no aparelho e funciona sem internet depois disso. Sem o quadradinho (sem internet na
 * primeira passagem), o [Limite] tenta o servidor de antes.
 *
 * Dados © colaboradores do OpenStreetMap (ODbL).
 */
object MapaLimites {
    const val URL = "https://github.com/wesleykostela-byte/Casa/releases/download/mapa-limites/limites-brasil.bin"
    const val TILE_DEG = 0.25
    private const val COLS = 1440
    private const val HEADER = 20
    private const val ENTRY = 16
    private const val SCALE = 100_000.0
    /** Perto da borda do quadradinho, entra o vizinho também (a via pode estar do outro lado). */
    private const val EDGE_M = 1_000.0
    private const val INDEX_CHECK_MS = 7 * 24 * 60 * 60_000L
    private const val FAIL_WAIT_MS = 2 * 60_000L
    private const val MAX_FILES = 400
    private const val MEM_TILES = 6
    private const val DIR = "limites"

    /** As classes na ordem do tools/limites.py (a gravada é a posição + 1). */
    private val CLASSES = listOf(
        "motorway", "trunk", "primary", "secondary", "tertiary",
        "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link",
        "unclassified", "residential", "living_street", "road",
    )

    class Entry(val offset: Long, val length: Int)
    class Index(val builtAt: Long, val entries: Map<Int, Entry>)

    enum class Status { READY, LOADING, UNAVAILABLE }
    class Result(val status: Status, val area: Limite.Area?)

    // ---------- as contas (sem rede: testadas no V81Test) ----------

    /** O quadradinho de um ponto: linha × 1440 + coluna. */
    internal fun tileId(lat: Double, lon: Double): Int {
        val row = floor((lat + 90.0) / TILE_DEG).toInt().coerceIn(0, 719)
        val col = floor((lon + 180.0) / TILE_DEG).toInt().coerceIn(0, COLS - 1)
        return row * COLS + col
    }

    /** O do carro e os vizinhos a menos de [edgeM] da borda (até 4). */
    internal fun tilesAround(lat: Double, lon: Double, edgeM: Double = EDGE_M): List<Int> {
        val dLat = edgeM / 110_540.0
        val dLon = edgeM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.1))
        val rows = listOf(lat - dLat, lat, lat + dLat).map { tileId(it, lon) / COLS }.distinct()
        val cols = listOf(lon - dLon, lon, lon + dLon).map { tileId(lat, it) % COLS }.distinct()
        return rows.flatMap { r -> cols.map { c -> r * COLS + c } }.distinct().sorted()
    }

    /** Os 9 quadradinhos em volta (para baixar antes de o carro chegar). */
    internal fun neighbors(id: Int): List<Int> {
        val r = id / COLS
        val c = id % COLS
        return (-1..1).flatMap { dr -> (-1..1).map { dc -> (r + dr).coerceIn(0, 719) * COLS + (c + dc).coerceIn(0, COLS - 1) } }.distinct()
    }

    /** O cabeçalho: quando o arquivo foi gerado e quantos quadradinhos; null = não é o nosso arquivo. */
    internal fun parseHeader(b: ByteArray): Pair<Long, Int>? {
        if (b.size < HEADER || b[0] != 'J'.code.toByte() || b[1] != 'V'.code.toByte() || b[2] != 'L'.code.toByte() || b[3] != '1'.code.toByte()) return null
        val bb = ByteBuffer.wrap(b, 4, HEADER - 4)
        val version = bb.int
        if (version != 1) return null
        val built = bb.long
        val n = bb.int
        return if (n < 0 || n > 1_036_800) null else built to n
    }

    /** O índice (cabeçalho + entradas); null = incompleto ou estranho. */
    internal fun parseIndex(b: ByteArray): Index? {
        val (built, n) = parseHeader(b) ?: return null
        if (b.size < HEADER + n.toLong() * ENTRY) return null
        val bb = ByteBuffer.wrap(b, HEADER, n * ENTRY)
        val map = HashMap<Int, Entry>(n * 2)
        repeat(n) {
            val id = bb.int
            val off = bb.long
            val len = bb.int
            if (off >= HEADER && len in 1..20_000_000) map[id] = Entry(off, len)
        }
        return Index(built, map)
    }

    private fun varint(b: ByteBuffer): Long {
        var r = 0L
        var s = 0
        while (true) {
            val x = b.get().toInt() and 0xFF
            r = r or ((x and 0x7F).toLong() shl s)
            if (x and 0x80 == 0) return r
            s += 7
            if (s > 63) throw IOException("varint grande demais")
        }
    }

    private fun unzigzag(n: Long): Int = ((n ushr 1) xor -(n and 1L)).toInt()

    /** As vias de um quadradinho (o pedaço em gzip, como veio do arquivo). */
    internal fun parseTile(gz: ByteArray): List<Limite.Way> {
        val raw = GZIPInputStream(gz.inputStream()).use { it.readBytes() }
        val b = ByteBuffer.wrap(raw)
        val n = b.int
        val out = ArrayList<Limite.Way>(n.coerceIn(0, 200_000))
        repeat(n) {
            val id = b.int.toLong() and 0xFFFFFFFFL
            val cls = b.get().toInt() and 0xFF
            val oneway = b.get().toInt()
            val max = b.get().toInt() and 0xFF
            val fwd = b.get().toInt() and 0xFF
            val bwd = b.get().toInt() and 0xFF
            val np = varint(b).toInt()
            if (np < 2 || np > 100_000) throw IOException("via com $np pontos")
            val lat = DoubleArray(np)
            val lon = DoubleArray(np)
            var la = b.int
            var lo = b.int
            lat[0] = la / SCALE
            lon[0] = lo / SCALE
            for (i in 1 until np) {
                la += unzigzag(varint(b))
                lo += unzigzag(varint(b))
                lat[i] = la / SCALE
                lon[i] = lo / SCALE
            }
            out += Limite.Way(
                id, CLASSES.getOrElse(cls - 1) { "road" }, max.takeIf { it > 0 }, fwd.takeIf { it > 0 }, bwd.takeIf { it > 0 },
                oneway.coerceIn(-1, 1), lat, lon,
            )
        }
        return out
    }

    // ---------- o estado ----------

    private val lock = Any()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-limites").apply { isDaemon = true } }
    private val http by lazy { Net.client(30) }

    @Volatile private var dir: File? = null
    @Volatile private var index: Index? = null
    @Volatile private var indexLoaded = false
    @Volatile private var indexBusy = false
    @Volatile private var failedAt = 0L
    private val mem = LinkedHashMap<Int, List<Limite.Way>>(16, 0.75f, true)
    private val pending = HashSet<Int>()
    @Volatile private var area: Limite.Area? = null
    @Volatile private var areaTiles: List<Int> = emptyList()
    /** Para os testes: nada de rede. */
    @Volatile private var noNetwork = false

    // para o registro (o [Limite] junta na linha de 10 em 10 minutos)
    @Volatile var downloadedTiles = 0
        private set
    @Volatile var downloadedBytes = 0L
        private set
    @Volatile var lastError: String? = null
        private set

    private fun init(ctx: Context) {
        if (dir != null) return
        dir = try { File(ctx.applicationContext.filesDir, DIR).apply { mkdirs() } } catch (e: Exception) { null }
    }

    private fun failedRecently() = failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < FAIL_WAIT_MS

    /**
     * As vias em volta do carro, sem esperar (chamado a cada posição, na thread da tela). READY = pronto; LOADING =
     * baixando ou lendo do aparelho (alguns segundos); UNAVAILABLE = sem o mapa agora (sem internet na primeira vez).
     */
    fun area(ctx: Context, lat: Double, lon: Double): Result {
        init(ctx)
        val idx = index ?: run {
            // sem índice: lê do aparelho ou baixa (de novo, 2 minutos depois de uma falha)
            if (!failedRecently()) loadIndexAsync()
            return Result(if (failedRecently()) Status.UNAVAILABLE else Status.LOADING, null)
        }
        val need = tilesAround(lat, lon).filter { idx.entries.containsKey(it) }
        // nenhum quadradinho com via aqui (fora do Brasil, no meio do mato): não há o que mostrar
        if (need.isEmpty()) return Result(Status.READY, null)
        val missing = synchronized(lock) { need.filter { !mem.containsKey(it) } }
        if (missing.isNotEmpty()) {
            missing.forEach { loadTileAsync(it, idx) }
            val onDisk = missing.all { tileFile(it, idx)?.exists() == true }
            return Result(if (!onDisk && failedRecently()) Status.UNAVAILABLE else Status.LOADING, null)
        }
        if (need == areaTiles) area?.let { return Result(Status.READY, it) }
        val ways = synchronized(lock) { need.flatMap { mem[it].orEmpty() } }.distinctBy { it.id }
        val a = Limite.Area(lat, lon, 100_000, ways, System.currentTimeMillis())
        area = a
        areaTiles = need
        // os vizinhos ficam baixados antes de o carro chegar (sem internet na estrada, o que já veio serve)
        if (!noNetwork) neighbors(tileId(lat, lon)).filter { idx.entries.containsKey(it) && tileFile(it, idx)?.exists() != true }.forEach { prefetchAsync(it, idx) }
        return Result(Status.READY, a)
    }

    private fun tileFile(id: Int, idx: Index): File? = dir?.let { File(it, "q_${idx.builtAt}_$id.gz") }

    private fun loadIndexAsync() {
        if (indexBusy) return
        indexBusy = true
        worker.execute {
            try {
                val d = dir ?: return@execute
                val f = File(d, "indice.bin")
                var idx = if (f.exists()) try { parseIndex(f.readBytes()) } catch (e: Exception) { null } else null
                val stale = idx == null || System.currentTimeMillis() - f.lastModified() > INDEX_CHECK_MS
                if (stale && !failedRecently()) {
                    try {
                        val head = range(0, HEADER.toLong() - 1)
                        val (built, n) = parseHeader(head) ?: throw IOException("arquivo do mapa estranho")
                        if (idx == null || idx.builtAt != built) {
                            val all = range(0, HEADER.toLong() + n.toLong() * ENTRY - 1)
                            idx = parseIndex(all) ?: throw IOException("índice do mapa incompleto")
                            f.writeBytes(all)
                            // os quadradinhos do mapa antigo saem (o nome leva a data do mapa)
                            d.listFiles()?.filter { it.name.startsWith("q_") && !it.name.startsWith("q_${built}_") }?.forEach { it.delete() }
                            Registro.i("limite", "mapa de velocidades: índice novo com $n quadradinhos")
                        } else {
                            f.setLastModified(System.currentTimeMillis())
                        }
                        failedAt = 0L
                    } catch (e: Exception) {
                        failedAt = SystemClock.elapsedRealtime()
                        lastError = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                    }
                }
                index = idx
            } finally {
                indexLoaded = true
                indexBusy = false
            }
        }
    }

    private fun loadTileAsync(id: Int, idx: Index) {
        synchronized(lock) { if (!pending.add(id)) return }
        worker.execute {
            try {
                val bytes = readOrDownload(id, idx) ?: return@execute
                val ways = parseTile(bytes)
                synchronized(lock) {
                    mem[id] = ways
                    while (mem.size > MEM_TILES) mem.remove(mem.keys.first())
                }
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
                // arquivo do aparelho estragado: apaga para baixar de novo
                tileFile(id, idx)?.delete()
            } finally {
                synchronized(lock) { pending.remove(id) }
            }
        }
    }

    private fun prefetchAsync(id: Int, idx: Index) {
        synchronized(lock) { if (!pending.add(id)) return }
        worker.execute {
            try {
                readOrDownload(id, idx)
            } catch (e: Exception) {
            } finally {
                synchronized(lock) { pending.remove(id) }
            }
        }
    }

    /** O quadradinho do aparelho, ou baixado agora (e guardado). Null = sem internet agora. */
    private fun readOrDownload(id: Int, idx: Index): ByteArray? {
        val f = tileFile(id, idx) ?: return null
        if (f.exists()) return f.readBytes()
        if (failedRecently() || noNetwork) return null
        val e = idx.entries[id] ?: return null
        val bytes = try {
            range(e.offset, e.offset + e.length - 1)
        } catch (ex: Exception) {
            failedAt = SystemClock.elapsedRealtime()
            lastError = ex.javaClass.simpleName + (ex.message?.let { ": $it" } ?: "")
            return null
        }
        failedAt = 0L
        f.writeBytes(bytes)
        downloadedTiles++
        downloadedBytes += bytes.size
        trimDisk()
        return bytes
    }

    /** Um pedaço do arquivo (de [from] a [to], inclusive). Se o servidor mandar o arquivo inteiro (200), desiste. */
    private fun range(from: Long, to: Long): ByteArray {
        val req = Request.Builder().url(URL).header("Range", "bytes=$from-$to").header("User-Agent", "JarvisCarro/1.0").build()
        http.newCall(req).execute().use { resp ->
            if (resp.code != 206) throw IOException("HTTP ${resp.code}")
            val expected = (to - from + 1).toInt()
            val out = ByteArray(expected)
            val input = resp.body?.byteStream() ?: throw IOException("sem resposta")
            var got = 0
            while (got < expected) {
                val r = input.read(out, got, expected - got)
                if (r < 0) break
                got += r
            }
            if (got != expected) throw IOException("veio $got de $expected bytes")
            return out
        }
    }

    /** Guarda no máximo [MAX_FILES] quadradinhos no aparelho (saem os mais antigos). */
    private fun trimDisk() {
        val files = dir?.listFiles()?.filter { it.name.startsWith("q_") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }

    /** Para o registro: como está o mapa guardado. */
    fun status(ctx: Context): String {
        init(ctx)
        val files = dir?.listFiles()?.filter { it.name.startsWith("q_") }.orEmpty()
        val mb = files.sumOf { it.length() } / 1_048_576.0
        val idx = index
        val built = idx?.let { java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale("pt", "BR")).format(java.util.Date(it.builtAt)) }
        return (if (idx != null) "mapa de $built, ${idx.entries.size} quadradinhos" else "índice ainda não baixado") +
            "; ${files.size} guardados no aparelho (${CarState.dec(mb)} MB)" + (lastError?.let { "; último erro: $it" } ?: "")
    }

    /** Para os testes: põe um índice e quadradinhos na memória, sem rede. */
    internal fun setForTest(idx: Index?, tiles: Map<Int, List<Limite.Way>>) {
        noNetwork = true
        index = idx
        indexLoaded = idx != null
        synchronized(lock) {
            mem.clear()
            mem.putAll(tiles)
        }
        area = null
        areaTiles = emptyList()
    }
}
