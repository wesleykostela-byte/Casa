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
    private const val VERSION = "3"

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

    private val genExec = Executors.newSingleThreadExecutor()
    private val END = FloatArray(0)

    private const val END_TEXT = "\u0000fim"

    /** Fala que recebe as frases aos poucos (enquanto o Claude ainda escreve). */
    class Stream internal constructor() {
        internal val texts = java.util.concurrent.LinkedBlockingQueue<String>()
        fun add(text: String) { if (text.isNotBlank()) texts.put(text) }
        fun end() { texts.put(END_TEXT) }
    }

    /** Fala o texto inteiro sem pausas entre as frases. */
    fun speak(ctx: Context, text: String, flush: Boolean, onDone: () -> Unit) {
        val st = stream(ctx, flush, onDone)
        for (part in split(text)) st.add(part)
        st.end()
    }

    /**
     * Abre uma fala em fluxo: cada frase recebida já é gerada e tocada, enquanto as próximas
     * ainda estão chegando. Tudo sai pela mesma faixa de áudio, sem pausas.
     */
    fun stream(ctx: Context, flush: Boolean, onDone: () -> Unit): Stream {
        val app = ctx.applicationContext
        if (flush) stop()
        val mine = epoch.get()
        val st = Stream()
        exec.execute {
            if (!ensure(app)) { onDone(); return@execute }
            val queue = java.util.concurrent.LinkedBlockingQueue<FloatArray>()
            var rate = 0
            val firstReady = java.util.concurrent.CountDownLatch(1)
            genExec.execute {
                try {
                    var waited = 0
                    loop@ while (epoch.get() == mine) {
                        val text = st.texts.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                        if (text == null) {
                            waited += 200
                            if (waited > 120_000) break@loop
                            continue@loop
                        }
                        waited = 0
                        if (text == END_TEXT) break@loop
                        for (part in split(text)) {
                            if (epoch.get() != mine) break@loop
                            val audio = engine!!.generate(text = part, sid = 0, speed = SPEED)
                            if (rate == 0) { rate = audio.sampleRate; firstReady.countDown() }
                            queue.put(audio.samples)
                        }
                    }
                } catch (e: Throwable) {
                    state = "A voz embutida falhou ao gerar: ${e.javaClass.simpleName}: ${e.message}"
                } finally {
                    firstReady.countDown()
                    queue.put(END)
                }
            }
            val focus = requestFocus(app)
            var t: AudioTrack? = null
            try {
                firstReady.await()
                if (rate <= 0 || epoch.get() != mine) return@execute
                t = newTrack(rate)
                track = t
                t.play()
                var total = 0
                val started = System.currentTimeMillis()
                while (epoch.get() == mine) {
                    val samples = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (samples === END) break
                    val pcm = ShortArray(samples.size) { i -> (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort() }
                    var off = 0
                    while (off < pcm.size && epoch.get() == mine) {
                        val n = t.write(pcm, off, minOf(rate / 5, pcm.size - off))
                        if (n <= 0) break
                        off += n
                    }
                    total += off
                }
                if (epoch.get() == mine) {
                    t.stop()
                    var waited = 0
                    while (t.playbackHeadPosition < total && waited < 4000 && epoch.get() == mine) {
                        Thread.sleep(20); waited += 20
                    }
                    val took = (System.currentTimeMillis() - started) / 1000f
                    state = "Voz embutida: falou %.1f s de áudio (levou %.1f s).".format(total.toFloat() / rate, took)
                }
            } catch (e: Throwable) {
                state = "A voz embutida falhou ao falar: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                track = null
                try { t?.release() } catch (e: Exception) { }
                focus?.let { abandonFocus(app, it) }
            }
            if (epoch.get() == mine) onDone()
        }
        return st
    }

    /** Velocidade da fala (1.0 = normal). Um pouco mais rápida soa mais natural no carro. */
    private const val SPEED = 1.12f

    private fun newTrack(sampleRate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var bytes = maxOf(if (min > 0) min else 0, sampleRate)
        if (bytes % 2 != 0) bytes += 1
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bytes)
            .build()
    }

    /** true enquanto está falando. */
    fun speaking(): Boolean = track != null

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
            val model = File(dir, "modelo.onnx")
            val tokens = File(dir, "tokens.txt")
            val data = File(dir, "espeak-ng-data")
            val dataFiles = data.walkTopDown().count { it.isFile }
            val files = "modelo ${model.length() / 1_000_000} MB, tokens ${tokens.length()} bytes, " +
                "dados $dataFiles arquivos" + (if (File(data, "phontab").exists()) "" else " (FALTA phontab)") +
                (if (File(data, "pt_dict").exists()) "" else " (FALTA pt_dict)")

            // 1ª tentativa: tudo por caminho de arquivo. 2ª: modelo lido direto do APK.
            val attempts = listOf<Pair<String, () -> OfflineTts>>(
                "arquivos" to {
                    OfflineTts(config = config(model.absolutePath, tokens.absolutePath, data.absolutePath))
                },
                "apk" to {
                    OfflineTts(
                        assetManager = ctx.assets,
                        config = config("$ASSET_DIR/modelo.onnx", "$ASSET_DIR/tokens.txt", data.absolutePath),
                    )
                },
            )
            val notes = StringBuilder()
            for ((name, build) in attempts) {
                try {
                    val candidate = build()
                    val probe = candidate.generate(text = "Olá.", sid = 0, speed = 1.0f)
                    if (probe.samples.isNotEmpty()) {
                        engine = candidate
                        ready = true
                        state = "Voz embutida pronta (modo $name, ${probe.sampleRate} Hz)."
                        return true
                    }
                    notes.append("modo $name: carregou mas não gerou áudio; ")
                } catch (e: Throwable) {
                    notes.append("modo $name: ${e.javaClass.simpleName}: ${e.message}; ")
                }
            }
            ready = false
            state = "A voz embutida não funcionou nesta central. $notes| $files | registro: ${nativeLog()}"
            false
        } catch (e: Throwable) {
            ready = false
            state = "A voz embutida não carregou: ${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    private fun config(model: String, tokens: String, dataDir: String) = OfflineTtsConfig(
        model = OfflineTtsModelConfig(
            vits = OfflineTtsVitsModelConfig(model = model, tokens = tokens, dataDir = dataDir),
            numThreads = 4,
            debug = true,
            provider = "cpu",
        ),
    )

    /** Últimas mensagens do motor de voz no registro do próprio app (ajuda a achar o erro). */
    private fun nativeLog(): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "600"))
        val lines = p.inputStream.bufferedReader().readLines()
            .filter { l -> listOf("sherpa", "onnx", "espeak", "piper", "vits").any { l.contains(it, ignoreCase = true) } }
            .map { it.substringAfter("): ").substringAfter(": ").take(160) }
            .distinct()
            .takeLast(8)
        if (lines.isEmpty()) "(nada no registro)" else lines.joinToString(" || ")
    } catch (e: Throwable) {
        "(não consegui ler o registro: ${e.message})"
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
        val clean = text.replace(Regex("[*_#`]"), "").replace(Regex("\\s*\\n\\s*"), ". ").replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        val raw = clean.split(Regex("(?<=[.!?;:])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        // junta frases curtas para gerar menos pedaços; a primeira fica sozinha para começar logo
        val out = mutableListOf<String>()
        for (p in raw) {
            if (out.size >= 2 && out.last().length + p.length < 160) out[out.size - 1] = out.last() + " " + p
            else out.add(p)
        }
        return out.ifEmpty { listOf(clean) }
    }

    /**
     * Toca o áudio gerado. Converte para PCM de 16 bits, o formato que toda central aceita,
     * com um buffer de tamanho válido (múltiplo do tamanho de cada amostra).
     */
    private fun play(samples: FloatArray, sampleRate: Int, mine: Int) {
        if (samples.isEmpty() || sampleRate <= 0) return
        val pcm = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        val min = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        // meio segundo de áudio, ou o mínimo do sistema se for maior; sempre par (2 bytes por amostra)
        var bufferBytes = maxOf(if (min > 0) min else 0, sampleRate)
        if (bufferBytes % 2 != 0) bufferBytes += 1
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .build()
        track = t
        try {
            t.play()
            var offset = 0
            val chunk = sampleRate / 5
            while (offset < pcm.size && epoch.get() == mine) {
                val n = minOf(chunk, pcm.size - offset)
                val written = t.write(pcm, offset, n)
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
