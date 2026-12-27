package com.wesley.casanatv

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * v6: as imagens da câmera sem tela, para o vigia. O vídeo (VLC ou ExoPlayer) desenha numa textura do OpenGL e daqui se
 * lê a imagem no tamanho que precisar (pequena para o detector, 640 de largura para as fotos).
 *
 * O vídeo é decodificado no processador (não no decodificador de vídeo da TV), para não disputar com a Netflix e os outros
 * apps: a imagem leve da câmera (stream 1) é pequena. Sem som. Tudo roda na thread de [h] (a do vigia).
 */
class Quadros(
    private val ctx: Context,
    private val h: Handler,
    /** vlc ou exo */
    val motor: String,
) {
    /** Quantas imagens chegaram e quando chegou a última (o vigia confere se a câmera continua mandando). */
    @Volatile var quadros = 0L
        private set
    @Volatile var ultimoQuadro = 0L
        private set
    /** O player avisou que falhou (null = tudo certo até agora). */
    @Volatile var erro: String? = null
        private set
    /** Largura / altura da imagem da câmera (16:9 até o player dizer outra coisa; a de duas lentes dá uns 0,89). */
    @Volatile var proporcao = 16f / 9f
        private set

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var contexto: EGLContext = EGL14.EGL_NO_CONTEXT
    private var sup: EGLSurface = EGL14.EGL_NO_SURFACE
    private var textura = 0
    private var programa = 0
    private var aPos = -1
    private var aTex = -1
    private var uTx = -1
    private var st: SurfaceTexture? = null
    private var superficie: Surface? = null
    private val matriz = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    private val fbos = HashMap<Long, IntArray>()
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(VERTICES.size * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(VERTICES); position(0) }

    /** v9: a "janela" invisível do VLC já está na proporção da câmera. */
    private var janelaCerta = false

    private var exo: ExoPlayer? = null
    private var ritmo = 1f
    private var lib: LibVLC? = null
    private var vlc: MediaPlayer? = null

    fun iniciar(url: String) {
        prepararGl()
        if (motor == "exo") tocarExo(url) else tocarVlc(url)
    }

    fun parar() {
        soltarPlayer()
        soltarGl()
    }

    /**
     * v18: quanto vídeo já chegou da câmera e ainda não foi mostrado, em milissegundos: é o quanto a imagem está atrasada.
     * null = este motor não diz (o VLC acerta o próprio relógio pelo da câmera e joga fora o que chega tarde).
     */
    fun atrasoMs(): Long? = exo?.totalBufferedDuration

    /** v18: acelera o vídeo enquanto houver sobra (ver [Ritmo]) e devolve o atraso. Chamado pelo vigia a cada passo. */
    fun acertarRitmo(): Long? {
        val p = exo ?: return null
        val atraso = p.totalBufferedDuration
        val v = Ritmo.velocidade(atraso, ritmo)
        if (v != ritmo) {
            ritmo = v
            p.setPlaybackSpeed(v)
        }
        return atraso
    }

    // ---------- OpenGL ----------

    private fun prepararGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(dpy != EGL14.EGL_NO_DISPLAY) { "sem OpenGL (EGL)" }
        val versao = IntArray(2)
        check(EGL14.eglInitialize(dpy, versao, 0, versao, 1)) { "o OpenGL não iniciou" }
        val atributos = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(dpy, atributos, 0, configs, 0, 1, num, 0) && num[0] > 0) { "sem configuração do OpenGL" }
        val config = configs[0] ?: error("sem configuração do OpenGL")
        contexto = EGL14.eglCreateContext(dpy, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(contexto != EGL14.EGL_NO_CONTEXT) { "o contexto do OpenGL não abriu" }
        sup = EGL14.eglCreatePbufferSurface(dpy, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(sup != EGL14.EGL_NO_SURFACE) { "a superfície do OpenGL não abriu" }
        check(EGL14.eglMakeCurrent(dpy, sup, sup, contexto)) { "o OpenGL não ficou pronto" }

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        textura = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textura)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        programa = programa(VERTICE, FRAGMENTO)
        aPos = GLES20.glGetAttribLocation(programa, "aPos")
        aTex = GLES20.glGetAttribLocation(programa, "aTex")
        uTx = GLES20.glGetUniformLocation(programa, "uTx")

        val s = SurfaceTexture(textura)
        s.setDefaultBufferSize(JANELA_L, JANELA_A)
        s.setOnFrameAvailableListener({ chegou() }, h)
        st = s
        superficie = Surface(s)
    }

    /** Cada imagem nova: entrega a anterior de volta ao decodificador e guarda a nova na textura. */
    private fun chegou() {
        val s = st ?: return
        try {
            s.updateTexImage()
            s.getTransformMatrix(matriz)
        } catch (e: Exception) {
            return
        }
        quadros++
        ultimoQuadro = System.currentTimeMillis()
    }

    /**
     * v9: o VLC desenha a imagem inteira dentro da "janela" invisível (com faixas pretas se a proporção for outra) e só
     * sabe o tamanho do vídeo depois de abrir: aqui a janela fica na proporção da câmera. O ExoPlayer avisa sozinho
     * (onVideoSizeChanged). Chamado pelo vigia a cada passo; depois de acertar, não faz mais nada.
     */
    fun conferirProporcao() {
        val p = vlc ?: return
        if (janelaCerta) return
        val t = try {
            p.currentVideoTrack
        } catch (e: Exception) {
            null
        } ?: return
        if (t.width <= 0 || t.height <= 0) return
        val pixel = if (t.sarNum > 0 && t.sarDen > 0) t.sarNum.toFloat() / t.sarDen else 1f
        mudarProporcao(t.width * pixel / t.height)
        val altura = alturaPara(JANELA_L)
        st?.setDefaultBufferSize(JANELA_L, altura)
        p.vlcVout.setWindowSize(JANELA_L, altura)
        janelaCerta = true
    }

    private fun mudarProporcao(p: Float) {
        if (p in 0.4f..4f) proporcao = p
    }

    /** A altura (par) da imagem inteira com [largura] de largura. */
    fun alturaPara(largura: Int): Int = (largura / proporcao).roundToInt().let { it - it % 2 }.coerceIn(120, 1600)

    /**
     * Desenha a imagem atual em [largura] x [altura] e copia para [saida] (RGBA, a primeira linha é a de cima).
     * false = ainda não chegou imagem ou o OpenGL falhou.
     */
    fun ler(largura: Int, altura: Int, saida: ByteBuffer): Boolean {
        if (quadros == 0L || programa == 0) return false
        val fb = fbo(largura, altura)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
        GLES20.glViewport(0, 0, largura, altura)
        GLES20.glUseProgram(programa)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textura)
        GLES20.glUniformMatrix4fv(uTx, 1, false, matriz, 0)
        vertices.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertices)
        GLES20.glEnableVertexAttribArray(aPos)
        vertices.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertices)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        saida.position(0)
        GLES20.glReadPixels(0, 0, largura, altura, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, saida)
        saida.position(0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return GLES20.glGetError() == GLES20.GL_NO_ERROR
    }

    private fun fbo(largura: Int, altura: Int): IntArray {
        val chave = (largura.toLong() shl 32) or altura.toLong()
        fbos[chave]?.let { return it }
        val f = IntArray(1)
        val t = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, largura, altura, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val estado = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(estado == GLES20.GL_FRAMEBUFFER_COMPLETE) { "o OpenGL recusou a imagem de ${largura}x$altura ($estado)" }
        return intArrayOf(f[0], t[0]).also { fbos[chave] = it }
    }

    private fun programa(vs: String, fs: String): Int {
        fun sombra(tipo: Int, fonte: String): Int {
            val s = GLES20.glCreateShader(tipo)
            GLES20.glShaderSource(s, fonte)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(s)
                GLES20.glDeleteShader(s)
                error("o OpenGL não compilou: $log")
            }
            return s
        }
        val v = sombra(GLES20.GL_VERTEX_SHADER, vs)
        val f = sombra(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            error("o OpenGL não ligou o programa: $log")
        }
        return p
    }

    private fun soltarGl() {
        superficie?.release()
        superficie = null
        st?.setOnFrameAvailableListener(null)
        st?.release()
        st = null
        if (dpy != EGL14.EGL_NO_DISPLAY) {
            try {
                for (f in fbos.values) {
                    GLES20.glDeleteFramebuffers(1, intArrayOf(f[0]), 0)
                    GLES20.glDeleteTextures(1, intArrayOf(f[1]), 0)
                }
                if (textura != 0) GLES20.glDeleteTextures(1, intArrayOf(textura), 0)
                if (programa != 0) GLES20.glDeleteProgram(programa)
            } catch (e: Exception) { }
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (sup != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, sup)
            if (contexto != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, contexto)
            EGL14.eglReleaseThread()
            // sem eglTerminate: o mesmo "display" pode estar em uso pela tela do app
        }
        fbos.clear()
        textura = 0
        programa = 0
        sup = EGL14.EGL_NO_SURFACE
        contexto = EGL14.EGL_NO_CONTEXT
        dpy = EGL14.EGL_NO_DISPLAY
    }

    // ---------- os players ----------

    @OptIn(UnstableApi::class)
    private fun tocarExo(url: String) {
        // os decodificadores "só de software" primeiro; se não houver, o do aparelho
        val seletor = MediaCodecSelector { tipo, seguro, tunel ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(tipo, seguro, tunel).sortedBy { if (it.softwareOnly) 0 else 1 }
        }
        val fabrica = DefaultRenderersFactory(ctx).setMediaCodecSelector(seletor).setEnableDecoderFallback(true)
        // v18: começa a tocar com meio segundo guardado (o padrão, 2,5 s e 5 s depois de uma falha, já nasce atrasado)
        val carga = DefaultLoadControl.Builder().setBufferDurationsMs(2_000, 10_000, 500, 1_000).build()
        val p = ExoPlayer.Builder(ctx, fabrica).setLooper(h.looper).setLoadControl(carga).build()
        ritmo = 1f
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        p.volume = 0f
        p.setVideoSurface(superficie)
        p.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    mudarProporcao(videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height)
                }
            }

            override fun onPlaybackStateChanged(estado: Int) {
                if (estado == Player.STATE_ENDED) erro = "a câmera encerrou a transmissão"
            }

            override fun onPlayerError(error: PlaybackException) {
                erro = "ExoPlayer: " + error.errorCodeName + (error.cause?.message?.let { " (" + MotorBase.esconder(it).take(80) + ")" } ?: "")
            }
        })
        p.setMediaItem(MediaItem.fromUri(url))
        p.prepare()
        p.playWhenReady = true
        exo = p
    }

    private fun tocarVlc(url: String) {
        val l = LibVLC(ctx, arrayListOf("--no-audio"))
        val p = MediaPlayer(l)
        val saida = p.vlcVout
        saida.setVideoSurface(superficie, null)
        saida.setWindowSize(JANELA_L, JANELA_A)
        saida.attachViews()
        val m = Media(l, Uri.parse(url))
        m.setHWDecoderEnabled(false, false)
        m.addOption(":network-caching=1000")
        m.addOption(":rtsp-frame-buffer-size=1000000")
        m.addOption(":no-audio")
        p.media = m
        m.release()
        p.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.EncounteredError -> h.post { erro = "erro do VLC" }
                MediaPlayer.Event.EndReached -> h.post { erro = "a câmera encerrou a transmissão" }
                else -> {}
            }
        }
        p.play()
        lib = l
        vlc = p
    }

    private fun soltarPlayer() {
        try {
            exo?.release()
        } catch (e: Exception) { }
        exo = null
        vlc?.let {
            try {
                it.setEventListener(null)
                it.stop()
                it.vlcVout.detachViews()
                it.release()
            } catch (e: Exception) { }
        }
        vlc = null
        try {
            lib?.release()
        } catch (e: Exception) { }
        lib = null
    }

    companion object {
        /** O tamanho da "janela" invisível onde o VLC desenha. */
        private const val JANELA_L = 640
        private const val JANELA_A = 360

        /** O retângulo de cabeça para baixo: assim a leitura do OpenGL já sai com a linha de cima primeiro. */
        private val VERTICES = floatArrayOf(
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
        )

        private const val VERTICE = """
attribute vec4 aPos;
attribute vec4 aTex;
uniform mat4 uTx;
varying vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = (uTx * aTex).xy;
}"""

        private const val FRAGMENTO = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES sTex;
void main() {
    gl_FragColor = texture2D(sTex, vTex);
}"""
    }
}
