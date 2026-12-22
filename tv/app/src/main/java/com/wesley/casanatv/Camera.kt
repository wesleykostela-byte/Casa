package com.wesley.casanatv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.concurrent.thread

/** O que a tela da câmera recebe: o aviso (null = imagem na tela), se está rodando e o diagnóstico de uma falha. */
typealias AvisoCamera = (texto: String?, rodando: Boolean, diagnostico: String?) -> Unit

/** Um jeito de tocar a câmera (v3: o VLC ou o ExoPlayer, para comparar no Fire TV). */
interface MotorCamera {
    fun tocar(url: String)
    fun parar()
}

/**
 * A base dos dois motores: a linha do tempo de cada tentativa (para o diagnóstico na tela) e a reconexão automática
 * quando a câmera corta a imagem.
 */
abstract class MotorBase(protected val aviso: AvisoCamera, private val nome: String) : MotorCamera {
    protected val main = Handler(Looper.getMainLooper())
    protected var url: String? = null
    protected var mostrou = false
    private var tentativas = 0
    private var inicio = 0L
    private val linha = StringBuilder()

    private val reconectar = Runnable { url?.let { comecar(it) } }
    private val estavel = Runnable { tentativas = 0 }
    private val semImagem = Runnable { if (!mostrou) falhou("nenhuma imagem em 15 s") }

    override fun tocar(url: String) {
        this.url = url
        tentativas = 0
        comecar(url)
    }

    private fun comecar(u: String) {
        soltar()
        mostrou = false
        inicio = SystemClock.elapsedRealtime()
        linha.setLength(0)
        aviso(if (tentativas == 0) "Conectando à câmera… ($nome)" else "Reconectando à câmera… (tentativa ${tentativas + 1}, $nome)", false, null)
        iniciar(u)
        main.removeCallbacks(semImagem)
        main.postDelayed(semImagem, 15_000L)
    }

    /** Anota um passo na linha do tempo ("0,8 s tocando"). */
    protected fun marca(o: String) {
        val s = (SystemClock.elapsedRealtime() - inicio) / 100L / 10.0
        if (linha.isNotEmpty()) linha.append(" · ")
        linha.append(String.format(java.util.Locale("pt", "BR"), "%.1f s %s", s, o))
    }

    protected fun apareceu() {
        if (mostrou) return
        mostrou = true
        marca("imagem")
        main.removeCallbacks(semImagem)
        main.removeCallbacks(estavel)
        main.postDelayed(estavel, 20_000L)
        aviso(null, true, null)
    }

    /** A imagem não veio ou parou: tenta de novo sozinha algumas vezes antes de avisar com o diagnóstico. */
    protected fun falhou(motivo: String) {
        if (url == null) return
        marca("falhou: $motivo")
        main.removeCallbacks(semImagem)
        main.removeCallbacks(estavel)
        main.removeCallbacks(reconectar)
        if (tentativas < MAX_TENTATIVAS) {
            tentativas++
            main.postDelayed(reconectar, 1500L * tentativas)
            aviso("Reconectando à câmera… (tentativa ${tentativas + 1}, $nome)", false, null)
            return
        }
        val tempo = esconder(linha.toString())
        soltar()
        thread(isDaemon = true) {
            val extra = registroExtra()
            main.post {
                if (url == null) return@post
                aviso(
                    "A câmera não está mandando imagem ($nome). Aperte ≡ para tentar outro jeito, ou ⏪ para tentar de novo.",
                    false,
                    "Última tentativa: $tempo" + (if (extra.isNotBlank()) "\n$extra" else ""),
                )
            }
        }
    }

    override fun parar() {
        url = null
        main.removeCallbacks(reconectar)
        main.removeCallbacks(estavel)
        main.removeCallbacks(semImagem)
        soltar()
    }

    protected abstract fun iniciar(u: String)
    protected abstract fun soltar()
    /** Mais detalhes para o diagnóstico (fora da thread da tela). */
    protected open fun registroExtra(): String = ""

    companion object {
        private const val MAX_TENTATIVAS = 2

        /** O login e a senha da câmera nunca aparecem na tela. */
        fun esconder(s: String): String = s.replace(Regex("user=\\S*?(?=[&_]channel)"), "user=***")
    }
}

/**
 * A câmera pela LibVLC (o mesmo motor do VLC, onde o endereço da câmera abriu). v2: a conexão padrão do VLC (sem forçar
 * TCP). v3: o registro do VLC entra no diagnóstico.
 */
class Camera(private val ctx: Context, private val tela: VLCVideoLayout, aviso: AvisoCamera) : MotorBase(aviso, "VLC") {
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null

    override fun iniciar(u: String) {
        val l = LibVLC(ctx, arrayListOf("--no-audio", "-vv"))
        val p = MediaPlayer(l)
        p.attachViews(tela, null, false, false)
        val m = Media(l, Uri.parse(u))
        m.setHWDecoderEnabled(true, false)
        m.addOption(":network-caching=1000")
        m.addOption(":rtsp-frame-buffer-size=1000000")
        m.addOption(":no-audio")
        p.media = m
        m.release()
        p.setEventListener { e ->
            main.post {
                when (e.type) {
                    MediaPlayer.Event.Opening -> marca("abrindo")
                    MediaPlayer.Event.Playing -> marca("tocando")
                    MediaPlayer.Event.Vout -> if (e.voutCount > 0) apareceu()
                    MediaPlayer.Event.EncounteredError -> falhou("erro do VLC")
                    MediaPlayer.Event.EndReached -> falhou("a câmera encerrou a transmissão")
                    else -> {}
                }
            }
        }
        p.play()
        lib = l
        player = p
    }

    override fun soltar() {
        player?.let {
            it.setEventListener(null)
            it.stop()
            it.detachViews()
            it.release()
        }
        player = null
        lib?.release()
        lib = null
    }

    /** As últimas linhas de erro e aviso do VLC (o app pode ler o próprio registro do Android). */
    override fun registroExtra(): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "400", "-v", "brief", "VLC:V", "libvlc:V", "*:S"))
        val linhas = p.inputStream.bufferedReader().readLines()
        p.destroy()
        linhas.filter { l -> CHAVES.any { l.contains(it, ignoreCase = true) } }
            .map { esconder(it).take(150) }
            .distinct().takeLast(8).joinToString("\n")
    } catch (e: Exception) {
        ""
    }

    companion object {
        private val CHAVES = listOf("error", "fail", "warn", "live555", "rtsp", "codec", "unable", "cannot", "timeout", "no data")
    }
}

/**
 * A câmera pelo ExoPlayer (Media3), o player do próprio Android. v12: desenha na [TelaLentes], que põe cada lente na proporção
 * certa (antes a imagem das duas lentes saía esticada na tela toda).
 */
class CameraExo(private val ctx: Context, private val tela: TelaLentes, aviso: AvisoCamera) : MotorBase(aviso, "ExoPlayer") {
    private var player: ExoPlayer? = null

    override fun iniciar(u: String) {
        tela.limpar()
        val p = ExoPlayer.Builder(ctx).build()
        tela.superficie?.let { p.setVideoSurface(it) }
        // a tela pode ficar pronta depois do player (ou ser refeita, na volta do fundo)
        tela.aoMudarSuperficie = { s -> if (player === p) p.setVideoSurface(s) }
        p.volume = 0f
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() = apareceu()

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width <= 0 || videoSize.height <= 0) return
                marca("${videoSize.width}x${videoSize.height}")
                tela.proporcao = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }

            override fun onPlaybackStateChanged(estado: Int) {
                when (estado) {
                    Player.STATE_BUFFERING -> marca("carregando")
                    Player.STATE_READY -> marca("pronto")
                    Player.STATE_ENDED -> falhou("a câmera encerrou a transmissão")
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                var c: Throwable? = error.cause
                val causas = ArrayList<String>()
                while (c != null && causas.size < 3) {
                    causas += c.javaClass.simpleName + (c.message?.let { ": " + it.take(90) } ?: "")
                    c = c.cause
                }
                falhou(error.errorCodeName + if (causas.isEmpty()) "" else " (" + causas.joinToString(" / ") + ")")
            }
        })
        p.setMediaItem(MediaItem.fromUri(u))
        p.prepare()
        p.playWhenReady = true
        player = p
    }

    override fun soltar() {
        tela.aoMudarSuperficie = null
        player?.release()
        player = null
    }
}
