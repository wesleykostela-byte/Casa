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
 * As telas do app do celular, montadas em código. v104 (o app refeito para ser usado de verdade): primeiro a frase
 * do que importa (tudo certo, ou o que ficou aberto) e a energia em dois anéis; depois o mapinha de onde o carro está, o
 * carro (janelas, portas, travas e os pneus desenhados no lugar deles), as últimas viagens, a economia e os detalhes.
 */
class Tela(private val ctx: Context) {
    /**
     * v117 (segunda auditoria, CEL2-07): o botão Atualizar da tela do carro montada por último: o "Atualizando..." troca só
     * o texto dele, sem montar a tela inteira de novo (o leitor de tela perdia o lugar a cada 20 s).
     */
    var botaoAtualizar: android.widget.Button? = null
        private set

    fun atualizando(sim: Boolean) {
        botaoAtualizar?.apply {
            text = if (sim) "Atualizando..." else "Atualizar"
            isEnabled = !sim
        }
    }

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

    /** O mapinha fica o mesmo entre as atualizações (os quadrados já carregados não piscam). */
    private val mapa by lazy { MapaView(ctx) }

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

    private fun full(top: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = top }

    private fun card(title: String?): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18f), dp(14f), dp(18f), dp(16f))
        background = GradientDrawable().apply {
            setColor(panel)
            cornerRadius = dp(18f).toFloat()
            setStroke(dp(1f), line)
        }
        layoutParams = full(dp(12f))
        if (title != null) addView(label(title, 14f, muted, medium).apply { setPadding(0, 0, 0, dp(8f)) })
    }

    /** Uma linha com o pontinho colorido na frente (verde = tudo certo, âmbar = atenção). */
    private fun dotLine(l: Formato.Linha): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4f), 0, dp(4f))
        addView(Dot(ctx, cor(l.tom)), LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { marginEnd = dp(10f) })
        addView(label(l.texto, 16f, if (l.tom == Formato.Tom.ATENCAO) ambar else ink), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun button(s: String, primary: Boolean, onClick: () -> Unit): Button = Button(ctx).apply {
        text = s
        isAllCaps = false
        setTextColor(if (primary) bg else ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = medium
        stateListAnimator = null
        background = GradientDrawable().apply {
            setColor(if (primary) ciano else bg)
            cornerRadius = dp(12f).toFloat()
            if (!primary) setStroke(dp(1f), line)
        }
        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        setOnClickListener { onClick() }
    }

    private fun pair(a: View, b: View, gap: Float = 10f): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(a, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(View(ctx), LinearLayout.LayoutParams(dp(gap), 1))
        addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    /** Ações da tela do carro. */
    class Acoes(val atualizar: () -> Unit, val verNoMapa: () -> Unit, val irAteOCarro: () -> Unit, val sair: () -> Unit)

    /** v106 (auditoria CEL-06/CEL-15): um aviso no topo da tela, com um botão (avisos desligados, bateria restrita). */
    class Cartao(val texto: String, val botao: String, val acao: () -> Unit)

    /**
     * O conteúdo da tela do carro. [e] = null: ainda sem nada do carro. [atualizando] (v106): a leitura está em andamento
     * (o botão mostra "Atualizando..."). [cartoes]: os avisos sobre o próprio celular.
     */
    fun carro(
        e: EstadoCarro?, viagens: List<EstadoCarro.Viagem>, now: Long, erro: String?, acoes: Acoes,
        atualizando: Boolean = false, cartoes: List<Cartao> = emptyList(),
    ): LinearLayout {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(28f))
        }

        // o topo: o nome, de quando é a leitura e o atualizar
        val st = e?.let { Formato.status(it, now) }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val names = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        names.addView(label("King", 30f, ink, semibold))
        if (st != null) {
            names.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(Dot(ctx, cor(st.tom)), LinearLayout.LayoutParams(dp(8f), dp(8f)).apply { marginEnd = dp(8f) })
                addView(label(st.texto, 14f, muted))
            })
        }
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(button(if (atualizando) "Atualizando..." else "Atualizar", false, acoes.atualizar).apply {
            isEnabled = !atualizando
            botaoAtualizar = this
        })
        root.addView(head)
        if (erro != null) root.addView(label("Não consegui atualizar agora: $erro.", 14f, ambar).apply { setPadding(0, dp(8f), 0, 0) })
        for (c in cartoes) {
            val box = card(null)
            box.addView(label(c.texto, 15f, ambar))
            box.addView(button(c.botao, true, c.acao).apply { layoutParams = full(dp(10f)) })
            root.addView(box)
        }

        if (e == null) {
            root.addView(label(
                "Ainda sem notícias do carro. Com o carro ligado e conectado (Configurações do Jarvis, na central), ele manda o estado a cada minuto.",
                16f, muted,
            ).apply { setPadding(0, dp(16f), 0, 0) })
            root.addView(button("Sair desta conta", false, acoes.sair).apply { layoutParams = full(dp(16f)) })
            return root
        }

        // 1) o que importa e a energia
        val hero = card(null)
        // v117 (segunda auditoria, CEL2-03): a mesma regra do widget: "ligado" de mais de 3 minutos atrás não é "Rodando"
        val r = Formato.widgetResumo(e, now)
        hero.addView(label(r.texto, 21f, if (r.tom == Formato.Tom.NEUTRO) ink else cor(r.tom), medium))
        val rings = pair(
            Ring(ctx, e.bateria, ciano, line, "bateria", e.autonomiaEletrica?.let { "${Formato.num(it)} km" }, if (e.carregando == true) "carregando" else null, semibold, regular),
            Ring(ctx, e.tanque, ink, line, "tanque", e.autonomiaTanque?.let { "${Formato.num(it)} km" }, null, semibold, regular),
            gap = 8f,
        ).apply { setPadding(0, dp(14f), 0, 0) }
        hero.addView(rings)
        e.autonomiaTotal?.let { total ->
            hero.addView(label("Autonomia total de ${Formato.num(total)} km", 16f, muted).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(10f), 0, 0)
            }, full(0))
        }
        root.addView(hero)

        // 2) onde está
        val where = card("Onde o carro está")
        (mapa.parent as? ViewGroup)?.removeView(mapa)
        // v104: satélite (com a chave do TomTom que o carro passou) ou o mapa aberto
        // v106 (auditoria SEG-10): em casa, o carro não manda a posição; o mapa diz "Em casa"
        mapa.show(e.lat, e.lon, Conta.tomtom(ctx), if (e.emCasa) "Em casa" else "Sem a posição do carro")
        mapa.contentDescription = if (e.lat != null) "Mapa com a posição do carro" + (e.lugar?.let { ": $it" } ?: "") else
            if (e.emCasa) "O carro está em casa" else "Sem a posição do carro"
        where.addView(mapa, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(190f)))
        val place = listOfNotNull(e.lugar, Formato.casa(e)).joinToString("\n")
        if (place.isNotBlank()) where.addView(label(place, 16f).apply { setPadding(0, dp(10f), 0, 0) })
        e.localEm?.let { where.addView(label("Posição de ${Formato.hora(it, now)}", 13f, muted)) }
        if (e.lat != null && e.lon != null) {
            where.addView(pair(button("Abrir no mapa", false, acoes.verNoMapa), button("Ir até o carro", true, acoes.irAteOCarro)).apply {
                setPadding(0, dp(12f), 0, 0)
            })
        }
        root.addView(where)

        // 3) o carro: janelas, portas, travas e os pneus
        val car = card("O carro")
        listOfNotNull(Formato.janelas(e), Formato.portas(e), Formato.travas(e)).forEach { car.addView(dotLine(it)) }
        if (e.pneusPsi.any { it != null }) {
            car.addView(Pneus(ctx, e, ink, ambar, muted, line, panel, medium, regular), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(210f)).apply {
                topMargin = dp(8f)
            })
        }
        root.addView(car)

        // 4) as viagens
        val trips = viagens.take(6)
        if (trips.isNotEmpty() || e.viagemKm != null) {
            val v = card("Viagens")
            val agora = e.ligado == true && now - e.em < 3 * 60_000L
            Formato.viagem(e)?.let { v.addView(label((if (agora) "Agora: " else "A última: ") + it, 16f).apply { setPadding(0, 0, 0, dp(6f)) }) }
            for (t in trips) {
                v.addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8f), 0, dp(8f))
                    addView(label(Formato.viagemQuando(t, now), 13f, muted))
                    addView(label(Formato.viagemLinha(t), 16f))
                })
                v.addView(View(ctx).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)))
            }
            root.addView(v)
        }

        // 5) a economia e o consumo
        val placar = Formato.placar(e)
        val kms = Formato.kms(e)
        val consumo = Formato.consumo(e)
        if (placar != null || kms != null || consumo != null) {
            val ec = card("Economia e consumo")
            placar?.let { ec.addView(label(it.texto, 18f, if (it.tom == Formato.Tom.OK) verde else ambar, medium)) }
            if (placar != null) ec.addView(label("contra um sedã só a gasolina", 13f, muted))
            kms?.let { ec.addView(label(it, 15f).apply { setPadding(0, dp(8f), 0, 0) }) }
            consumo?.let { ec.addView(label(it, 15f)) }
            root.addView(ec)
        }

        // 6) os detalhes
        val det = card("Detalhes")
        Formato.extras(e)?.let { det.addView(label(it, 15f)) }
        e.manutencao?.let { det.addView(label(it, 15f).apply { setPadding(0, dp(6f), 0, 0) }) }
        det.addView(label(
            listOfNotNull(
                "Leitura de ${Formato.hora(e.em, now)}",
                // v106 (auditoria CEL-06): quando o celular conferiu o banco pela última vez (com o app fechado, a cada 15 min)
                Conta.conferido(ctx).takeIf { it > 0L }?.let { "O celular conferiu ${Formato.quando(it, now)}" },
                e.versao.takeIf { it > 0 }?.let { "Jarvis da central: Mark $it" },
            ).joinToString("\n"),
            13f, muted, light,
        ).apply { setPadding(0, dp(8f), 0, 0) })
        root.addView(det)

        root.addView(button("Sair desta conta", false, acoes.sair).apply { layoutParams = full(dp(16f)) })
        return root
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

    /** Um anel de energia: o arco da % e o número no meio; embaixo, o nome e quanto dá em km. */
    private class Ring(
        ctx: Context, private val pct: Int?, private val color: Int, private val track: Int,
        private val name: String, private val km: String?, private val tag: String?,
        private val big: Typeface?, private val small: Typeface?,
    ) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        /** v106 (auditoria CEL-14): o texto acompanha o tamanho de fonte do celular. */
        private val fs = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, ctx.resources.displayMetrics)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val arc = RectF()
        private val muted = ctx.getColor(R.color.muted)
        private val ciano = ctx.getColor(R.color.ciano)
        private val ink = ctx.getColor(R.color.text)

        init {
            // v106 (auditoria CEL-14): o leitor de tela lê o anel
            contentDescription = "${name.replaceFirstChar { it.uppercase() }} ${pct?.let { "$it%" } ?: "sem leitura"}" +
                (km?.let { ", $it" } ?: "") + (tag?.let { ", $it" } ?: "")
        }

        override fun onMeasure(wSpec: Int, hSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(wSpec), (176 * d + 40 * (fs - d).coerceAtLeast(0f)).toInt())
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val r = 56 * d
            val cy = 8 * d + r
            arc.set(cx - r, cy - r, cx + r, cy + r)
            Anel.desenhar(c, arc, pct, color, track, 10 * d, p)
            p.style = Paint.Style.FILL
            p.textAlign = Paint.Align.CENTER
            p.typeface = big
            p.color = color
            // v117 (segunda auditoria, CEL2-07): com a fonte bem grande, o número não passa da borda do anel (cabe no miolo)
            val big = pct?.let { "$it%" } ?: "--"
            p.textSize = 32 * fs
            val inner = 2 * (r - 10 * d) * 0.86f
            val w = p.measureText(big)
            if (w > inner) p.textSize *= inner / w
            c.drawText(big, cx, cy + p.textSize * 0.34f, p)
            p.typeface = small
            p.color = muted
            p.textSize = 14 * fs
            c.drawText(name, cx, cy + r + 8 * fs, p)
            km?.let {
                p.color = ink
                p.textSize = 15 * fs
                c.drawText(it, cx, cy + r + 27 * fs, p)
            }
            tag?.let {
                p.color = ciano
                p.textSize = 12 * fs
                c.drawText(it, cx, cy - 22 * fs, p)
            }
        }
    }

    /** Os pneus no lugar deles: o carro visto de cima, com o psi ao lado de cada roda (âmbar no que o carro alertou). */
    private class Pneus(
        ctx: Context, private val e: EstadoCarro, private val ink: Int, private val ambar: Int, private val muted: Int,
        private val line: Int, private val body: Int, private val big: Typeface?, private val small: Typeface?,
    ) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val fs = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, ctx.resources.displayMetrics)
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()

        init {
            // v106 (auditoria CEL-14): o leitor de tela lê os quatro pneus
            contentDescription = "Pneus: " + (0 until 4).joinToString(", ") { i ->
                EstadoCarro.PNEU[i] + " " + Formato.psi(e, i) + " psi" + if (e.pneusAlerta.getOrElse(i) { false }) " (baixo)" else ""
            }
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cw = 74 * d
            val ch = h - 24 * d
            val left = w / 2f - cw / 2f
            val top = 12 * d
            // a carroceria e os vidros
            r.set(left, top, left + cw, top + ch)
            p.style = Paint.Style.FILL
            p.color = body
            c.drawRoundRect(r, 30 * d, 30 * d, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2 * d
            p.color = line
            c.drawRoundRect(r, 30 * d, 30 * d, p)
            r.set(left + 10 * d, top + ch * 0.24f, left + cw - 10 * d, top + ch * 0.36f)
            c.drawRoundRect(r, 8 * d, 8 * d, p)
            r.set(left + 10 * d, top + ch * 0.70f, left + cw - 10 * d, top + ch * 0.79f)
            c.drawRoundRect(r, 8 * d, 8 * d, p)
            // as rodas e o psi
            val ys = floatArrayOf(top + ch * 0.17f, top + ch * 0.17f, top + ch * 0.83f, top + ch * 0.83f)
            for (i in 0 until 4) {
                val isLeft = i % 2 == 0
                val alert = e.pneusAlerta.getOrElse(i) { false }
                val wx = if (isLeft) left - 5 * d else left + cw - 9 * d
                r.set(wx, ys[i] - 17 * d, wx + 14 * d, ys[i] + 17 * d)
                p.style = Paint.Style.FILL
                p.color = if (alert) ambar else muted
                c.drawRoundRect(r, 5 * d, 5 * d, p)
                val tx = if (isLeft) left - 22 * d else left + cw + 22 * d
                p.textAlign = if (isLeft) Paint.Align.RIGHT else Paint.Align.LEFT
                p.typeface = big
                p.textSize = 26 * fs
                p.color = if (alert) ambar else ink
                c.drawText(Formato.psi(e, i), tx, ys[i] + 4 * d, p)
                p.typeface = small
                p.textSize = 12 * fs
                p.color = if (alert) ambar else muted
                c.drawText(if (alert) "baixo" else "psi", tx, ys[i] + 22 * d, p)
            }
        }
    }
}

/**
 * v112 (auditoria COD-18): o anel de 270 graus (aberto embaixo) da bateria e do tanque, desenhado num lugar só: a tela do app
 * e o widget usam este (antes cada um tinha o seu, e um podia mudar sem o outro).
 */
object Anel {
    fun desenhar(c: Canvas, r: android.graphics.RectF, pct: Int?, cor: Int, trilho: Int, largura: Float, p: Paint) {
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = largura
        p.color = trilho
        c.drawArc(r, 135f, 270f, false, p)
        val f = ((pct ?: 0) / 100f).coerceIn(0f, 1f)
        if (pct != null && f > 0f) {
            p.color = cor
            c.drawArc(r, 135f, 270f * f, false, p)
        }
    }
}
