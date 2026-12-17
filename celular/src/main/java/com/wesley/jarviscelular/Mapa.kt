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
import android.os.Handler
import android.os.Looper
import android.view.View
import okhttp3.OkHttpClient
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
 * O mapinha de onde o carro está (v104): os quadrados do mapa aberto (OpenStreetMap), escurecidos para combinar com o
 * app, e o carro no meio. Os quadrados ficam guardados no celular (uns poucos por lugar; a regra do OpenStreetMap pede
 * guardar e se identificar). Sem internet, um quadriculado com o carro.
 */
class MapaView(ctx: Context) : View(ctx) {
    private val density = ctx.resources.displayMetrics.density
    private val bg = ctx.getColor(R.color.panel)
    private val line = ctx.getColor(R.color.contorno)
    private val ciano = ctx.getColor(R.color.ciano)
    private val muted = ctx.getColor(R.color.muted)
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        // o mapa claro vira escuro: inverte e puxa para o azul do app
        colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            -0.62f, 0f, 0f, 0f, 190f,
            0f, -0.62f, 0f, 0f, 200f,
            0f, 0f, -0.58f, 0f, 215f,
            0f, 0f, 0f, 1f, 0f,
        )))
    }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val rect = RectF()

    private var lat = 0.0
    private var lon = 0.0
    private var has = false
    private val tiles = HashMap<String, Bitmap>()

    fun show(lat: Double?, lon: Double?) {
        if (lat == null || lon == null) { has = false; invalidate(); return }
        if (has && this.lat == lat && this.lon == lon) return
        this.lat = lat
        this.lon = lon
        has = true
        load()
        invalidate()
    }

    private fun load() {
        val (fx, fy) = tileXY(lat, lon, ZOOM)
        val cx = floor(fx).toInt()
        val cy = floor(fy).toInt()
        for (dx in -1..1) for (dy in -1..1) {
            val x = cx + dx
            val y = cy + dy
            val key = "$ZOOM/$x/$y"
            if (tiles.containsKey(key)) continue
            Tiles.get(context, ZOOM, x, y) { bmp ->
                if (bmp != null) {
                    tiles[key] = bmp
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
            val (fx, fy) = tileXY(lat, lon, ZOOM)
            val size = TILE_DP * density
            val ox = w / 2f - (fx - floor(fx)).toFloat() * size
            val oy = h / 2f - (fy - floor(fy)).toFloat() * size
            val cx = floor(fx).toInt()
            val cy = floor(fy).toInt()
            var drew = 0
            for (dx in -1..1) for (dy in -1..1) {
                val bmp = tiles["$ZOOM/${cx + dx}/${cy + dy}"]
                val left = ox + dx * size
                val top = oy + dy * size
                if (bmp != null) {
                    rect.set(left, top, left + size, top + size)
                    c.drawBitmap(bmp, null, rect, tilePaint)
                    drew++
                }
            }
            if (drew == 0) grid(c, w, h)
            // o carro: um ponto com halo
            p.style = Paint.Style.FILL
            p.color = ciano
            p.alpha = 70
            c.drawCircle(w / 2f, h / 2f, 18f * density, p)
            p.alpha = 255
            c.drawCircle(w / 2f, h / 2f, 7f * density, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2.5f * density
            p.color = 0xFF0E1A2B.toInt()
            c.drawCircle(w / 2f, h / 2f, 7f * density, p)
            // a atribuição que o OpenStreetMap pede
            p.style = Paint.Style.FILL
            p.color = muted
            p.textSize = 10f * density
            p.textAlign = Paint.Align.RIGHT
            c.drawText("© OpenStreetMap", w - 8f * density, h - 8f * density, p)
        } else {
            grid(c, w, h)
            p.style = Paint.Style.FILL
            p.color = muted
            p.textSize = 14f * density
            p.textAlign = Paint.Align.CENTER
            c.drawText("Sem a posição do carro", w / 2f, h / 2f, p)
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
        const val ZOOM = 16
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

/** Os quadrados do mapa: do celular, se já baixados; senão do OpenStreetMap (um de cada vez, identificado). */
object Tiles {
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val http by lazy { OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build() }
    /** Guardados por 30 dias. */
    private const val KEEP_MS = 30L * 24 * 60 * 60_000L

    /** Os testes desligam a internet do mapa (o quadriculado aparece no lugar). */
    @Volatile var enabled = true

    fun get(ctx: Context, z: Int, x: Int, y: Int, done: (Bitmap?) -> Unit) {
        if (!enabled) return
        val dir = File(ctx.cacheDir, "mapa").apply { mkdirs() }
        val f = File(dir, "$z-$x-$y.png")
        io.execute {
            val bmp = try {
                if (!(f.exists() && System.currentTimeMillis() - f.lastModified() < KEEP_MS)) {
                    val req = Request.Builder().url("https://tile.openstreetmap.org/$z/$x/$y.png")
                        .header("User-Agent", "JarvisCelular/1.0 (app pessoal de um carro; github.com/wesleykostela-byte/Casa)")
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.bytes()?.let { f.writeBytes(it) }
                    }
                }
                if (f.exists()) BitmapFactory.decodeFile(f.path) else null
            } catch (e: Exception) {
                if (f.exists()) BitmapFactory.decodeFile(f.path) else null
            }
            main.post { done(bmp) }
        }
    }
}
