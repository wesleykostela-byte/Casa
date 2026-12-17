package com.wesley.jarviscelular

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import okhttp3.Request
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * O mapinha de onde o carro está. v104, pedido do Wesley em 16/12: **satélite**, com os nomes das ruas por cima (as
 * imagens do TomTom, com a chave que o carro passa ao celular pelo Firebase); sem a chave, o mapa aberto
 * (OpenStreetMap) escurecido. Sem internet, um quadriculado com o carro.
 */
class MapaView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val bg = ctx.getColor(R.color.panel)
    private val line = ctx.getColor(R.color.contorno)
    private val ciano = ctx.getColor(R.color.ciano)
    private val muted = ctx.getColor(R.color.muted)
    /** O mapa aberto claro vira escuro: inverte e puxa para o azul do app. */
    private val darkPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            -0.62f, 0f, 0f, 0f, 190f,
            0f, -0.62f, 0f, 0f, 200f,
            0f, 0f, -0.58f, 0f, 215f,
            0f, 0f, 0f, 1f, 0f,
        )))
    }
    private val plainPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()

    private var lat = 0.0
    private var lon = 0.0
    private var has = false
    private var key = ""
    private val tiles = HashMap<String, Bitmap>()
    /** Os quadrados que a posição de agora usa (um quadrado que chega atrasado, de outra posição, fica de fora). */
    private var current: Set<String> = emptySet()

    private val sat: Boolean get() = key.isNotBlank()
    private val zoom: Int get() = if (sat) SAT_ZOOM else OSM_ZOOM

    /** O texto sem a posição ("Sem a posição do carro", ou "Em casa": v106, em casa o carro não manda a posição). */
    private var vazio = "Sem a posição do carro"

    /** Mostra o carro em [lat], [lon]. [tomtomKey] vazio = o mapa aberto em vez do satélite. */
    fun show(lat: Double?, lon: Double?, tomtomKey: String, semPosicao: String = "Sem a posição do carro") {
        val keyChanged = tomtomKey != key
        key = tomtomKey
        vazio = semPosicao
        if (lat == null || lon == null) { has = false; invalidate(); return }
        if (has && !keyChanged && this.lat == lat && this.lon == lon) return
        this.lat = lat
        this.lon = lon
        has = true
        load()
        invalidate()
    }

    private fun load() {
        val z = zoom
        val (fx, fy) = tileXY(lat, lon, z)
        val cx = floor(fx).toInt()
        val cy = floor(fy).toInt()
        val layers = if (sat) listOf(Tiles.SAT, Tiles.LABELS) else listOf(Tiles.OSM)
        // só os quadrados em volta do carro ficam na tela (o carro andando não enche a memória)
        val wanted = HashSet<String>()
        for (dx in -1..1) for (dy in -1..1) for (src in layers) wanted.add("$src/$z/${cx + dx}/${cy + dy}")
        tiles.keys.retainAll(wanted)
        current = wanted
        for (dx in -1..1) for (dy in -1..1) for (src in layers) {
            val k = "$src/$z/${cx + dx}/${cy + dy}"
            if (tiles.containsKey(k)) continue
            Tiles.get(context, src, z, cx + dx, cy + dy, key) { bmp ->
                if (bmp != null && k in current && has) {
                    tiles[k] = bmp
                    invalidate()
                }
            }
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 14f * density
        clip.reset()
        rect.set(0f, 0f, w, h)
        clip.addRoundRect(rect, r, r, Path.Direction.CW)
        c.save()
        c.clipPath(clip)
        c.drawColor(bg)
        if (has) {
            // o carro no meio; os quadrados em volta, na escala da tela
            val z = zoom
            val (fx, fy) = tileXY(lat, lon, z)
            val size = TILE_DP * density
            val ox = w / 2f - (fx - floor(fx)).toFloat() * size
            val oy = h / 2f - (fy - floor(fy)).toFloat() * size
            val cx = floor(fx).toInt()
            val cy = floor(fy).toInt()
            var drew = 0
            val layers = if (sat) listOf(Tiles.SAT, Tiles.LABELS) else listOf(Tiles.OSM)
            for (src in layers) for (dx in -1..1) for (dy in -1..1) {
                val bmp = tiles["$src/$z/${cx + dx}/${cy + dy}"] ?: continue
                val left = ox + dx * size
                val top = oy + dy * size
                rect.set(left, top, left + size, top + size)
                c.drawBitmap(bmp, null, rect, if (src == Tiles.OSM) darkPaint else plainPaint)
                drew++
            }
            if (drew == 0) grid(c, w, h)
            // o carro: um ponto com halo e borda branca (aparece no satélite e no mapa escuro)
            p.style = Paint.Style.FILL
            p.color = ciano
            p.alpha = 80
            c.drawCircle(w / 2f, h / 2f, 18f * density, p)
            p.alpha = 255
            c.drawCircle(w / 2f, h / 2f, 7.5f * density, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.5f * density
            p.color = 0xFFFFFFFF.toInt()
            c.drawCircle(w / 2f, h / 2f, 7.5f * density, p)
            // a atribuição das imagens
            // v106 (auditoria CEL-17): a atribuição que o OpenStreetMap pede
            val credit = if (sat) "© TomTom, Maxar" else "© colaboradores do OpenStreetMap"
            p.style = Paint.Style.FILL
            p.textSize = 10f * density
            p.textAlign = Paint.Align.RIGHT
            p.color = 0xAA0E1A2B.toInt()
            val tw = p.measureText(credit)
            rect.set(w - tw - 14f * density, h - 22f * density, w - 2f * density, h - 2f * density)
            c.drawRoundRect(rect, 6f * density, 6f * density, p)
            p.color = 0xFFDDE6F0.toInt()
            c.drawText(credit, w - 8f * density, h - 8f * density, p)
        } else {
            grid(c, w, h)
            p.style = Paint.Style.FILL
            p.color = muted
            p.textSize = 14f * density
            p.textAlign = Paint.Align.CENTER
            c.drawText(vazio, w / 2f, h / 2f, p)
        }
        c.restore()
    }

    private fun grid(c: Canvas, w: Float, h: Float) {
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f * density
        p.color = line
        val step = 28f * density
        var x = 0f
        while (x < w) { c.drawLine(x, 0f, x, h, p); x += step }
        var y = 0f
        while (y < h) { c.drawLine(0f, y, w, y, p); y += step }
    }

    companion object {
        /** O satélite mais perto (dá para ver as casas); o mapa aberto um pouco mais longe. */
        const val SAT_ZOOM = 17
        const val OSM_ZOOM = 16
        /** Cada quadrado de 256 px aparece com este tamanho (dp). */
        const val TILE_DP = 170f

        /** A posição em quadrados do mapa (Web Mercator), com a fração. */
        fun tileXY(lat: Double, lon: Double, z: Int): Pair<Double, Double> {
            val n = (1 shl z).toDouble()
            val x = (lon + 180.0) / 360.0 * n
            val r = Math.toRadians(lat)
            val y = (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * n
            return x to y
        }
    }
}

/**
 * Os quadrados do mapa. O satélite e os nomes das ruas vêm do TomTom (com a chave; o endereço novo do TomTom fica de
 * reserva) e ficam **só na memória** enquanto o app está aberto (as regras do TomTom: nada de guardar os mapas deles).
 * O mapa aberto vem do OpenStreetMap (identificado, como ele pede) e fica guardado no celular por 30 dias (o
 * OpenStreetMap pede para guardar). A chave nunca vai para nome de arquivo nem para o registro.
 */
object Tiles {
    const val SAT = "sat"
    const val LABELS = "rot"
    const val OSM = "osm"

    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    /** v112 (auditoria COD-18): o mesmo cliente do resto do app ([Conta.http]), com o prazo dos pedaços do mapa. */
    private val http by lazy { Conta.http.newBuilder().connectTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build() }
    /** Guardados por 30 dias. */
    private const val KEEP_MS = 30L * 24 * 60 * 60_000L

    /** Os testes desligam a internet do mapa (o quadriculado aparece no lugar). */
    @Volatile var enabled = true

    /** TomTom: os últimos quadrados, só na memória (cerca de 9 MB). */
    private val mem = android.util.LruCache<String, Bitmap>(36)

    /** Os endereços de um quadrado (o primeiro que responder vale). */
    internal fun urls(src: String, z: Int, x: Int, y: Int, key: String): List<String> {
        val k = Uri.encode(key)
        return when (src) {
            SAT -> listOf(
                "https://api.tomtom.com/map/1/tile/sat/main/$z/$x/$y.jpg?key=$k",
                "https://api.tomtom.com/maps/orbis/map-display/tile/satellite/$z/$x/$y.jpg?key=$k&apiVersion=1",
            )
            LABELS -> listOf("https://api.tomtom.com/map/1/tile/hybrid/main/$z/$x/$y.png?key=$k")
            else -> listOf("https://tile.openstreetmap.org/$z/$x/$y.png")
        }
    }

    fun get(ctx: Context, src: String, z: Int, x: Int, y: Int, key: String, done: (Bitmap?) -> Unit) {
        if (!enabled) return
        val name = "$src-$z-$x-$y"
        if (src != OSM) mem.get(name)?.let { done(it); return }
        io.execute {
            val bmp = try {
                if (src == OSM) osm(ctx, name, z, x, y) else download(src, z, x, y, key)?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
            } catch (e: Exception) { null }
            if (bmp != null && src != OSM) mem.put(name, bmp)
            main.post { done(bmp) }
        }
    }

    /** No máximo tantos quadrados do mapa aberto guardados no celular (v106, auditoria CEL-17). */
    private const val MAX_FILES = 300

    /** O mapa aberto: do celular se baixado há menos de 30 dias; senão da internet (e guarda). */
    private fun osm(ctx: Context, name: String, z: Int, x: Int, y: Int): Bitmap? {
        val dir = File(ctx.cacheDir, "mapa").apply { mkdirs() }
        val f = File(dir, name)
        if (!(f.exists() && System.currentTimeMillis() - f.lastModified() < KEEP_MS)) {
            try {
                download(OSM, z, x, y, "")?.let { bytes ->
                    // v106: grava num arquivo temporário e troca o nome (um app fechado no meio não deixa um quadrado quebrado)
                    val tmp = File(dir, "$name.${Thread.currentThread().id}.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(f)) tmp.delete()
                    trim(dir)
                }
            } catch (e: Exception) {
            }
        }
        return if (f.exists()) BitmapFactory.decodeFile(f.path) else null
    }

    /** Apaga os quadrados de mais de 30 dias e os mais velhos além de [MAX_FILES]. */
    private fun trim(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val now = System.currentTimeMillis()
        files.filter { now - it.lastModified() > KEEP_MS || it.name.endsWith(".tmp") && now - it.lastModified() > 60_000L }.forEach { it.delete() }
        val left = files.filter { it.exists() && !it.name.endsWith(".tmp") }
        if (left.size > MAX_FILES) left.sortedBy { it.lastModified() }.take(left.size - MAX_FILES).forEach { it.delete() }
    }

    /** Baixa um quadrado (o primeiro endereço que responder). */
    private fun download(src: String, z: Int, x: Int, y: Int, key: String): ByteArray? {
        for (u in urls(src, z, x, y, key)) {
            val req = Request.Builder().url(u)
                .header("User-Agent", "JarvisCelular/1.0 (app pessoal de um carro; github.com/wesleykostela-byte/Casa)")
                .build()
            val bytes = try {
                http.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.bytes() else null }
            } catch (e: Exception) { null }
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }
}
