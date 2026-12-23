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

    /**
     * As linhas da voz com prioridade acima dos apps comuns: a central vive sobrecarregada (12/12, 21:30: o app de
     * radar com 51% do processador, as câmeras com uns 80%, o Waze com 39%), e a voz levava de 3 a 10 s para começar.
     * A que gera o som fica em -8 (os ajudantes de cálculo do motor de voz nascem nela e herdam a prioridade); a que
     * toca, na prioridade de áudio. Se o sistema não deixar, ficam na normal.
     */
    private fun voiceThread(name: String, priority: Int) = java.util.concurrent.ThreadFactory { r ->
        Thread({
            try { android.os.Process.setThreadPriority(priority) } catch (e: Throwable) { }
            r.run()
        }, name)
    }

    private const val GEN_PRIORITY = -8

    private val exec = Executors.newSingleThreadExecutor(voiceThread("voz-toca", android.os.Process.THREAD_PRIORITY_AUDIO))
    private val epoch = AtomicInteger(0)
    private var engine: OfflineTts? = null
    @Volatile private var track: AudioTrack? = null

    @Volatile var ready = false
        private set
    @Volatile var state = "Voz embutida: ainda não carregada."
        private set

    /**
     * Carrega a voz em segundo plano (na primeira vez copia os arquivos; leva alguns segundos). Carrega na linha
     * que gera o som: a que toca fica livre para as frases já gravadas (veja [FIXED]) enquanto a voz carrega.
     */
    fun prepare(ctx: Context) {
        val app = ctx.applicationContext
        // central abrindo o app ao ligar o carro, com o volante travado: daqui a uns segundos o app é fechado e reaberto
        // para destravar, e a voz carregada agora (uns 3 s de processador, na hora mais carregada) se perderia. Espera o
        // volante voltar, no máximo 12 s; se alguém pedir uma fala antes, ela carrega na hora mesmo assim (v70).
        if (engine == null && KeepAlive.resetLikely(app)) {
            if (waiting) return
            waiting = true
            Thread({
                try {
                    val end = android.os.SystemClock.elapsedRealtime() + 12_000L
                    while (android.os.SystemClock.elapsedRealtime() < end && !WhatsAppSender.isRunning()) Thread.sleep(500)
                    Registro.i("voz", if (WhatsAppSender.isRunning()) "volante já funciona: carregando a voz" else "carregando a voz (o volante ainda não voltou)")
                } catch (e: Throwable) {
                } finally {
                    waiting = false
                    genExec.execute { ensure(app) }
                }
            }, "voz-espera").apply { isDaemon = true }.start()
            return
        }
        genExec.execute { ensure(app) }
    }

    @Volatile private var waiting = false

    /**
     * Carrega a voz daqui a [delayMs], se ela estiver ligada e o volante já funcionar (senão o Jarvis ainda vai fechar e
     * reabrir para destravar, e a voz carregada agora se perderia). Não faz nada se ela já estiver carregada.
     */
    fun warmUpLater(ctx: Context, delayMs: Long) {
        val app = ctx.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                if (engine != null || !Config(app).embeddedVoice) return@postDelayed
                if (!WhatsAppSender.isRunning()) return@postDelayed
                // v106 (auditoria EST-07): com o carro desligado (o "destravar" com o carro parado), não carrega a voz
                if (CarNow.latest()?.on == false) return@postDelayed
                Registro.i("voz", "carregando a voz antes do primeiro pedido (o volante já funciona)")
                prepare(app)
            } catch (e: Throwable) { }
        }, delayMs)
    }

    private val genExec = Executors.newSingleThreadExecutor(voiceThread("voz-gera", GEN_PRIORITY))

    private const val END_TEXT = "\u0000fim"

    /** Fala que recebe as frases aos poucos (enquanto o Claude ainda escreve). */
    class Stream internal constructor() {
        internal val texts = java.util.concurrent.LinkedBlockingQueue<String>()
        fun add(text: String) { if (text.isNotBlank()) texts.put(text) }
        fun end() { texts.put(END_TEXT) }
    }

    /** Um pedaço de fala pronto para tocar. */
    internal class Clip(val rate: Int, val samples: FloatArray)

    private val END_CLIP = Clip(0, FloatArray(0))

    /**
     * Frases fixas do app (as perguntas do portão e as respostas curtas): geradas uma vez, guardadas no aparelho e
     * tocadas na hora, sem gerar de novo e sem esperar a voz carregar (ao ligar o carro, a voz leva uns 3 s para
     * carregar e cada frase mais 1 a 2 s para ser gerada).
     */
    val FIXED: Set<String> = setOf(
        GateAuto.ASK_OPEN,
        GateAuto.ASK_CLOSE,
        "Chegando em casa.",
        "O portão pode ter ficado aberto.",
        "Quer que eu feche?",
        "Abrindo o portão.",
        "Fechando o portão.",
        "Fecho assim que ele terminar de abrir.",
        "Tudo bem.",
        // v70: as falas curtas que o app diz sem passar pelo Claude
        "Até mais.",
        "Tudo bem, parei.",
        "Feito.",
        "Pronto.",
        "Não consegui concluir o pedido.",
        "O portão já está fechado.",
        "O portão já está aberto.",
        // v106 (auditoria EST-09): a fala da abertura (gravada, sai na hora, sem gerar com a central sobrecarregada)
        Abertura.LINE,
        // v106: a confirmação do portão pelo sinal de luz
        "Portão acionado.",
        // v127: o pedido para repetir (v126) era gerado na hora: 1 a 2 s a mais até o microfone abrir de novo. "Não entendi.
        // Pode repetir?" toca como duas frases (veja [split])
        "Não entendi.",
        "Pode repetir?",
        "Não ouvi.",
        "Pode falar.",
        // v127: os avisos do portão pelo sinal de luz, que você ouve esperando ele mexer
        GateFlash.SAY_JUST_DONE,
        "Estou sem internet para falar com o portão agora.",
        "Não consegui acionar o portão agora.",
        // v130: os começos dos avisos da rota ("Em 300 metros,") e as viradas sem nome de rua
    ) + FalaRota.GRAVADAS

    // ---------- v130: a voz da rota, sem atraso ----------

    /** Frases da rota geradas antes da hora (só na memória; as mais antigas saem). */
    private val prontas = object : LinkedHashMap<String, Clip>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Clip>): Boolean = size > MAX_PRONTAS
    }
    private const val MAX_PRONTAS = 14
    /** O que falta gerar para a rota, do mais urgente para o menos. */
    private val aFazer = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val fazendo = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Gera [textos] agora, em segundo plano, para tocarem na hora depois: a central leva 1 a 2 s para gerar uma frase, e uma
     * virada não espera. Cada pedido troca a lista do anterior (o carro já passou daquelas viradas).
     */
    fun deixarPronto(ctx: Context, textos: List<String>) {
        val app = ctx.applicationContext
        if (!Config(app).embeddedVoice || !installed(app)) return
        aFazer.clear()
        aFazer.addAll(textos.filter { cached(app, it) == null })
        if (aFazer.isNotEmpty() && fazendo.compareAndSet(false, true)) genExec.execute { umaPronta(app) }
    }

    /** Gera uma e volta para o fim da fila da voz: uma fala pedida enquanto isso passa na frente das que faltam. */
    private fun umaPronta(app: Context) {
        val t = aFazer.poll()
        if (t == null) {
            fazendo.set(false)
            // chegou mais uma lista bem nesta hora
            if (aFazer.isNotEmpty() && fazendo.compareAndSet(false, true)) genExec.execute { umaPronta(app) }
            return
        }
        try {
            if (cached(app, t) == null && ensure(app)) {
                val a = engine!!.generate(text = t, sid = 0, speed = SPEED)
                val clip = Clip(a.sampleRate, a.samples)
                if (t in FIXED) save(app, t, clip) else synchronized(prontas) { prontas[t] = clip }
            }
        } catch (e: Throwable) {
            state = "A voz embutida falhou ao gerar: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            genExec.execute { umaPronta(app) }
        }
    }

    /** Fala [partes] em seguida, na mesma faixa de som: as gravadas e as deixadas prontas tocam na hora. Não corta outra fala. */
    fun speakParts(ctx: Context, partes: List<String>, onDone: () -> Unit) {
        val app = ctx.applicationContext
        val tem = partes.map { cached(app, it) }
        if (tem.isNotEmpty() && tem.all { it != null }) {
            val mine = epoch.get()
            val queue = java.util.concurrent.LinkedBlockingQueue<Clip>()
            tem.forEach { queue.put(it!!) }
            queue.put(END_CLIP)
            exec.execute { play(app, mine, queue, onDone, recorded = true) }
            return
        }
        val st = stream(app, flush = false, onDone)
        for (p in partes) st.add(p)
        st.end()
    }

    /** Fala o texto inteiro sem pausas entre as frases. */
    fun speak(ctx: Context, text: String, flush: Boolean, onDone: () -> Unit) {
        val app = ctx.applicationContext
        val parts = split(text)
        // tudo gravado: toca direto, sem passar pela voz
        val recorded = parts.map { cached(app, it) }
        if (recorded.isNotEmpty() && recorded.all { it != null }) {
            if (flush) stop()
            val mine = epoch.get()
            val queue = java.util.concurrent.LinkedBlockingQueue<Clip>()
            recorded.forEach { queue.put(it!!) }
            queue.put(END_CLIP)
            exec.execute { play(app, mine, queue, onDone, recorded = true) }
            return
        }
        val st = stream(app, flush, onDone)
        for (part in parts) st.add(part)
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
        val queue = java.util.concurrent.LinkedBlockingQueue<Clip>()
        genExec.execute {
            // quanto a geração levou, para o registro: acima de 1x o tempo da fala, o som para no meio esperando
            var genMs = 0L
            var genSamples = 0L
            var genRate = 0
            var pieces = 0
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
                        var clip = cached(app, part)
                        if (clip == null) {
                            if (!ensure(app)) break@loop
                            val t0 = android.os.SystemClock.elapsedRealtime()
                            val audio = engine!!.generate(text = part, sid = 0, speed = SPEED)
                            genMs += android.os.SystemClock.elapsedRealtime() - t0
                            genSamples += audio.samples.size
                            genRate = audio.sampleRate
                            pieces++
                            clip = Clip(audio.sampleRate, audio.samples)
                            if (part in FIXED) save(app, part, clip)
                        }
                        queue.put(clip)
                    }
                }
            } catch (e: Throwable) {
                state = "A voz embutida falhou ao gerar: ${e.javaClass.simpleName}: ${e.message}"
            } finally {
                queue.put(END_CLIP)
                if (pieces > 0 && genRate > 0 && genSamples > 0) {
                    val speech = genSamples.toFloat() / genRate
                    Registro.i(
                        "voz",
                        "gerou %.1f s de fala em %.1f s (gerar levou %.1fx o tempo da fala; %d pedaço%s)".format(
                            speech, genMs / 1000f, genMs / 1000f / speech, pieces, if (pieces == 1) "" else "s",
                        ),
                    )
                }
            }
        }
        exec.execute { play(app, mine, queue, onDone, recorded = false) }
        return st
    }

    /** Toca o que chegar em [queue] até o fim e chama [onDone] (também quando não houve som). */
    private fun play(app: Context, mine: Int, queue: java.util.concurrent.LinkedBlockingQueue<Clip>, onDone: () -> Unit, recorded: Boolean) {
        val snd = sound(app)
        val focus = requestFocus(app, snd)
        var t: AudioTrack? = null
        val asked = System.currentTimeMillis()
        try {
            var first: Clip? = null
            while (first == null && epoch.get() == mine) first = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (first != null && first !== END_CLIP && epoch.get() == mine) {
                val rate = first.rate
                val track0 = newTrack(rate, snd.usage)
                t = track0
                track = track0
                track0.play()
                val firstSoundMs = System.currentTimeMillis() - asked
                var total = 0L
                var next: Clip? = first
                while (epoch.get() == mine) {
                    val c = next ?: queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                    next = null
                    if (c == null) continue
                    if (c === END_CLIP) break
                    total += write(track0, c, snd.gain, mine)
                }
                if (epoch.get() == mine) {
                    // o que ainda falta tocar no buffer, medido ANTES do stop(): o stop() zera a posição. Até a v59 a
                    // conta era depois do stop() e a espera ia sempre até o limite de 4 s: a janelinha só começava a
                    // ouvir uns 4 s depois de a pergunta acabar (registro de 11/12: "Quer que eu abra o portão?"
                    // ocupava o som por 6 a 7 s).
                    val played = track0.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val leftMs = ((total - played).coerceAtLeast(0L) * 1000L / rate) + 150L
                    track0.stop()
                    var waited = 0L
                    while (waited < leftMs.coerceAtMost(4_000L) && epoch.get() == mine) {
                        Thread.sleep(20)
                        waited += 20
                    }
                    val took = (System.currentTimeMillis() - asked) / 1000f
                    state = "Voz embutida: falou %.1f s de áudio (levou %.1f s).".format(total.toFloat() / rate, took)
                    Registro.i(
                        "voz",
                        "falou %.1f s em %.1f s (primeiro som em %.1f s%s)".format(
                            total.toFloat() / rate, took, firstSoundMs / 1000f, if (recorded) ", frase gravada" else "",
                        ),
                    )
                }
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

    private fun write(t: AudioTrack, c: Clip, gain: Float, mine: Int): Int {
        val pcm = ShortArray(c.samples.size) { i -> (limit(c.samples[i] * gain) * Short.MAX_VALUE).toInt().toShort() }
        val chunk = maxOf(1, c.rate / 5)
        var off = 0
        while (off < pcm.size && epoch.get() == mine) {
            val n = t.write(pcm, off, minOf(chunk, pcm.size - off))
            if (n <= 0) break
            off += n
        }
        return off
    }

    // ---------- frases gravadas ----------

    private val clips = java.util.concurrent.ConcurrentHashMap<String, Clip>()
    @Volatile private var prewarmStarted = false

    private fun cacheFile(app: Context, text: String): File {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        val hex = md.digest("$VERSION|$SPEED|$text".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return File(File(app.filesDir, "voz-frases"), "$hex.pcm")
    }

    /** v107: a frase fixa [text] já está gravada (toca sem carregar a voz)? Não lê o arquivo, só vê se ele existe. */
    fun recorded(ctx: Context, text: String): Boolean =
        text in FIXED && (clips.containsKey(text) || try { cacheFile(ctx.applicationContext, text).exists() } catch (e: Throwable) { false })

    /** A frase fixa já gravada, ou null (frase que não é fixa, ou ainda não gravada). */
    internal fun cached(app: Context, text: String): Clip? {
        if (text !in FIXED) return synchronized(prontas) { prontas[text] }
        clips[text]?.let { return it }
        val f = cacheFile(app, text)
        if (!f.exists()) return null
        return try {
            java.io.DataInputStream(f.inputStream().buffered()).use { inp ->
                val rate = inp.readInt()
                val n = inp.readInt()
                if (rate <= 0 || n <= 0 || n > 30 * rate) return null
                val bytes = ByteArray(n * 4)
                inp.readFully(bytes)
                val samples = FloatArray(n)
                java.nio.ByteBuffer.wrap(bytes).asFloatBuffer().get(samples)
                Clip(rate, samples).also { clips[text] = it }
            }
        } catch (e: Exception) {
            null
        }
    }

    internal fun save(app: Context, text: String, clip: Clip) {
        try {
            val f = cacheFile(app, text)
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            java.io.DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeInt(clip.rate)
                out.writeInt(clip.samples.size)
                val bb = java.nio.ByteBuffer.allocate(clip.samples.size * 4)
                bb.asFloatBuffer().put(clip.samples)
                out.write(bb.array())
            }
            if (tmp.renameTo(f)) clips[text] = clip
        } catch (e: Exception) { }
    }

    /**
     * Grava as frases fixas que faltam, uma por vez, 1 minuto depois de a voz carregar e só sem estar falando
     * (para não atrasar uma fala de verdade). Fica guardado: só refaz se a voz ou a velocidade mudarem.
     */
    private fun prewarmLater(app: Context) {
        if (prewarmStarted) return
        prewarmStarted = true
        Thread({
            try {
                Thread.sleep(60_000L)
                var made = 0
                for (text in FIXED) {
                    if (cached(app, text) != null) continue
                    var w = 0
                    while (track != null && w < 60_000) { Thread.sleep(500); w += 500 }
                    val done = java.util.concurrent.CountDownLatch(1)
                    genExec.execute {
                        try {
                            if (ensure(app)) {
                                val a = engine!!.generate(text = text, sid = 0, speed = SPEED)
                                save(app, text, Clip(a.sampleRate, a.samples))
                                made++
                            }
                        } catch (e: Throwable) {
                        } finally {
                            done.countDown()
                        }
                    }
                    done.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    Thread.sleep(1_500L)
                }
                if (made > 0) Registro.i("voz", "frases fixas gravadas: $made (tocam na hora daqui em diante)")
            } catch (e: Throwable) { }
        }, "voz-frases").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    /** Velocidade da fala (1.0 = normal). Um pouco mais rápida soa mais natural no carro. */
    private const val SPEED = 1.12f

    /** Como a voz sai e o que acontece com a música, conforme Configurações > Voz. */
    internal class Sound(val usage: Int, val focusGain: Int, val gain: Float, val label: String)

    @Volatile private var lastSoundLog = ""

    internal fun sound(ctx: Context): Sound {
        val cfg = Config(ctx)
        val (usage, channel) = when (cfg.voiceChannel) {
            "midia" -> AudioAttributes.USAGE_MEDIA to "mídia"
            "assistente" -> AudioAttributes.USAGE_ASSISTANT to "assistente"
            else -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to "navegação"
        }
        val pause = cfg.musicWhileSpeaking == "pausar"
        val focus = if (pause) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        return Sound(usage, focus, cfg.voiceGainPct / 100f, "canal $channel, música ${if (pause) "pausa" else "baixa"}, volume ${cfg.voiceGainPct}%")
    }

    /** Limitador suave: acima de 90% do máximo, comprime em vez de estourar (para o volume acima de 100%). */
    private fun limit(x: Float): Float {
        val a = kotlin.math.abs(x)
        if (a <= 0.9f) return x
        val y = 0.9f + 0.1f * kotlin.math.tanh((a - 0.9f) / 0.1f)
        return if (x < 0f) -y else y
    }

    private fun newTrack(sampleRate: Int, usage: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var bytes = maxOf(if (min > 0) min else 0, sampleRate)
        if (bytes % 2 != 0) bytes += 1
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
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

    /**
     * v117 (segunda auditoria, USO2-06): a voz já está no aparelho (copiada de um APK antigo ou baixada)? Sem ela a fala
     * sairia muda; a tela avisa e mostra a resposta escrita enquanto a voz baixa.
     */
    fun installed(ctx: Context): Boolean = try {
        val marker = File(File(ctx.filesDir, ASSET_DIR), ".versao")
        (marker.exists() && marker.readText() == VERSION) || hasAssets(ctx)
    } catch (e: Exception) {
        false
    }

    /** Interrompe o que estiver falando e descarta o que estava na fila. */
    fun stop() {
        epoch.incrementAndGet()
        try { track?.pause(); track?.flush() } catch (e: Exception) { }
    }

    /**
     * Pede a vez no som do carro: com "baixar", a música abaixa enquanto a voz fala (como o Waze faz);
     * com "pausar", a música para e volta depois.
     */
    private fun requestFocus(ctx: Context, snd: Sound): AudioFocusRequest? = try {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = AudioFocusRequest.Builder(snd.focusGain)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(snd.usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        val r = am.requestAudioFocus(req)
        val line = "${snd.label}; foco ${if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "concedido" else "negado ($r)"}"
        if (line != lastSoundLog) {
            lastSoundLog = line
            Registro.i("voz", line)
        }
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
            // v111 (auditoria COD-06): a voz não vem mais dentro do APK. Vale a que já foi copiada no aparelho (a mesma voz,
            // versão [VERSION]); um APK antigo, com a voz dentro, ainda copia; sem nenhuma das duas, baixa uma vez ([VozBaixar])
            val inApk = hasAssets(ctx)
            if (!marker.exists() || marker.readText() != VERSION) {
                if (inApk) {
                    dir.deleteRecursively()
                    copyAssets(ctx, ASSET_DIR, dir)
                    marker.writeText(VERSION)
                } else {
                    val app = ctx.applicationContext
                    state = "Voz embutida: baixando a voz (uma vez só, ${VozBaixar.BYTES / 1_000_000} MB)..."
                    VozBaixar.start(app, dir, VERSION) { ok -> if (ok) genExec.execute { ensure(app) } }
                    return false
                }
            }
            val model = File(dir, "modelo.onnx")
            val tokens = File(dir, "tokens.txt")
            val data = File(dir, "espeak-ng-data")
            val dataFiles = data.walkTopDown().count { it.isFile }
            val files = "modelo ${model.length() / 1_000_000} MB, tokens ${tokens.length()} bytes, " +
                "dados $dataFiles arquivos" + (if (File(data, "phontab").exists()) "" else " (FALTA phontab)") +
                (if (File(data, "pt_dict").exists()) "" else " (FALTA pt_dict)")

            // 1ª tentativa: tudo por caminho de arquivo. 2ª (só com a voz dentro do APK): modelo lido direto do APK.
            val attempts = listOf<Pair<String, () -> OfflineTts>>(
                "arquivos" to {
                    OfflineTts(config = config(model.absolutePath, tokens.absolutePath, data.absolutePath))
                },
            ) + (if (!inApk) emptyList() else listOf<Pair<String, () -> OfflineTts>>(
                "apk" to {
                    OfflineTts(
                        assetManager = ctx.assets,
                        config = config("$ASSET_DIR/modelo.onnx", "$ASSET_DIR/tokens.txt", data.absolutePath),
                    )
                },
            ))
            val notes = StringBuilder()
            for ((name, build) in attempts) {
                try {
                    val candidate = build()
                    val probe = candidate.generate(text = "Olá.", sid = 0, speed = 1.0f)
                    if (probe.samples.isNotEmpty()) {
                        engine = candidate
                        ready = true
                        val prio = try { android.os.Process.getThreadPriority(android.os.Process.myTid()) } catch (e: Throwable) { 0 }
                        state = "Voz embutida pronta (modo $name, ${probe.sampleRate} Hz, prioridade $prio)."
                        Registro.i("voz", state)
                        prewarmLater(ctx.applicationContext)
                        return true
                    }
                    notes.append("modo $name: carregou mas não gerou áudio; ")
                } catch (e: Throwable) {
                    notes.append("modo $name: ${e.javaClass.simpleName}: ${e.message}; ")
                }
            }
            ready = false
            state = "A voz embutida não funcionou nesta central. $notes| $files | registro: ${nativeLog()}"
            Registro.w("voz", state)
            false
        } catch (e: Throwable) {
            ready = false
            state = "A voz embutida não carregou: ${e.javaClass.simpleName}: ${e.message}"
            Registro.e("voz", "a voz embutida não carregou", e)
            false
        }
    }

    private fun config(model: String, tokens: String, dataDir: String) = OfflineTtsConfig(
        model = OfflineTtsModelConfig(
            vits = OfflineTtsVitsModelConfig(model = model, tokens = tokens, dataDir = dataDir),
            numThreads = 4,
            debug = false,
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

    /** A voz veio dentro do APK (versões até a 110, ou compilado em casa com a voz)? */
    private fun hasAssets(ctx: Context): Boolean = try {
        ctx.assets.list(ASSET_DIR)?.contains("modelo.onnx") == true
    } catch (e: Exception) {
        false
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

    /**
     * A fala em pedaços, para o som começar logo e não parar no meio. O primeiro pedaço é curto: a primeira frase, se
     * tiver até [FIRST_MAX] letras, ou o trecho dela até uma vírgula (12/12: uma resposta de uma frase só, com 5 s de
     * fala, levou 7,5 s para começar, porque a frase inteira era gerada antes do primeiro som). O segundo vai
     * sozinho; os outros juntam frases curtas até [CHUNK_MAX] letras, e frases longas são cortadas nas vírgulas, para
     * cada pedaço ficar pronto antes de o anterior acabar de tocar.
     */
    internal fun split(text: String): List<String> {
        val clean = text.replace(Regex("[*_#`]"), "").replace(Regex("\\s*\\n\\s*"), ". ").replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        val sentences = clean.split(Regex("(?<=[.!?;:])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val pieces = mutableListOf<String>()
        for (sentence in sentences) pieces += cutAtCommas(sentence, if (pieces.isEmpty()) FIRST_MAX else CHUNK_MAX)
        // junta pedaços curtos, a partir do terceiro; os dois primeiros ficam sozinhos para começar logo
        val out = mutableListOf<String>()
        for (p in pieces) {
            if (out.size >= 3 && out.last().length + 1 + p.length <= CHUNK_MAX) out[out.size - 1] = out.last() + " " + p
            else out.add(p)
        }
        return out.ifEmpty { listOf(clean) }
    }

    /** Corta uma frase longa nas vírgulas: o primeiro trecho até [firstMax] letras, os outros até [CHUNK_MAX]. */
    private fun cutAtCommas(sentence: String, firstMax: Int): List<String> {
        if (sentence.length <= firstMax) return listOf(sentence)
        val parts = sentence.split(Regex("(?<=,)\\s+"))
        if (parts.size == 1) return listOf(sentence)
        val out = mutableListOf<String>()
        var cur = ""
        for (p in parts) {
            val max = if (out.isEmpty()) firstMax else CHUNK_MAX
            cur = if (cur.isEmpty()) {
                p
            } else if (cur.length + 1 + p.length > max) {
                out += cur
                p
            } else {
                "$cur $p"
            }
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** O primeiro pedaço: uns 3 s de fala. */
    private const val FIRST_MAX = 60

    /** Os outros: uns 5 a 6 s de fala. */
    private const val CHUNK_MAX = 110
}
