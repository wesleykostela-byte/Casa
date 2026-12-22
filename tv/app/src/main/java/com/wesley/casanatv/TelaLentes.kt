package com.wesley.casanatv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * v12: a câmera na TV com cada lente na proporção certa. O player desenha o vídeo numa textura e o OpenGL põe cada lente no
 * seu lugar ([Lentes]): uma na tela toda e a outra na janelinha, ou as duas lado a lado.
 */
@SuppressLint("ViewConstructor")
class TelaLentes(ctx: Context, private val aoFalhar: (String) -> Unit) : GLSurfaceView(ctx), GLSurfaceView.Renderer {
    /** Onde o player desenha (null = a tela ainda não ficou pronta). */
    @Volatile var superficie: Surface? = null
        private set
    /** A superfície ficou pronta ou foi trocada (chamado na thread da tela). */
    var aoMudarSuperficie: ((Surface) -> Unit)? = null
    /** O arranjo mudou (o tamanho do vídeo chegou, a tela mudou): a etiqueta da janelinha acompanha (na thread da tela). */
    var aoMudarArranjo: (() -> Unit)? = null

    @Volatile var modo = Lentes.Modo.GARAGEM
        set(v) {
            field = v
            redesenhar()
        }
    /** Largura / altura do vídeo inteiro (0 = ainda não se sabe: nada aparece). */
    @Volatile var proporcao = 0f
        set(v) {
            if (v == field || v !in 0.3f..4f) return
            field = v
            redesenhar()
        }
    /** O que a etiqueta de cima e a barra de baixo ocupam, e a folga dos lados, em pixels. */
    @Volatile var margem = 0f
    @Volatile var topo = 0f
    @Volatile var rodape = 0f
        set(v) {
            field = v
            redesenhar()
        }

    // só na thread do OpenGL
    private var st: SurfaceTexture? = null
    private var textura = 0
    private var programa = 0
    private var aPos = -1
    private var uTx = -1
    private var uFaixa = -1
    private var uPasso = -1
    private var largura = 0
    private var altura = 0
    private val matriz = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    private val pendentes = AtomicInteger(0)
    @Volatile private var temImagem = false
    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f)); position(0) }

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Uma conexão nova com a câmera: tela preta até a primeira imagem. */
    fun limpar() {
        temImagem = false
        requestRender()
    }

    /** O arranjo de agora, em pixels da tela. */
    fun arranjo(): List<Lentes.Quadro> =
        if (proporcao == 0f) emptyList() else Lentes.arranjo(modo, proporcao, width.toFloat(), height.toFloat(), margem, topo, rodape)

    private fun redesenhar() {
        requestRender()
        post { aoMudarArranjo?.invoke() }
    }

    // ---------- OpenGL ----------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // chamado também quando o OpenGL se perde (o app foi para o fundo): recomeça do zero
        soltar()
        try {
            preparar()
        } catch (e: Exception) {
            programa = 0
            val m = e.message ?: e.javaClass.simpleName
            post { aoFalhar(m) }
            return
        }
        val s = superficie ?: return
        post { if (superficie === s) aoMudarSuperficie?.invoke(s) }
    }

    override fun onSurfaceChanged(gl: GL10?, l: Int, a: Int) {
        largura = l
        altura = a
        post { aoMudarArranjo?.invoke() }
    }

    override fun onDrawFrame(gl: GL10?) {
        val s = st
        if (s != null) {
            // uma leitura por imagem que chegou: assim a fila do decodificador nunca enche
            val n = pendentes.getAndSet(0)
            try {
                repeat(n) { s.updateTexImage() }
                if (n > 0) {
                    s.getTransformMatrix(matriz)
                    temImagem = true
                }
            } catch (e: Exception) { }
        }
        GLES20.glViewport(0, 0, largura, altura)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (!temImagem || programa == 0 || proporcao == 0f) return
        for (q in Lentes.arranjo(modo, proporcao, largura.toFloat(), altura.toFloat(), margem, topo, rodape)) desenhar(q)
    }

    private fun desenhar(q: Lentes.Quadro) {
        val x = q.x.roundToInt()
        val l = q.l.roundToInt().coerceAtLeast(1)
        val a = q.a.roundToInt().coerceAtLeast(1)
        // no OpenGL o zero fica embaixo
        val y = altura - q.y.roundToInt() - a
        if (q.janelinha) {
            val b = (largura / 640f).roundToInt().coerceAtLeast(2)
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glScissor(x - b, y - b, l + b * 2, a + b * 2)
            GLES20.glClearColor(0.82f, 0.87f, 0.93f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }
        GLES20.glViewport(x, y, l, a)
        GLES20.glUseProgram(programa)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textura)
        GLES20.glUniformMatrix4fv(uTx, 1, false, matriz, 0)
        GLES20.glUniform2f(uFaixa, q.v0, q.v1)
        // um quarto de ponto da tela, medido no vídeo: a imagem grande reduzida fica lisa, sem serrilhado
        GLES20.glUniform2f(uPasso, 0.25f / l * abs(matriz[0]), 0.25f * (q.v1 - q.v0) / a * abs(matriz[5]))
        vertices.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun preparar() {
        programa = programa(VERTICE, FRAGMENTO)
        aPos = GLES20.glGetAttribLocation(programa, "aPos")
        uTx = GLES20.glGetUniformLocation(programa, "uTx")
        uFaixa = GLES20.glGetUniformLocation(programa, "uFaixa")
        uPasso = GLES20.glGetUniformLocation(programa, "uPasso")
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        textura = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textura)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        pendentes.set(0)
        temImagem = false
        val s = SurfaceTexture(textura)
        s.setOnFrameAvailableListener {
            pendentes.incrementAndGet()
            requestRender()
        }
        st = s
        superficie = Surface(s)
    }

    private fun programa(vs: String, fs: String): Int {
        fun sombra(tipo: Int, fonte: String): Int {
            val s = GLES20.glCreateShader(tipo)
            GLES20.glShaderSource(s, fonte)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "o OpenGL não compilou: " + GLES20.glGetShaderInfoLog(s).take(120) }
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
        check(ok[0] != 0) { "o OpenGL não ligou o programa: " + GLES20.glGetProgramInfoLog(p).take(120) }
        return p
    }

    private fun soltar() {
        val s = superficie
        superficie = null
        s?.release()
        st?.setOnFrameAvailableListener(null)
        st?.release()
        st = null
        temImagem = false
    }

    /** A tela da câmera fechou (o player já parou): solta a textura junto. */
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        aoMudarSuperficie = null
        aoMudarArranjo = null
        soltar()
    }

    companion object {
        private const val VERTICE = """
attribute vec4 aPos;
uniform mat4 uTx;
uniform vec2 uFaixa;
varying vec2 vTex;
void main() {
    gl_Position = aPos;
    float v = mix(uFaixa.x, uFaixa.y, 0.5 - aPos.y * 0.5);
    vTex = (uTx * vec4(aPos.x * 0.5 + 0.5, 1.0 - v, 0.0, 1.0)).xy;
}"""

        private const val FRAGMENTO = """#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vTex;
uniform vec2 uPasso;
uniform samplerExternalOES sTex;
void main() {
    vec4 c = texture2D(sTex, vTex + vec2(-uPasso.x, -uPasso.y));
    c += texture2D(sTex, vTex + vec2(uPasso.x, -uPasso.y));
    c += texture2D(sTex, vTex + vec2(-uPasso.x, uPasso.y));
    c += texture2D(sTex, vTex + vec2(uPasso.x, uPasso.y));
    gl_FragColor = vec4(c.rgb * 0.25, 1.0);
}"""
    }
}
