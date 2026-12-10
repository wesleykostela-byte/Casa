package com.wesley.carhome

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Voz embutida no app: roda dentro da central, sem internet e sem instalar nada.
 * Usa o sherpa-onnx (código aberto) com uma voz Piper em português do Brasil,
 * que vem dentro do APK (pasta assets/voz).
 */
object LocalTts {
    private const val ASSET_DIR = "voz"
    private const val VERSION = "1"

    private val exec = Executors.newSingleThreadExecutor()
    private val epoch = AtomicInteger(0)
    private var engine: OfflineTts? = null
    @Volatile private var track: AudioTrack? = null

    @Volatile var ready = false
        private set
    @Volatile var state = "Voz embutida: ainda não carregada."
        private set

    /** Carrega a voz em segundo plano (na primeira vez copia os arquivos; leva alguns segundos). */
    fun prepare(ctx: Context) {
        val app = ctx.applicationContext
        exec.execute { ensure(app) }
    }

    fun speak(ctx: Context, text: String, flush: Boolean, onDone: () -> Unit) {
        val app = ctx.applicationContext
        if (flush) stop()
        val mine = epoch.get()
        exec.execute {
            if (!ensure(app)) { onDone(); return@execute }
            val focus = requestFocus(app)
            try {
                var seconds = 0f
                val started = System.currentTimeMillis()
                for (part in split(text)) {
                    if (epoch.get() != mine) return@execute
                    val audio = engine!!.generate(text = part, sid = 0, speed = 1.0f)
                    if (epoch.get() != mine) return@execute
                    if (audio.sampleRate > 0) seconds += audio.samples.size.toFloat() / audio.sampleRate
                    play(audio.samples, audio.sampleRate, mine)
                }
                val took = (System.currentTimeMillis() - started) / 1000f
                state = if (seconds > 0f)
                    "Voz embutida: falou %.1f s de áudio (levou %.1f s no total).".format(seconds, took)
                else "Voz embutida: o motor não gerou áudio para esse texto."
            } catch (e: Throwable) {
                state = "A voz embutida falhou ao falar: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                focus?.let { abandonFocus(app, it) }
            }
            if (epoch.get() == mine) onDone()
        }
    }

    /** Interrompe o que estiver falando e descarta o que estava na fila. */
    fun stop() {
        epoch.incrementAndGet()
        try { track?.pause(); track?.flush() } catch (e: Exception) { }
    }

    /** Pede a vez no som do carro (abaixa a música enquanto fala). */
    private fun requestFocus(ctx: Context): AudioFocusRequest? = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        am.requestAudioFocus(req)
        req
    } catch (e: Throwable) {
        null
    }

    private fun abandonFocus(ctx: Context, req: AudioFocusRequest) {
        try { (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(req) } catch (e: Throwable) { }
    }

    private fun ensure(ctx: Context): Boolean {
        if (engine != null) return true
        return try {
            state = "Voz embutida: preparando (só na primeira vez demora)..."
            val dir = File(ctx.filesDir, ASSET_DIR)
            val marker = File(dir, ".versao")
            if (!marker.exists() || marker.readText() != VERSION) {
                dir.deleteRecursively()
                copyAssets(ctx, ASSET_DIR, dir)
                marker.writeText(VERSION)
            }
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = File(dir, "modelo.onnx").absolutePath,
                        tokens = File(dir, "tokens.txt").absolutePath,
                        dataDir = File(dir, "espeak-ng-data").absolutePath,
                    ),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
            )
            engine = OfflineTts(config = config)
            ready = true
            state = "Voz embutida pronta."
            true
        } catch (e: Throwable) {
            ready = false
            state = "A voz embutida não carregou: ${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    private fun copyAssets(ctx: Context, path: String, out: File) {
        val children = ctx.assets.list(path) ?: emptyArray()
        if (children.isEmpty()) {
            out.parentFile?.mkdirs()
            ctx.assets.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
        } else {
            out.mkdirs()
            for (child in children) copyAssets(ctx, "$path/$child", File(out, child))
        }
    }

    /** Fala frase por frase, para o som começar logo em respostas longas. */
    private fun split(text: String): List<String> {
        val clean = text.replace(Regex("[*_#`]"), "").replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        val parts = clean.split(Regex("(?<=[.!?;:])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        return parts.ifEmpty { listOf(clean) }
    }

    private fun play(samples: FloatArray, sampleRate: Int, mine: Int) {
        if (samples.isEmpty()) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(sampleRate)   // ~0,25 s
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .build()
        track = t
        try {
            t.play()
            var offset = 0
            val chunk = sampleRate / 5
            while (offset < samples.size && epoch.get() == mine) {
                val n = minOf(chunk, samples.size - offset)
                val written = t.write(samples, offset, n, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            if (epoch.get() == mine) {
                // espera o que ainda está no buffer terminar de tocar
                t.stop()
                var waited = 0
                while (t.playbackHeadPosition < offset && waited < 3000 && epoch.get() == mine) {
                    Thread.sleep(20)
                    waited += 20
                }
            }
        } finally {
            track = null
            try { t.release() } catch (e: Exception) { }
        }
    }
}
