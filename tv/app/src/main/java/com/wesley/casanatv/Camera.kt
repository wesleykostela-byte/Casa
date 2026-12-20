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
 */
class Camera(private val ctx: Context, private val tela: VLCVideoLayout, private val aviso: (texto: String?, rodando: Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var mostrou = false

    private val semImagem = Runnable {
        if (!mostrou) aviso("A câmera não respondeu. Confira se ela está ligada e no Wi-Fi de casa (e o login e a senha em Configurar).", false)
    }

    fun tocar(url: String) {
        parar()
        mostrou = false
        aviso("Conectando à câmera…", false)
        val l = LibVLC(ctx, arrayListOf("--rtsp-tcp", "--network-caching=600", "--no-audio", "--drop-late-frames", "--skip-frames"))
        val p = MediaPlayer(l)
        p.attachViews(tela, null, false, false)
        val m = Media(l, Uri.parse(url))
        m.setHWDecoderEnabled(true, false)
        m.addOption(":network-caching=600")
        m.addOption(":rtsp-tcp")
        m.addOption(":no-audio")
        p.media = m
        m.release()
        p.setEventListener { e ->
            main.post {
                when (e.type) {
                    MediaPlayer.Event.Vout -> if (e.voutCount > 0) {
                        mostrou = true
                        aviso(null, true)
                    }
                    MediaPlayer.Event.EncounteredError ->
                        aviso("Não consegui abrir a câmera. Confira o IP, o login e a senha em Configurar.", false)
                    MediaPlayer.Event.EndReached -> aviso("A câmera parou de mandar imagem. Aperte ⏪ para tentar de novo.", false)
                    else -> {}
                }
            }
        }
        p.play()
        lib = l
        player = p
        main.postDelayed(semImagem, 15_000L)
    }

    fun parar() {
        main.removeCallbacks(semImagem)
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
}
