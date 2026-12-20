package com.wesley.casanatv

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * A câmera da garagem ao vivo, pela LibVLC (o mesmo motor do VLC, onde o endereço da câmera abriu). Só roda com a tela
 * da câmera aberta: ao sair, para e solta tudo na hora, para não pesar o Fire TV.
 *
 * v2: igual ao VLC do celular (a conexão padrão, sem forçar TCP) e reconecta sozinha quando a câmera corta a imagem
 * (na v1 aparecia uma imagem e logo "parou de mandar imagem").
 */
class Camera(private val ctx: Context, private val tela: VLCVideoLayout, private val aviso: (texto: String?, rodando: Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var url: String? = null
    private var mostrou = false
    private var tentativas = 0

    private val reconectar = Runnable { url?.let { iniciar(it) } }
    /** Rodou 20 s seguidos: zera as tentativas (um corte mais tarde reconecta de novo). */
    private val estavel = Runnable { tentativas = 0 }
    private val semImagem = Runnable { if (!mostrou) falhou() }

    fun tocar(u: String) {
        url = u
        tentativas = 0
        iniciar(u)
    }

    private fun iniciar(u: String) {
        soltar()
        mostrou = false
        aviso(if (tentativas == 0) "Conectando à câmera…" else "Reconectando à câmera…", false)
        val l = LibVLC(ctx, arrayListOf("--no-audio"))
        val p = MediaPlayer(l)
        p.attachViews(tela, null, false, false)
        val m = Media(l, Uri.parse(u))
        m.setHWDecoderEnabled(true, false)
        m.addOption(":network-caching=1000")
        // os quadros grandes da imagem em alta (a câmera é de vários megapixels) não cabem no buffer padrão do RTSP
        m.addOption(":rtsp-frame-buffer-size=1000000")
        m.addOption(":no-audio")
        p.media = m
        m.release()
        p.setEventListener { e ->
            main.post {
                when (e.type) {
                    MediaPlayer.Event.Vout -> if (e.voutCount > 0 && !mostrou) {
                        mostrou = true
                        main.removeCallbacks(semImagem)
                        main.removeCallbacks(estavel)
                        main.postDelayed(estavel, 20_000L)
                        aviso(null, true)
                    }
                    MediaPlayer.Event.EncounteredError, MediaPlayer.Event.EndReached -> falhou()
                    else -> {}
                }
            }
        }
        p.play()
        lib = l
        player = p
        main.removeCallbacks(semImagem)
        main.postDelayed(semImagem, 15_000L)
    }

    /** A imagem não veio ou parou: tenta de novo sozinha algumas vezes antes de avisar. */
    private fun falhou() {
        if (url == null) return
        main.removeCallbacks(semImagem)
        main.removeCallbacks(estavel)
        main.removeCallbacks(reconectar)
        if (tentativas < MAX_TENTATIVAS) {
            tentativas++
            aviso("Reconectando à câmera…", false)
            main.postDelayed(reconectar, 1500L * tentativas)
        } else {
            soltar()
            aviso("A câmera não está mandando imagem. Aperte ⏪ para tentar de novo, ou ≡ para trocar a qualidade da imagem.", false)
        }
    }

    fun parar() {
        url = null
        main.removeCallbacks(reconectar)
        main.removeCallbacks(estavel)
        main.removeCallbacks(semImagem)
        soltar()
    }

    private fun soltar() {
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

    companion object {
        private const val MAX_TENTATIVAS = 5
    }
}
