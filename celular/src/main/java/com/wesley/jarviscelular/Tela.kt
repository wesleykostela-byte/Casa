package com.wesley.jarviscelular

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.wesley.nuvem.EstadoCarro

/**
 * As telas do app do celular, montadas em código (v101): a do carro (energia, portas e janelas, pneus, onde está,
 * viagem e economia) e a de entrar no Firebase. Mesmas cores e letras do Jarvis da central.
 */
class Tela(private val ctx: Context) {
    private val density = ctx.resources.displayMetrics.density
    fun dp(v: Float): Int = (v * density).toInt()

    private fun font(id: Int): Typeface? = try { ctx.resources.getFont(id) } catch (e: Exception) { null }
    private val light = font(R.font.fira_sans_light)
    private val regular = font(R.font.fira_sans_regular)
    private val medium = font(R.font.fira_sans_medium)
    private val semibold = font(R.font.fira_sans_semibold)

    val bg = ctx.getColor(R.color.bg)
    private val panel = ctx.getColor(R.color.panel)
    private val ink = ctx.getColor(R.color.text)
    private val muted = ctx.getColor(R.color.muted)
    private val line = ctx.getColor(R.color.contorno)
    private val ciano = ctx.getColor(R.color.ciano)
    private val ambar = ctx.getColor(R.color.ambar)
    private val verde = ctx.getColor(R.color.verde)

    private fun cor(t: Formato.Tom): Int = when (t) {
        Formato.Tom.OK -> verde
        Formato.Tom.ATENCAO -> ambar
        Formato.Tom.NEUTRO -> muted
    }

    private fun label(s: String, sp: Float, color: Int = ink, face: Typeface? = regular): TextView = TextView(ctx).apply {
        this.text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = face
        setLineSpacing(0f, 1.12f)
    }

    private fun card(title: String?): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18f), dp(14f), dp(18f), dp(16f))
        background = GradientDrawable().apply {
            setColor(panel)
            cornerRadius = dp(16f).toFloat()
            setStroke(dp(1f), line)
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f)
        }
        if (title != null) addView(label(title, 15f, muted, medium).apply { setPadding(0, 0, 0, dp(6f)) })
    }

    /** Uma linha com o pontinho colorido na frente (verde = tudo certo, âmbar = atenção). */
    private fun dotLine(l: Formato.Linha): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4f), 0, dp(4f))
        addView(Dot(ctx, cor(l.tom)), LinearLayout.LayoutParams(dp(10f), dp(10f)).apply { marginEnd = dp(10f) })
        addView(label(l.texto, 17f, if (l.tom == Formato.Tom.ATENCAO) ambar else ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun button(s: String, primary: Boolean, onClick: () -> Unit): Button = Button(ctx).apply {
        text = s
        isAllCaps = false
        setTextColor(if (primary) bg else ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = medium
        background = GradientDrawable().apply {
            setColor(if (primary) ciano else bg)
            cornerRadius = dp(12f).toFloat()
            if (!primary) setStroke(dp(1f), line)
        }
        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        setOnClickListener { onClick() }
    }

    /** Ações da tela do carro. */
    class Acoes(val atualizar: () -> Unit, val verNoMapa: () -> Unit, val irAteOCarro: () -> Unit, val sair: () -> Unit)

    /** O conteúdo da tela do carro. [e] = null: ainda sem nada do carro. */
    fun carro(e: EstadoCarro?, now: Long, erro: String?, acoes: Acoes): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(18f), dp(16f), dp(28f))
        }
        root.addView(label("King", 30f, ink, semibold))
        if (e == null) {
            root.addView(label(erro ?: "Ainda sem notícias do carro. Ele manda o estado a cada minuto quando está ligado e conectado ao Firebase (Configurações do Jarvis, na central).", 17f, muted))
            root.addView(button("Atualizar", true, acoes.atualizar).apply { layoutParams = full(dp(16f)) })
            root.addView(button("Sair desta conta", false, acoes.sair).apply { layoutParams = full(dp(10f)) })
            return root
        }
        val st = Formato.status(e, now)
        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), 0, 0)
            addView(Dot(ctx, cor(st.tom)), LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { marginEnd = dp(8f) })
            addView(label(st.texto, 15f, muted), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        if (erro != null) root.addView(label("Não consegui atualizar agora: $erro.", 14f, ambar).apply { setPadding(0, dp(6f), 0, 0) })

        // a energia: bateria e tanque lado a lado, com a autonomia embaixo
        val energia = card("Energia")
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(gauge(e.bateria, "bateria", e.autonomiaEletrica?.let { "${Formato.num(it)} km" }, ciano), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(View(ctx), LinearLayout.LayoutParams(dp(16f), 1))
        row.addView(gauge(e.tanque, "tanque", e.autonomiaTanque?.let { "${Formato.num(it)} km" }, ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        energia.addView(row)
        Formato.autonomia(e)?.let { energia.addView(label(it, 15f, muted).apply { setPadding(0, dp(10f), 0, 0) }) }
        root.addView(energia)

        // portas, janelas e travas
        val lines = listOfNotNull(Formato.travas(e), Formato.janelas(e), Formato.portas(e))
        if (lines.isNotEmpty()) {
            val seg = card("Portas e janelas")
            lines.forEach { seg.addView(dotLine(it)) }
            root.addView(seg)
        }

        // os pneus, como no carro visto de cima
        if (e.pneusPsi.any { it != null }) {
            val p = card("Pneus (psi)")
            for (r in 0 until 2) {
                val prow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until 2) {
                    val i = r * 2 + c
                    prow.addView(tyre(e, i), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
                p.addView(prow)
            }
            root.addView(p)
        }

        // onde está
        if (e.lat != null && e.lon != null) {
            val w = card("Onde o carro está")
            w.addView(label("Posição " + (e.localEm?.let { "de " + Formato.hora(it, now) } ?: "sem hora"), 17f))
            val brow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10f), 0, 0)
            }
            brow.addView(button("Ver no mapa", false, acoes.verNoMapa), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            brow.addView(View(ctx), LinearLayout.LayoutParams(dp(10f), 1))
            brow.addView(button("Ir até o carro", true, acoes.irAteOCarro), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            w.addView(brow)
            root.addView(w)
        }

        // a viagem e o placar da economia
        val viagem = Formato.viagem(e)
        val placar = Formato.placar(e)
        if (viagem != null || placar != null) {
            val v = card("Viagem e economia")
            viagem?.let { v.addView(label("Viagem: $it", 17f)) }
            placar?.let { v.addView(label("Economia: ${it.texto}, contra um sedã a gasolina", 17f, if (it.tom == Formato.Tom.OK) verde else ambar).apply { setPadding(0, dp(6f), 0, 0) }) }
            root.addView(v)
        }

        Formato.extras(e)?.let { root.addView(label(it, 14f, muted).apply { setPadding(dp(4f), dp(14f), dp(4f), 0) }) }
        root.addView(button("Atualizar", true, acoes.atualizar).apply { layoutParams = full(dp(16f)) })
        root.addView(button("Sair desta conta", false, acoes.sair).apply { layoutParams = full(dp(10f)) })
        if (e.versao > 0) root.addView(label("Jarvis da central: Mark ${e.versao}", 13f, muted, light).apply { setPadding(dp(4f), dp(12f), 0, 0) })
        return root
    }

    private fun full(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = top }

    /** Um mostrador: o número grande, a barra e o que ele dá em km. */
    private fun gauge(pct: Int?, name: String, km: String?, color: Int): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(pct?.let { "$it%" } ?: "--", 38f, color, medium))
        addView(Bar(ctx, (pct ?: 0) / 100f, color, line), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8f)).apply { topMargin = dp(4f) })
        addView(label(name + (km?.let { ", $it" } ?: ""), 15f, muted).apply { setPadding(0, dp(6f), 0, 0) })
    }

    private fun tyre(e: EstadoCarro, i: Int): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(6f), 0, dp(6f))
        val alert = e.pneusAlerta.getOrElse(i) { false }
        addView(label(Formato.psi(e, i), 30f, if (alert) ambar else ink, medium))
        addView(label(EstadoCarro.PNEU[i], 14f, if (alert) ambar else muted))
    }

    /** A tela de entrar: o mesmo Firebase do Jarvis do carro. */
    fun setup(status: String?, entrar: (url: String, chave: String, email: String, senha: String) -> Unit, inicial: Triple<String, String, String>): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(22f), dp(18f), dp(28f))
        }
        root.addView(label("Jarvis Celular", 30f, ink, semibold))
        root.addView(label(
            "Use o mesmo Firebase do Jarvis do carro: o endereço do banco, a chave de API da Web e o usuário que você criou. " +
                "A senha não fica guardada no celular.",
            16f, muted,
        ).apply { setPadding(0, dp(6f), 0, dp(10f)) })
        fun field(hint: String, value: String, type: Int): EditText = EditText(ctx).apply {
            this.hint = hint
            setText(value)
            inputType = type
            setTextColor(ink)
            setHintTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = regular
            background = GradientDrawable().apply {
                setColor(panel)
                cornerRadius = dp(12f).toFloat()
                setStroke(dp(1f), line)
            }
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = full(dp(10f))
        }
        val url = field("endereço do banco (…firebaseio.com)", inicial.first, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val key = field("chave de API da Web (AIza…)", inicial.second, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val email = field("e-mail do usuário do Firebase", inicial.third, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val senha = field("senha", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        listOf(url, key, email, senha).forEach { root.addView(it) }
        root.addView(button("Entrar", true) {
            entrar(url.text.toString(), key.text.toString(), email.text.toString(), senha.text.toString())
            senha.setText("")
        }.apply { layoutParams = full(dp(16f)) })
        if (!status.isNullOrBlank()) root.addView(label(status, 15f, ambar).apply { setPadding(0, dp(12f), 0, 0) })
        return root
    }

    /** O pontinho colorido. */
    private class Dot(ctx: Context, private val color: Int) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            p.color = color
            c.drawCircle(width / 2f, height / 2f, minOf(width, height) / 2f, p)
        }
    }

    /** A barra do mostrador. */
    private class Bar(ctx: Context, private val frac: Float, private val color: Int, private val track: Int) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onDraw(c: Canvas) {
            val h = height.toFloat()
            r.set(0f, 0f, width.toFloat(), h)
            p.color = track
            c.drawRoundRect(r, h / 2, h / 2, p)
            r.set(0f, 0f, width * frac.coerceIn(0f, 1f), h)
            p.color = color
            if (r.width() > 0f) c.drawRoundRect(r, h / 2, h / 2, p)
        }
    }
}
