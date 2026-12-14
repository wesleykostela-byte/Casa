package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
 * v85 (auditoria de 13/12): o arquivo do GitHub é trocado todo mês; com o índice velho, os pedaços pedidos vinham de
 * outro lugar do arquivo novo, falhavam e eram pedidos de novo a cada posição, sem plaquinha. Agora cada pedaço é
 * conferido (o "Content-Range" diz o tamanho do arquivo, que tem que bater com o do índice), nada é guardado sem ser
 * conferido, um quadradinho que falha fica de lado por 5 minutos (aí vale o servidor de antes) e o índice é conferido
 * uma vez por dia. A área das vias é montada fora da thread da tela quando é grande (cidade grande).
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
    /** v85: o índice guardado é conferido com o arquivo do GitHub uma vez por dia (antes, uma vez por semana). */
    private const val INDEX_CHECK_MS = 24 * 60 * 60_000L
    /** Sem internet para os quadradinhos: espera isso antes de tentar baixar de novo. */
    private const val FAIL_WAIT_MS = 2 * 60_000L
    /** v85: o índice que não veio é pedido de novo em 2, 4, 8, 16 e no máximo 30 minutos. */
    private const val INDEX_RETRY_MIN_MS = 2 * 60_000L
    private const val INDEX_RETRY_MAX_MS = 30 * 60_000L
    /** v85: um quadradinho que falhou (estragado, erro do servidor) fica de lado por 5 minutos. */
    private const val TILE_FAIL_WAIT_MS = 5 * 60_000L
    /** v85: sem internet e sem o quadradinho no aparelho, ele fica de lado por 1 minuto (aí vale o servidor de antes). */
    private const val TILE_OFFLINE_WAIT_MS = 60_000L
    /** v85: área com mais pontos que isso (cidade grande) é montada fora da thread da tela. */
    private const val SYNC_POINTS = 40_000
    /** v85: duas trocas de índice por "arquivo mudou" em menos que isso: a segunda espera (nada de ficar baixando o índice). */
    private const val INVALIDATE_GAP_MS = 10 * 60_000L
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

    /** [fileSize]: o tamanho do arquivo inteiro segundo o índice (onde acaba o último quadradinho); 0 = não sabe. */
    class Index(val builtAt: Long, val entries: Map<Int, Entry>, val fileSize: Long = 0L)

    enum class Status { READY, LOADING, UNAVAILABLE }
    class Result(val status: Status, val area: Limite.Area?)

    // ---------- as contas (sem rede: testadas no V81Test e no V85MapaTest) ----------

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

    /**
     * O índice (cabeçalho + entradas); null = incompleto ou estranho. v85: com o tamanho do arquivo que ele descreve (o
     * tools/limites.py grava cabeçalho, índice e os quadradinhos em seguida, sem nada depois do último).
     */
    internal fun parseIndex(b: ByteArray): Index? {
        val (built, n) = parseHeader(b) ?: return null
        if (b.size < HEADER + n.toLong() * ENTRY) return null
        val bb = ByteBuffer.wrap(b, HEADER, n * ENTRY)
        val map = HashMap<Int, Entry>(n * 2)
        var end = HEADER + n.toLong() * ENTRY
        repeat(n) {
            val id = bb.int
            val off = bb.long
            val len = bb.int
            if (off >= HEADER && len in 1..20_000_000) {
                map[id] = Entry(off, len)
                if (off + len > end) end = off + len
            }
        }
        return Index(built, map, end)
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
        if (n < 0 || n.toLong() * MIN_WAY_BYTES > raw.size) throw IOException("quadradinho com $n vias em ${raw.size} bytes")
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

    /** A menor via gravada: id, classe, mão, três limites, varint de pontos, o 1º ponto e mais um (em 2 varints). */
    private const val MIN_WAY_BYTES = 20

    /** v85: começa como gzip (1f 8b)? Pedaço de outro lugar do arquivo quase nunca começa assim. */
    internal fun looksGzip(b: ByteArray): Boolean = b.size >= 18 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte()

    /**
     * v85: o pedaço é um quadradinho inteiro? Abre o gzip até o fim (o gzip confere a soma de verificação e o tamanho) e
     * confere o número de vias. Mais leve que ler as vias, para guardar a região sem gastar memória.
     */
    internal fun verifyTile(gz: ByteArray): Boolean {
        if (!looksGzip(gz)) return false
        return try {
            val raw = GZIPInputStream(gz.inputStream()).use { it.readBytes() }
            if (raw.size < 4) return false
            val n = ByteBuffer.wrap(raw).int
            n >= 0 && 4L + n.toLong() * MIN_WAY_BYTES <= raw.size
        } catch (e: Exception) {
            false
        }
    }

    /** v85: "bytes 0-19/123456" → [0, 19, 123456] (o total vem -1 se o servidor mandar "*"); null = sem o cabeçalho ou estranho. */
    internal fun parseContentRange(h: String?): LongArray? {
        val m = CONTENT_RANGE.find(h ?: return null) ?: return null
        val s = m.groupValues[1].toLongOrNull() ?: return null
        val e = m.groupValues[2].toLongOrNull() ?: return null
        val t = if (m.groupValues[3] == "*") -1L else (m.groupValues[3].toLongOrNull() ?: return null)
        if (e < s) return null
        return longArrayOf(s, e, t)
    }

    private val CONTENT_RANGE = Regex("^\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)\\s*$", RegexOption.IGNORE_CASE)

    /** v85: o que o "Content-Range" diz do pedaço que veio. */
    internal enum class RangeCheck {
        /** O pedaço pedido, do arquivo esperado (ou sem como saber o tamanho). */
        OK,
        /** O servidor mandou outro pedaço: erro (não guarda nada). */
        WRONG_RANGE,
        /** O arquivo tem outro tamanho: foi trocado no GitHub, o índice ficou velho. */
        OTHER_FILE,
    }

    /**
     * v85: confere o pedaço. [cr] = o "Content-Range" lido (null = o servidor não mandou: aí só a conferência do gzip
     * pega um índice velho); [expectedTotal] = o tamanho do arquivo segundo o índice (0 = ainda não sabe).
     */
    internal fun rangeCheck(cr: LongArray?, from: Long, to: Long, expectedTotal: Long): RangeCheck {
        if (cr == null) return RangeCheck.OK
        if (cr[0] != from || cr[1] != to) return RangeCheck.WRONG_RANGE
        if (expectedTotal > 0L && cr[2] >= 0L && cr[2] != expectedTotal) return RangeCheck.OTHER_FILE
        return RangeCheck.OK
    }

    /** v85: depois de [fails] falhas seguidas, quanto esperar para pedir o índice de novo (2, 4, 8, 16, 30 minutos). */
    internal fun indexBackoffMs(fails: Int): Long =
        (INDEX_RETRY_MIN_MS shl (fails - 1).coerceIn(0, 4)).coerceAtMost(INDEX_RETRY_MAX_MS)

    // ---------- o estado ----------

    /** O arquivo do GitHub mudou (o índice guardado é de um mapa velho). */
    private class StaleMap(msg: String) : IOException(msg)

    /** Um pedaço do arquivo e o tamanho do arquivo inteiro (-1 = o servidor não disse). */
    private class Chunk(val bytes: ByteArray, val total: Long)

    /** Um quadradinho na memória, com o total de pontos (para saber se a área é grande). */
    private class Tile(val ways: List<Limite.Way>) {
        val points: Int = ways.sumOf { it.lat.size }
    }

    /** A área montada: os quadradinhos pedidos, os que entraram (podem faltar vizinhos) e as vias. */
    private class Built(val need: List<Int>, val tiles: List<Int>, val area: Limite.Area)

    /** O que tem no aparelho, contado fora da thread da tela (para Configurações e o registro). */
    private class Disk(val passFiles: Int, val passBytes: Long, val regionFiles: Int, val regionBytes: Long)

    private val lock = Any()
    /** Índice e quadradinhos do carro (um de cada vez). */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-limites").apply { isDaemon = true } }
    /** Os vizinhos, baixados antes de o carro chegar, sem atrasar o quadradinho do carro. */
    private val prefetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-vizinhos").apply { isDaemon = true } }
    /** A área grande (cidade) e a contagem dos arquivos, fora da thread da tela. */
    private val builder = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-area").apply { isDaemon = true } }
    private val http by lazy { Net.client(30) }
    /** v85: a região vai em pedaços de até 512 KB, com até 2 minutos para cada um (internet fraca na estrada). */
    private val slowHttp: OkHttpClient by lazy { Net.client(120) }

    @Volatile private var dir: File? = null
    @Volatile private var index: Index? = null
    @Volatile private var indexBusy = false
    /** Quando o índice foi conferido com o GitHub pela última vez (relógio da central). */
    @Volatile private var indexCheckedAt = 0L
    @Volatile private var indexFails = 0
    @Volatile private var indexRetryAt = 0L
    @Volatile private var lastInvalidateAt = 0L
    /** Sem internet para os quadradinhos desde então (0 = funcionando). */
    @Volatile private var failedAt = 0L
    private val mem = LinkedHashMap<Int, Tile>(16, 0.75f, true)
    private val pending = HashSet<Int>()
    /** Quadradinhos que falharam e até quando ficam de lado (relógio desde que a central ligou). */
    private val tileBad = HashMap<Int, Long>()
    @Volatile private var builtArea: Built? = null
    @Volatile private var buildingKey: String? = null
    @Volatile private var disk = Disk(0, 0L, 0, 0L)
    @Volatile private var diskAt = 0L
    @Volatile private var diskBusy = false
    /** Para os testes: nada de rede. */
    @Volatile private var noNetwork = false

    // para o registro (o [Limite] junta na linha de 10 em 10 minutos)
    private val tilesCount = AtomicInteger(0)
    private val bytesCount = AtomicLong(0L)
    val downloadedTiles: Int get() = tilesCount.get()
    val downloadedBytes: Long get() = bytesCount.get()
    @Volatile var lastError: String? = null
        private set

    private fun init(ctx: Context) {
        if (dir != null) return
        dir = try { File(ctx.applicationContext.filesDir, DIR).apply { mkdirs() } } catch (e: Exception) { null }
        refreshDiskAsync()
    }

    private fun failedRecently() = failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < FAIL_WAIT_MS

    private fun noteError(e: Throwable) {
        lastError = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
    }

    /**
     * As vias em volta do carro, sem esperar (chamado a cada posição, na thread da tela). READY = pronto; LOADING =
     * baixando ou lendo do aparelho (alguns segundos); UNAVAILABLE = sem o mapa agora (sem internet na primeira vez, ou
     * o quadradinho falhou): aí o [Limite] usa o servidor de antes.
     */
    fun area(ctx: Context, lat: Double, lon: Double): Result {
        init(ctx)
        val idx = index ?: run {
            // sem índice: lê do aparelho ou baixa (depois de uma falha, espera 2, 4, 8... minutos)
            val waiting = SystemClock.elapsedRealtime() < indexRetryAt
            if (!waiting) loadIndexAsync(false)
            return Result(if (waiting) Status.UNAVAILABLE else Status.LOADING, null)
        }
        // v85: índice vazio (arquivo estragado no GitHub): vale o servidor de antes
        if (idx.entries.isEmpty()) return Result(Status.UNAVAILABLE, null)
        val need = tilesAround(lat, lon).filter { idx.entries.containsKey(it) }
        // nenhum quadradinho com via aqui (fora do Brasil, no meio do mato): não há o que mostrar
        if (need.isEmpty()) return Result(Status.READY, null)
        val own = tileId(lat, lon)
        val now = SystemClock.elapsedRealtime()
        val present = ArrayList<Int>(need.size)
        val bad = ArrayList<Int>()
        var points = 0
        synchronized(lock) {
            for (t in need) {
                val tile = mem[t]
                if (tile != null) {
                    present += t
                    points += tile.points
                } else if ((tileBad[t] ?: 0L) > now) {
                    bad += t
                }
            }
        }
        // pede o que falta (o que falhou há pouco fica de lado)
        for (t in need) if (t !in present && t !in bad) loadTileAsync(t, idx)
        // v85: o quadradinho do carro basta; vizinho faltando (sem internet) não segura a plaquinha
        val ownHere = if (own in need) own in present else present.isNotEmpty()
        if (!ownHere) {
            val ownBad = if (own in need) own in bad else need.all { it in bad }
            return Result(if (ownBad) Status.UNAVAILABLE else Status.LOADING, null)
        }
        val b = builtArea
        if (b != null && b.need == need && b.tiles == present) return Result(Status.READY, b.area)
        if (points <= SYNC_POINTS) {
            val a = buildArea(lat, lon, present) ?: return Result(Status.LOADING, null)
            builtArea = Built(need, present, a)
            prefetchAround(own, idx)
            return Result(Status.READY, a)
        }
        // v85: área grande (cidade grande, uns 100 mil pontos): monta fora da thread da tela; até lá vale a de antes
        scheduleBuild(lat, lon, need, present, idx)
        if (b != null && own in b.tiles) return Result(Status.READY, b.area)
        return Result(Status.LOADING, null)
    }

    /** As vias dos quadradinhos [tiles] numa área só (null = um deles saiu da memória no meio do caminho). */
    private fun buildArea(lat: Double, lon: Double, tiles: List<Int>): Limite.Area? {
        val ways = ArrayList<Limite.Way>()
        var missing = false
        synchronized(lock) {
            for (t in tiles) {
                val tile = mem[t]
                if (tile == null) missing = true else ways.addAll(tile.ways)
            }
        }
        if (missing) return null
        return Limite.Area(lat, lon, 100_000, ways.distinctBy { it.id }, System.currentTimeMillis())
    }

    private fun scheduleBuild(lat: Double, lon: Double, need: List<Int>, present: List<Int>, idx: Index) {
        val key = "$need|$present"
        if (buildingKey == key) return
        buildingKey = key
        builder.execute {
            try {
                if (index === idx) {
                    val a = buildArea(lat, lon, present)
                    if (a != null && index === idx) {
                        builtArea = Built(need, present, a)
                        prefetchAround(tileId(lat, lon), idx)
                    }
                }
            } catch (e: Throwable) {
                noteError(e)
            } finally {
                if (buildingKey == key) buildingKey = null
            }
        }
    }

    /** O quadradinho no aparelho: o da região baixada (RO e MT) ou o baixado na passagem. */
    private fun tileFile(id: Int, idx: Index): File? = dir?.let { d ->
        File(d, "r_${idx.builtAt}_$id.gz").takeIf { it.exists() } ?: File(d, "q_${idx.builtAt}_$id.gz")
    }

    /** Lê o índice do aparelho e, se for a hora ([forceCheck] ou mais de um dia), confere com o GitHub. */
    private fun loadIndexAsync(forceCheck: Boolean) {
        if (indexBusy) return
        indexBusy = true
        worker.execute {
            try {
                loadIndex(forceCheck)
            } catch (e: Throwable) {
                noteError(e)
            } finally {
                indexBusy = false
            }
        }
    }

    private fun loadIndex(forceCheck: Boolean) {
        val d = dir ?: return
        val f = File(d, "indice.bin")
        var idx = index
        if (idx == null && f.exists()) {
            idx = try { parseIndex(f.readBytes()) } catch (e: Exception) { null }
            if (idx != null) indexCheckedAt = f.lastModified()
        }
        val age = System.currentTimeMillis() - indexCheckedAt
        val due = idx == null || forceCheck || age !in 0..INDEX_CHECK_MS
        if (due && !noNetwork && SystemClock.elapsedRealtime() >= indexRetryAt) {
            try {
                val head = range(http, 0L, HEADER - 1L, 0L)
                val (builtAt, n) = parseHeader(head.bytes) ?: throw IOException("arquivo do mapa estranho")
                val total = head.total
                val sizeChanged = idx != null && total > 0L && idx.fileSize > 0L && idx.fileSize != total
                if (idx == null || idx.builtAt != builtAt || sizeChanged) {
                    val all = range(http, 0L, HEADER.toLong() + n.toLong() * ENTRY - 1L, total.coerceAtLeast(0L))
                    val fresh = parseIndex(all.bytes) ?: throw IOException("índice do mapa incompleto")
                    if (total > 0L && fresh.fileSize != total) {
                        throw IOException("o índice do mapa não bate com o arquivo (${fresh.fileSize} de $total bytes)")
                    }
                    idx = fresh
                    // guardado só depois de conferido; disco cheio: fica só na memória
                    try { f.writeBytes(all.bytes) } catch (e: Exception) { }
                    // os quadradinhos do mapa antigo saem (o nome leva a data do mapa)
                    d.listFiles()?.filter {
                        (it.name.startsWith("q_") && !it.name.startsWith("q_${builtAt}_")) || (it.name.startsWith("r_") && !it.name.startsWith("r_${builtAt}_"))
                    }?.forEach { it.delete() }
                    Registro.i("limite", "mapa de velocidades: índice novo com $n quadradinhos")
                } else {
                    try { f.setLastModified(System.currentTimeMillis()) } catch (e: Exception) { }
                }
                indexCheckedAt = System.currentTimeMillis()
                indexFails = 0
                indexRetryAt = 0L
            } catch (e: Exception) {
                noteError(e)
                indexFails++
                indexRetryAt = SystemClock.elapsedRealtime() + indexBackoffMs(indexFails)
            }
        } else if (idx == null) {
            // sem índice e sem como baixar agora: não pede de novo a cada posição
            indexRetryAt = SystemClock.elapsedRealtime() + indexBackoffMs(indexFails.coerceAtLeast(1))
        }
        val cur = index
        if (idx != null && (cur == null || cur.builtAt != idx.builtAt || cur.fileSize != idx.fileSize)) {
            // mapa novo: o que estava na memória era do outro arquivo
            synchronized(lock) {
                mem.clear()
                tileBad.clear()
            }
            builtArea = null
            index = idx
            refreshDiskAsync(force = true)
        }
    }

    /**
     * v85: o arquivo do GitHub foi trocado (o tamanho não bate com o do índice). Esquece o índice e o que estava na
     * memória e pede o índice de novo: na hora, se a última troca foi há mais de 10 minutos; senão, espera.
     */
    internal fun invalidate(why: String) {
        val now = SystemClock.elapsedRealtime()
        Registro.w("limite", "mapa de velocidades: $why; pego o índice de novo")
        index = null
        builtArea = null
        synchronized(lock) {
            mem.clear()
            tileBad.clear()
        }
        dir?.let { try { File(it, "indice.bin").delete() } catch (e: Exception) { } }
        indexCheckedAt = 0L
        indexRetryAt = if (lastInvalidateAt == 0L || now - lastInvalidateAt > INVALIDATE_GAP_MS) 0L
        else now + indexBackoffMs(++indexFails)
        lastInvalidateAt = now
    }

    /** O índice parece não bater com o arquivo (pedaço estragado): confere o cabeçalho logo. */
    private fun requestIndexCheck() {
        if (SystemClock.elapsedRealtime() >= indexRetryAt) loadIndexAsync(true)
    }

    private fun markBad(id: Int, ms: Long) {
        synchronized(lock) { tileBad[id] = SystemClock.elapsedRealtime() + ms }
    }

    private fun loadTileAsync(id: Int, idx: Index) {
        synchronized(lock) { if (!pending.add(id)) return }
        worker.execute {
            try {
                if (index === idx) {
                    val tile = loadTile(id, idx)
                    if (tile == null) {
                        // sem internet e sem o arquivo: o servidor de antes vale por enquanto
                        markBad(id, TILE_OFFLINE_WAIT_MS)
                    } else if (index === idx) {
                        synchronized(lock) {
                            mem[id] = tile
                            tileBad.remove(id)
                            while (mem.size > MEM_TILES) mem.remove(mem.keys.first())
                        }
                    }
                }
            } catch (e: StaleMap) {
                invalidate(e.message ?: "o arquivo do mapa mudou")
            } catch (e: Throwable) {
                noteError(e)
                markBad(id, TILE_FAIL_WAIT_MS)
            } finally {
                synchronized(lock) { pending.remove(id) }
            }
        }
    }

    /**
     * O quadradinho: do aparelho ou baixado agora (conferido antes de guardar). Null = não está no aparelho e não há
     * internet agora.
     */
    private fun loadTile(id: Int, idx: Index): Tile? {
        val f = tileFile(id, idx)
        if (f != null && f.exists()) {
            try {
                val tile = Tile(parseTile(f.readBytes()))
                // v85: usado agora (a limpeza tira primeiro os que não são usados há mais tempo)
                try { f.setLastModified(System.currentTimeMillis()) } catch (e: Exception) { }
                return tile
            } catch (e: Exception) {
                // arquivo do aparelho estragado: apaga e baixa de novo
                try { f.delete() } catch (e2: Exception) { }
            }
        }
        if (noNetwork || failedRecently()) return null
        val e = idx.entries[id] ?: return Tile(emptyList())
        val bytes = download(e, idx)
        val ways = try {
            parseTile(bytes)
        } catch (ex: Exception) {
            requestIndexCheck()
            throw IOException("o quadradinho veio estragado (${ex.javaClass.simpleName})")
        }
        if (f != null && save(f, bytes)) trimDisk()
        return Tile(ways)
    }

    /** Baixa um quadradinho (sem guardar). Erro de rede: para de baixar por 2 minutos. */
    private fun download(e: Entry, idx: Index): ByteArray {
        val chunk = try {
            range(http, e.offset, e.offset + e.length - 1, idx.fileSize)
        } catch (s: StaleMap) {
            throw s
        } catch (ex: IOException) {
            failedAt = SystemClock.elapsedRealtime()
            throw ex
        }
        failedAt = 0L
        tilesCount.incrementAndGet()
        bytesCount.addAndGet(chunk.bytes.size.toLong())
        return chunk.bytes
    }

    /** Guarda sem deixar arquivo pela metade (temporário + troca de nome). false = não guardou (disco cheio...). */
    private fun save(f: File, bytes: ByteArray): Boolean = try {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (tmp.renameTo(f)) true else {
            tmp.delete()
            false
        }
    } catch (e: Exception) {
        false
    }

    /** Baixa os vizinhos que ainda não estão no aparelho (em outra thread: o quadradinho do carro não espera por eles). */
    private fun prefetchAround(own: Int, idx: Index) {
        if (noNetwork) return
        prefetcher.execute {
            try {
                for (id in neighbors(own)) {
                    if (index !== idx || failedRecently()) break
                    if (!idx.entries.containsKey(id)) continue
                    val f = tileFile(id, idx) ?: continue
                    if (f.exists()) continue
                    val now = SystemClock.elapsedRealtime()
                    val take = synchronized(lock) { (tileBad[id] ?: 0L) <= now && pending.add(id) }
                    if (!take) continue
                    try {
                        val e = idx.entries[id] ?: continue
                        val bytes = download(e, idx)
                        if (!verifyTile(bytes)) {
                            markBad(id, TILE_FAIL_WAIT_MS)
                            requestIndexCheck()
                        } else if (save(f, bytes)) {
                            trimDisk()
                        }
                    } catch (s: StaleMap) {
                        invalidate(s.message ?: "o arquivo do mapa mudou")
                        break
                    } catch (ex: Exception) {
                        noteError(ex)
                        markBad(id, TILE_FAIL_WAIT_MS)
                    } finally {
                        synchronized(lock) { pending.remove(id) }
                    }
                }
            } catch (e: Throwable) {
                noteError(e)
            }
        }
    }

    /**
     * Um pedaço do arquivo (de [from] a [to], inclusive). Só aceita a resposta 206 com o pedaço pedido; v85: com o
     * tamanho do arquivo diferente de [expectedTotal] (o do índice), é um arquivo novo no GitHub ([StaleMap]).
     */
    private fun range(client: OkHttpClient, from: Long, to: Long, expectedTotal: Long): Chunk {
        val req = Request.Builder().url(URL).header("Range", "bytes=$from-$to").header("User-Agent", "JarvisCarro/1.0").build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 206) throw IOException("HTTP ${resp.code}")
            val header = resp.header("Content-Range")
            val cr = parseContentRange(header)
            when (rangeCheck(cr, from, to, expectedTotal)) {
                RangeCheck.WRONG_RANGE -> throw IOException("o servidor mandou outro pedaço ($header)")
                RangeCheck.OTHER_FILE -> throw StaleMap("o arquivo do mapa mudou no GitHub (${cr?.get(2)} bytes, o índice diz $expectedTotal)")
                RangeCheck.OK -> Unit
            }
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
            return Chunk(out, cr?.get(2) ?: -1L)
        }
    }

    /**
     * Guarda no máximo [MAX_FILES] quadradinhos da passagem no aparelho. v85: saem os usados há mais tempo (a data do
     * arquivo é atualizada a cada leitura); a data de cada um é lida uma vez só.
     */
    private fun trimDisk() {
        val files = dir?.listFiles()?.filter { it.name.startsWith("q_") && it.name.endsWith(".gz") } ?: return
        if (files.size > MAX_FILES) {
            files.map { it to it.lastModified() }.sortedBy { it.second }.take(files.size - MAX_FILES).forEach { it.first.delete() }
        }
        refreshDiskAsync()
    }

    /** v85: conta os arquivos do aparelho fora da thread da tela (no máximo a cada 5 s). */
    private fun refreshDiskAsync(force: Boolean = false) {
        if (diskBusy) return
        if (!force && diskAt != 0L && SystemClock.elapsedRealtime() - diskAt < 5_000L) return
        val d = dir ?: return
        diskBusy = true
        try {
            builder.execute {
                try {
                    val files = d.listFiles().orEmpty()
                    var pf = 0
                    var pb = 0L
                    var rf = 0
                    var rb = 0L
                    for (f in files) {
                        val n = f.name
                        if (!n.endsWith(".gz")) continue
                        if (n.startsWith("q_")) {
                            pf++
                            pb += f.length()
                        } else if (n.startsWith("r_")) {
                            rf++
                            rb += f.length()
                        }
                    }
                    disk = Disk(pf, pb, rf, rb)
                    diskAt = SystemClock.elapsedRealtime().coerceAtLeast(1L)
                } catch (e: Throwable) {
                } finally {
                    diskBusy = false
                }
            }
        } catch (e: Exception) {
            diskBusy = false
        }
    }

    /** Para o registro e Configurações: como está o mapa guardado (sem listar arquivos na thread da tela). */
    fun status(ctx: Context): String {
        init(ctx)
        refreshDiskAsync()
        val s = disk
        val idx = index
        val built = idx?.let { java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale("pt", "BR")).format(java.util.Date(it.builtAt)) }
        val pass = if (diskAt == 0L) "arquivos ainda sendo contados" else "${s.passFiles} guardados na passagem (${CarState.dec(s.passBytes / 1_048_576.0)} MB)"
        return (if (idx != null) "mapa de $built, ${idx.entries.size} quadradinhos" else "índice ainda não baixado") +
            "; $pass; " + regionStatus(ctx) + (lastError?.let { "; último erro: $it" } ?: "")
    }

    // ---------- a região guardada inteira (v82: Rondônia e Mato Grosso, pedido do Wesley em 13/12) ----------

    /**
     * Retângulos que cobrem Mato Grosso e Rondônia (pegam um pouco dos vizinhos): sul, norte, oeste, leste. No mapa de
     * 13/12/2026, os dois juntos deram 1.624 quadradinhos e 3,4 MB.
     */
    private val REGION = listOf(
        doubleArrayOf(-18.05, -7.35, -61.65, -50.20),
        doubleArrayOf(-13.70, -7.95, -66.85, -59.75),
    )
    const val REGION_NAME = "Rondônia e Mato Grosso"
    /** v85: até 512 KB por pedido (antes 1,5 MB, que com internet fraca não cabia nos 30 s). */
    private const val REGION_GROUP_MAX = 512_000L
    private const val REGION_FAIL_WAIT_MS = 10 * 60_000L

    private val regionWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-regiao").apply { isDaemon = true } }
    @Volatile private var regionBusy = false
    @Volatile private var regionFailedAt = 0L
    @Volatile private var regionDone = 0
    @Volatile private var regionTotal = 0

    /** Os quadradinhos da região que existem no mapa (em ordem). */
    internal fun regionTiles(idx: Index): List<Int> {
        val out = sortedSetOf<Int>()
        for (b in REGION) {
            val r0 = tileId(b[0], 0.0) / COLS
            val r1 = tileId(b[1], 0.0) / COLS
            val c0 = tileId(0.0, b[2]) % COLS
            val c1 = tileId(0.0, b[3]) % COLS
            for (r in r0..r1) for (c in c0..c1) {
                val t = r * COLS + c
                if (idx.entries.containsKey(t)) out += t
            }
        }
        return out.toList()
    }

    /**
     * Junta em pedidos os quadradinhos que estão um atrás do outro no arquivo (uma faixa de cada vez, até 512 KB por
     * pedido): uns cem pedidos para os dois estados, em vez de 1.600.
     */
    internal fun groups(idx: Index, tiles: List<Int>): List<List<Int>> {
        val sorted = tiles.mapNotNull { t -> idx.entries[t]?.let { t to it } }.sortedBy { it.second.offset }
        val out = mutableListOf<MutableList<Int>>()
        var end = -1L
        var start = 0L
        for ((t, e) in sorted) {
            val cur = out.lastOrNull()
            if (cur != null && e.offset == end && e.offset + e.length - start <= REGION_GROUP_MAX) {
                cur += t
            } else {
                out += mutableListOf(t)
                start = e.offset
            }
            end = e.offset + e.length
        }
        return out
    }

    /**
     * Chamado a cada minuto (pela conferência, na thread da tela: só confere e manda o trabalho para outra thread): se a
     * região ainda não está guardada para o mapa de agora, baixa em segundo plano. Depois de uma falha (sem internet),
     * tenta de novo em 10 minutos. [force] = pelo botão. v85: também confere uma vez por dia se o mapa do GitHub mudou.
     */
    fun maybeDownloadRegion(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        init(app)
        if (noNetwork) return
        val now = SystemClock.elapsedRealtime()
        val idx = index ?: run {
            if (force || now >= indexRetryAt) loadIndexAsync(false)
            return
        }
        // v85: o arquivo do GitHub é trocado todo mês: o índice é conferido uma vez por dia
        val age = System.currentTimeMillis() - indexCheckedAt
        if (!indexBusy && age !in 0..INDEX_CHECK_MS && now >= indexRetryAt) loadIndexAsync(true)
        val cfg = Config(app)
        if (!cfg.limitRegionWanted || regionBusy) return
        if (!force && regionFailedAt != 0L && now - regionFailedAt < REGION_FAIL_WAIT_MS) return
        if (!force && cfg.limitRegionBuilt == idx.builtAt) return
        downloadRegion(app, idx)
    }

    private fun downloadRegion(app: Context, idx: Index) {
        regionBusy = true
        try {
            regionWorker.execute {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val d = dir ?: return@execute
                    val all = regionTiles(idx)
                    regionTotal = all.size
                    val todo = all.filter { !File(d, "r_${idx.builtAt}_$it.gz").exists() }
                    regionDone = all.size - todo.size
                    if (todo.isNotEmpty()) Registro.i("limite", "baixando o mapa de velocidades de $REGION_NAME: ${todo.size} quadradinhos")
                    var bytes = 0L
                    for (g in groups(idx, todo)) {
                        if (index !== idx) throw IOException("o mapa mudou no meio")
                        val first = idx.entries[g.first()] ?: continue
                        val last = idx.entries[g.last()] ?: continue
                        val data = range(slowHttp, first.offset, last.offset + last.length - 1, idx.fileSize).bytes
                        for (t in g) {
                            val e = idx.entries[t] ?: continue
                            val from = (e.offset - first.offset).toInt()
                            val slice = data.copyOfRange(from, from + e.length)
                            // v85: nada é guardado sem conferir (um índice velho daria pedaços de outro lugar)
                            if (!verifyTile(slice)) {
                                requestIndexCheck()
                                throw IOException("um quadradinho da região veio estragado")
                            }
                            val tmp = File(d, "r_${idx.builtAt}_$t.tmp")
                            tmp.writeBytes(slice)
                            if (!tmp.renameTo(File(d, "r_${idx.builtAt}_$t.gz"))) {
                                tmp.delete()
                                throw IOException("não consegui guardar um quadradinho da região (disco cheio?)")
                            }
                        }
                        bytes += data.size
                        regionDone += g.size
                    }
                    if (index !== idx) throw IOException("o mapa mudou no meio")
                    Config(app).limitRegionBuilt = idx.builtAt
                    regionFailedAt = 0L
                    if (todo.isNotEmpty()) {
                        Registro.i(
                            "limite",
                            "mapa de velocidades de $REGION_NAME guardado: ${all.size} quadradinhos, ${CarState.dec(bytes / 1_048_576.0)} MB baixados em " +
                                "${(SystemClock.elapsedRealtime() - t0) / 1000} s",
                        )
                    }
                } catch (e: StaleMap) {
                    regionFailedAt = SystemClock.elapsedRealtime()
                    invalidate(e.message ?: "o arquivo do mapa mudou")
                } catch (e: Throwable) {
                    regionFailedAt = SystemClock.elapsedRealtime()
                    noteError(e)
                    Registro.w("limite", "o mapa de $REGION_NAME parou em $regionDone de $regionTotal (tento de novo em 10 minutos): $lastError")
                } finally {
                    regionBusy = false
                    refreshDiskAsync(force = true)
                }
            }
        } catch (e: Exception) {
            regionBusy = false
        }
    }

    /** Para Configurações e o registro: como está a região guardada (sem listar arquivos na thread da tela). */
    fun regionStatus(ctx: Context): String {
        init(ctx)
        refreshDiskAsync()
        val cfg = Config(ctx.applicationContext)
        val s = disk
        val mb = CarState.dec(s.regionBytes / 1_048_576.0)
        val idx = index
        return when {
            !cfg.limitRegionWanted -> "$REGION_NAME: desligado"
            regionBusy -> "$REGION_NAME: baixando ($regionDone de $regionTotal quadradinhos)"
            idx != null && cfg.limitRegionBuilt == idx.builtAt -> "$REGION_NAME guardados no aparelho (${s.regionFiles} quadradinhos, $mb MB)"
            s.regionFiles > 0 -> "$REGION_NAME: $regionDone de $regionTotal guardados ($mb MB); falta terminar (precisa de internet)"
            else -> "$REGION_NAME: ainda não baixados (precisa de internet; uns 3,4 MB)"
        }
    }

    /** Para os testes: põe um índice e quadradinhos na memória, sem rede. */
    internal fun setForTest(idx: Index?, tiles: Map<Int, List<Limite.Way>>) {
        noNetwork = true
        index = idx
        indexRetryAt = 0L
        indexFails = 0
        indexCheckedAt = System.currentTimeMillis()
        synchronized(lock) {
            mem.clear()
            tileBad.clear()
            for ((id, ways) in tiles) mem[id] = Tile(ways)
        }
        builtArea = null
        buildingKey = null
        disk = Disk(0, 0L, 0, 0L)
        diskAt = SystemClock.elapsedRealtime().coerceAtLeast(1L)
    }

    /** Para os testes: marca um quadradinho como falho agora. */
    internal fun markBadForTest(id: Int) = markBad(id, TILE_FAIL_WAIT_MS)

    /** Para os testes: espera as threads do mapa terminarem o que já foi pedido. */
    internal fun awaitForTest() {
        for (ex in listOf(worker, builder, prefetcher)) {
            try { ex.submit(Runnable {}).get(10, TimeUnit.SECONDS) } catch (e: Exception) { }
        }
    }

    /** Para os testes: o índice na memória agora. */
    internal fun indexForTest(): Index? = index
}
