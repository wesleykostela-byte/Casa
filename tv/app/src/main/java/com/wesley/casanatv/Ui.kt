package com.wesley.casanatv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.PathParser

/** As cores das telas (as mesmas do desenho aprovado). */
object Cor {
    const val FUNDO = 0xFF0D1117.toInt()
    const val CARTAO = 0xFF161C24.toInt()
    const val CARTAO_FOCO = 0xFF1C2430.toInt()
    const val TILE = 0xFF263243.toInt()
    const val TEXTO = 0xFFE8EDF4.toInt()
    const val SUAVE = 0xFF9AA6B6.toInt()
    const val DICA = 0xFF8C98A8.toInt()
    const val TECLA = 0xFFC9D2DE.toInt()
    const val LINHA = 0xFF2A3442.toInt()
    const val BORDA = 0xFF3A4554.toInt()
    const val DESTAQUE = 0xFF4FB3FF.toInt()
    const val AZUL_TXT = 0xFFA9DBFF.toInt()
    const val AZUL_CHIP = 0x244FB3FF
    const val LARANJA = 0xFFFF8A3D.toInt()
    const val LARANJA_TXT = 0xFFFFB27A.toInt()
    const val LARANJA_CHIP = 0x29FF8A3D
    const val VERDE_TXT = 0xFF8FE3B0.toInt()
    const val VIDRO = 0xE00D1117.toInt()
}

/** Os ícones (traços de 24x24, os mesmos do desenho). */
object Icones {
    const val CASA = "M3 11l9-7 9 7M5 10v10h14V10M10 20v-6h4v6"
    const val PORTAO = "M3 21V9l9-5 9 5v12M6 21V11h12v10M6 14h12M6 17h12"
    const val CARRO = "M5 16l1.6-5.2A2 2 0 0 1 8.5 9.4h7a2 2 0 0 1 1.9 1.4L19 16M3 16h18v3H3zM5.5 19.5a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0M15.5 19.5a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0 -3 0"
    const val CAMERA = "M15 10l5-3v10l-5-3M5 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z"
    const val LOCAL = "M12 21s-7-6.2-7-11.5A7 7 0 0 1 19 9.5C19 14.8 12 21 12 21zM9.5 9.5a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0"
    const val VOLTAR = "M15 18l-6-6 6-6"
    const val BATERIA = "M4 7h14a2 2 0 0 1 2 2v6a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-6a2 2 0 0 1 2 -2zM22 11v2M11 9l-2 3h4l-2 3"
}

/** Um ícone de traço (viewBox 24x24). */
class Icone(ctx: Context, dados: String, cor: Int, private val espessura: Float = 2f) : View(ctx) {
    private val caminho: Path = PathParser.createPathFromPathData(dados)
    private val desenho = Path()
    private val m = Matrix()
    private val tinta = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = cor
    }

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height) / 24f
        m.reset()
        m.setScale(s, s)
        m.postTranslate((width - 24f * s) / 2f, (height - 24f * s) / 2f)
        desenho.reset()
        caminho.transform(m, desenho)
        tinta.strokeWidth = espessura * s
        c.drawPath(desenho, tinta)
    }
}

/** O portão de garagem que abre para cima (0 = fechado, 1 = aberto), animado. */
class DesenhoPortao(ctx: Context) : View(ctx) {
    private val tinta = Paint(Paint.ANTI_ALIAS_FLAG)
    private var anim: ValueAnimator? = null
    var abertura = 0f
        private set

    init {
        contentDescription = "Desenho do portão da garagem, que abre para cima"
    }

    fun mostrar(alvo: Float, animar: Boolean) {
        anim?.cancel()
        if (!animar || alvo == abertura) {
            abertura = alvo
            invalidate()
            return
        }
        anim = ValueAnimator.ofFloat(abertura, alvo).apply {
            duration = 1400
            addUpdateListener {
                abertura = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val raio = w * 0.03f
        tinta.color = 0xFF222B37.toInt()
        c.drawRoundRect(0f, 0f, w, h, raio, raio, tinta)
        val m = w * 0.065f
        val l = m
        val t = m
        val r = w - m
        val b = h
        tinta.color = 0xFF07090C.toInt()
        c.drawRect(l, t, r, b, tinta)
        // o carro lá dentro
        tinta.color = 0xFF141A22.toInt()
        c.drawRoundRect(l + (r - l) * 0.1f, b - (b - t) * 0.26f, l + (r - l) * 0.78f, b + raio * 4, raio * 3, raio * 3, tinta)
        // o portão (ripas horizontais), da parte de cima até a altura atual
        val alt = (b - t) * (1f - 0.86f * abertura)
        tinta.color = 0xFF3B4757.toInt()
        c.drawRect(l, t, r, t + alt, tinta)
        val ripa = (b - t) / 6.5f
        tinta.color = 0xFF2A3441.toInt()
        var y = t + alt - ripa
        while (y > t) {
            c.drawRect(l, y - h * 0.006f, r, y + h * 0.006f, tinta)
            y -= ripa
        }
        tinta.color = 0xFF56657A.toInt()
        c.drawRect(l, t + alt - h * 0.017f, r, t + alt, tinta)
    }
}

/** Atalhos para montar as telas em código (dp e sp pensados para 960x540, a tela do Fire TV em 1080p). */
class Ui(private val ctx: Context) {
    private val d = ctx.resources.displayMetrics.density

    fun dp(v: Number): Int = (v.toFloat() * d + 0.5f).toInt()

    fun texto(s: CharSequence, sp: Float, cor: Int, negrito: Boolean = false, titulo: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sp
            setTextColor(cor)
            includeFontPadding = false
            typeface = when {
                titulo -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
                negrito -> Typeface.DEFAULT_BOLD
                else -> Typeface.DEFAULT
            }
        }

    fun fundo(cor: Int, raio: Float, borda: Float = 0f, corBorda: Int = Color.TRANSPARENT): GradientDrawable =
        GradientDrawable().apply {
            setColor(cor)
            cornerRadius = dp(raio).toFloat()
            if (borda > 0f) setStroke(dp(borda), corBorda)
        }

    /** O tamanho que a view já tinha (os ícones e os quadrados têm tamanho fixo), ou do tamanho do conteúdo. */
    private fun copia(v: View): LinearLayout.LayoutParams =
        (v.layoutParams as? LinearLayout.LayoutParams)?.let { LinearLayout.LayoutParams(it) } ?: LinearLayout.LayoutParams(-2, -2)

    fun linha(vararg filhos: View, gravidade: Int = Gravity.CENTER_VERTICAL, espaco: Int = 0): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = gravidade
            filhos.forEachIndexed { i, v ->
                addView(v, copia(v).apply { if (i > 0) marginStart = dp(espaco) })
            }
        }

    fun coluna(vararg filhos: View, espaco: Int = 0): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            filhos.forEachIndexed { i, v ->
                addView(v, copia(v).apply { if (i > 0) topMargin = dp(espaco) })
            }
        }

    fun icone(dados: String, cor: Int, tam: Int, espessura: Float = 2f): View =
        Icone(ctx, dados, cor, espessura).apply { layoutParams = LinearLayout.LayoutParams(dp(tam), dp(tam)) }

    /** O ícone num quadrado arredondado (como nos cartões do desenho). */
    fun tile(dados: String, tam: Int, cor: Int = Cor.TILE, corIcone: Int = Cor.TEXTO): View =
        LinearLayout(ctx).apply {
            gravity = Gravity.CENTER
            background = fundo(cor, tam * 0.25f)
            addView(Icone(ctx, dados, corIcone, 1.8f), LinearLayout.LayoutParams(dp(tam * 0.58f), dp(tam * 0.58f)))
            layoutParams = LinearLayout.LayoutParams(dp(tam), dp(tam))
        }

    fun chip(s: String, corTexto: Int, corFundo: Int, ponto: Boolean = true): TextView =
        texto((if (ponto) "●  " else "") + s, 13f, corTexto, negrito = true).apply {
            background = fundo(corFundo, 99f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }

    /** Uma tecla do controle desenhada, com o que ela faz ao lado. */
    fun tecla(tecla: String, oQue: String): LinearLayout {
        val t = texto(tecla, 12f, Cor.TECLA).apply {
            background = fundo(Color.TRANSPARENT, 5f, 1f, Cor.BORDA)
            setPadding(dp(7), dp(2), dp(7), dp(2))
        }
        return linha(t, texto(oQue, 13f, Cor.DICA), espaco = 7)
    }

    /** Uma barra de porcentagem ([Barra.valor] muda o quanto está cheia). */
    fun barra(cor: Int, altura: Int): Barra = Barra(ctx, this, cor, altura)

    class Barra(ctx: Context, ui: Ui, cor: Int, altura: Int) : LinearLayout(ctx) {
        private val cheio = View(ctx)
        private val vazio = View(ctx)

        init {
            orientation = LinearLayout.HORIZONTAL
            background = ui.fundo(Cor.LINHA, altura / 2f)
            clipToOutline = true
            cheio.background = ui.fundo(cor, altura / 2f)
            addView(cheio, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.01f))
            addView(vazio, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 100f))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun valor(pct: Int?) {
            val p = (pct ?: 0).coerceIn(0, 100)
            (cheio.layoutParams as LinearLayout.LayoutParams).weight = p.toFloat().coerceAtLeast(0.01f)
            (vazio.layoutParams as LinearLayout.LayoutParams).weight = (100 - p).toFloat().coerceAtLeast(0.01f)
            requestLayout()
        }
    }

    /**
     * Deixa uma view pronta para o controle remoto: recebe o foco, ganha o contorno branco e cresce um pouco quando está
     * em foco, e o OK chama [acao].
     */
    fun focavel(v: View, cor: Int, raio: Float, borda: Float = 0f, corBorda: Int = Color.TRANSPARENT, crescer: Float = 1.03f, acao: () -> Unit) {
        v.isFocusable = true
        v.isClickable = true
        v.background = fundo(cor, raio, borda, corBorda)
        v.setOnClickListener { acao() }
        v.setOnFocusChangeListener { _, foco ->
            v.background = if (foco) fundo(if (cor == Cor.CARTAO) Cor.CARTAO_FOCO else cor, raio, 3f, Color.WHITE)
            else fundo(cor, raio, borda, corBorda)
            val s = if (foco) crescer else 1f
            v.animate().scaleX(s).scaleY(s).setDuration(120).start()
            v.elevation = if (foco) dp(8).toFloat() else 0f
        }
    }
}
