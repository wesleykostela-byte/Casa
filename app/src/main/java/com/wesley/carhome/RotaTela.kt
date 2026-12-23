package com.wesley.carhome

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** v130: o que a tela mostra da rota, montado pelo [Navegador] a cada meio segundo (nada aqui muda depois de pronto). */
class RotaTela(
    val vira: Vira,
    /** Para onde se sai, em graus (a rotatória). */
    val angulo: Int,
    val saida: Int?,
    /** "300 m", "1,2 km" ou "agora". */
    val dist: String,
    /** A rua em que se entra ou, sem nome, o que fazer ("Vire à direita"). */
    val rua: String,
    /** O que vem logo depois desta manobra (null = nada perto). */
    val depois: Vira? = null,
    val depoisAngulo: Int = 0,
    val depoisSaida: Int? = null,
    /** "Refazendo o caminho...", "Sem sinal de GPS"; null = tudo certo. */
    val aviso: String? = null,
    /** "19:42". */
    val chegada: String,
    /** "18 min". */
    val tempo: String,
    /** "12 km". */
    val km: String,
    /** A voz da rota está desligada. */
    val mudo: Boolean = false,
    /** O primeiro toque em Encerrar pede outro. */
    val confirmaFim: Boolean = false,
) {
    /** O que um leitor de tela fala (e o que os testes conferem). */
    fun descreve(): String = listOfNotNull(
        "rota", aviso, "$dist: $rua", "chegada às $chegada", tempo, km, if (mudo) "voz da rota desligada" else null,
    ).joinToString(", ")

    /** O mesmo desenho? (o pop-up só redesenha quando algo que aparece mudou) */
    fun igual(o: RotaTela?): Boolean =
        o != null && vira == o.vira && angulo == o.angulo && saida == o.saida && dist == o.dist && rua == o.rua && depois == o.depois &&
            aviso == o.aviso && chegada == o.chegada && tempo == o.tempo && km == o.km && mudo == o.mudo && confirmaFim == o.confirmaFim
}

/** Os desenhos da rota por cima do mapa: a seta da manobra, o cartão de cima e a barra de baixo com os botões. */
internal class RotaArt(private val art: TelaArt) {
    private val path = Path()
    private val traco = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cheio = Paint(Paint.ANTI_ALIAS_FLAG)

    val cartao = RectF()
    val barra = RectF()
    val btFim = RectF()
    val btWaze = RectF()
    val btVoz = RectF()

    /** Sem rota (ou no modo sem a barra): nada para tocar nem para desviar. */
    fun limpa() {
        for (b in listOf(cartao, barra, btFim, btWaze, btVoz)) b.setEmpty()
    }

    // ---------- a seta ----------

    /**
     * A seta da manobra em [b] (um quadrado): o cabo sobe de baixo e vira para o lado. Rotatória: a volta com o número da
     * saída no meio.
     */
    fun seta(c: Canvas, b: RectF, vira: Vira, angulo: Int, saida: Int?, cor: Int) {
        val s = min(b.width(), b.height()) / 100f
        fun x(v: Float) = b.centerX() + (v - 50f) * s
        fun y(v: Float) = b.centerY() + (v - 50f) * s
        traco.color = cor
        traco.strokeWidth = 11f * s
        cheio.color = cor
        path.reset()
        when (vira) {
            Vira.PARTIDA, Vira.FRENTE -> {
                path.moveTo(x(50f), y(90f)); path.lineTo(x(50f), y(34f))
                c.drawPath(path, traco)
                ponta(c, x(50f), y(8f), 0f, s)
            }
            Vira.DIREITA, Vira.ESQUERDA -> {
                val k = if (vira == Vira.DIREITA) 1f else -1f
                path.moveTo(x(50f - 18f * k), y(90f))
                path.lineTo(x(50f - 18f * k), y(50f))
                path.quadTo(x(50f - 18f * k), y(34f), x(50f - 2f * k), y(34f))
                path.lineTo(x(50f + 14f * k), y(34f))
                c.drawPath(path, traco)
                ponta(c, x(50f + 40f * k), y(34f), 90f * k, s)
            }
            Vira.LEVE_DIREITA, Vira.MANTER_DIREITA, Vira.SAIDA_DIREITA, Vira.ACESSO_DIREITA -> leve(c, 1f, s, ::x, ::y, vira != Vira.LEVE_DIREITA, cor)
            Vira.LEVE_ESQUERDA, Vira.MANTER_ESQUERDA, Vira.SAIDA_ESQUERDA, Vira.ACESSO_ESQUERDA -> leve(c, -1f, s, ::x, ::y, vira != Vira.LEVE_ESQUERDA, cor)
            Vira.FECHADA_DIREITA, Vira.FECHADA_ESQUERDA -> {
                val k = if (vira == Vira.FECHADA_DIREITA) 1f else -1f
                path.moveTo(x(50f - 18f * k), y(90f))
                path.lineTo(x(50f - 18f * k), y(24f))
                path.quadTo(x(50f - 17f * k), y(14f), x(50f - 8f * k), y(20f))
                path.lineTo(x(50f + 14f * k), y(45f))
                c.drawPath(path, traco)
                ponta(c, x(50f + 32f * k), y(65f), 138f * k, s)
            }
            Vira.RETORNO -> {
                // no Brasil o retorno é quase sempre para a esquerda; o mapa diz quando não é
                val k = if (angulo > 0 && angulo != 180) 1f else -1f
                path.moveTo(x(50f - 20f * k), y(90f))
                path.lineTo(x(50f - 20f * k), y(38f))
                path.cubicTo(x(50f - 20f * k), y(8f), x(50f + 20f * k), y(8f), x(50f + 20f * k), y(38f))
                path.lineTo(x(50f + 20f * k), y(52f))
                c.drawPath(path, traco)
                ponta(c, x(50f + 20f * k), y(78f), 180f, s)
            }
            Vira.ROTATORIA -> rotatoria(c, angulo, saida, s, ::x, ::y, cor)
            Vira.BALSA -> {
                path.moveTo(x(12f), y(58f)); path.lineTo(x(88f), y(58f)); path.lineTo(x(74f), y(78f)); path.lineTo(x(26f), y(78f)); path.close()
                c.drawPath(path, cheio)
                c.drawRect(x(34f), y(34f), x(66f), y(54f), cheio)
                c.drawRect(x(46f), y(16f), x(54f), y(34f), cheio)
            }
            Vira.CHEGADA -> {
                // o alfinete, como no mapa
                path.moveTo(x(50f), y(92f)); path.lineTo(x(27f), y(48f)); path.lineTo(x(73f), y(48f)); path.close()
                c.drawPath(path, cheio)
                c.drawCircle(x(50f), y(36f), 27f * s, cheio)
                cheio.color = art.bg
                c.drawCircle(x(50f), y(36f), 11f * s, cheio)
            }
        }
    }

    /** A ponta da seta com o bico em ([px], [py]), apontando para [graus] (0 = para cima, 90 = para a direita). */
    private fun ponta(c: Canvas, px: Float, py: Float, graus: Float, s: Float) {
        c.save()
        c.rotate(graus, px, py)
        path.reset()
        path.moveTo(px, py)
        path.lineTo(px + 22f * s, py + 29f * s)
        path.lineTo(px - 22f * s, py + 29f * s)
        path.close()
        c.drawPath(path, cheio)
        c.restore()
    }

    /** Sair de lado sem virar a esquina; numa bifurcação ([dupla]), com o outro lado apagado. */
    private fun leve(c: Canvas, k: Float, s: Float, x: (Float) -> Float, y: (Float) -> Float, dupla: Boolean, cor: Int) {
        if (dupla) {
            traco.color = cor and 0x00FFFFFF or 0x55000000
            path.moveTo(x(50f - 6f * k), y(60f))
            path.quadTo(x(50f - 8f * k), y(44f), x(50f - 26f * k), y(20f))
            c.drawPath(path, traco)
            traco.color = cor
            path.reset()
        }
        path.moveTo(x(50f - 6f * k), y(90f))
        path.lineTo(x(50f - 6f * k), y(62f))
        path.quadTo(x(50f - 6f * k), y(48f), x(50f + 11f * k), y(32f))
        c.drawPath(path, traco)
        ponta(c, x(50f + 32f * k), y(10f), 44f * k, s)
    }

    /** A rotatória: entra por baixo, anda no sentido do Brasil (anti-horário) e sai em [angulo]. */
    private fun rotatoria(c: Canvas, angulo: Int, saida: Int?, s: Float, x: (Float) -> Float, y: (Float) -> Float, cor: Int) {
        val r = 21f
        val cx = 50f
        val cy = 50f
        traco.color = cor and 0x00FFFFFF or 0x55000000
        c.drawCircle(x(cx), y(cy), r * s, traco)
        traco.color = cor
        path.moveTo(x(cx), y(96f))
        path.lineTo(x(cx), y(cy + r))
        // de baixo (180 graus) andando para a direita até a saída
        val ate = Math.toRadians(angulo.toDouble())
        val volta = Math.PI - ate
        val n = (abs(volta) / 0.12).toInt().coerceAtLeast(2)
        for (i in 1..n) {
            val a = Math.PI - volta * i / n
            path.lineTo(x(cx + r * sin(a).toFloat()), y(cy - r * cos(a).toFloat()))
        }
        val ux = sin(ate).toFloat()
        val uy = -cos(ate).toFloat()
        path.lineTo(x(cx + (r + 9f) * ux), y(cy + (r + 9f) * uy))
        c.drawPath(path, traco)
        c.save()
        val bx = x(cx + 47f * ux)
        val by = y(cy + 47f * uy)
        c.rotate(angulo.toFloat(), bx, by)
        path.reset()
        path.moveTo(bx, by)
        path.lineTo(bx + 18f * s, by + 22f * s)
        path.lineTo(bx - 18f * s, by + 22f * s)
        path.close()
        c.drawPath(path, cheio)
        c.restore()
        if (saida != null) art.text(c, "$saida", x(cx), y(cy) + 8.5f * s, 24f * s, cor, art.semibold, Paint.Align.CENTER)
    }

    // ---------- o cartão da próxima manobra ----------

    /**
     * O lugar do cartão: em cima, entre [x0] e [x1], com a altura certa para o que ele mostra ([compacto] = no modo Carro,
     * mais baixo).
     */
    fun lugarDoCartao(t: RotaTela, x0: Float, x1: Float, top: Float, compacto: Boolean) {
        val w = min(x1 - x0, art.dp(460f))
        val cx = (x0 + x1) / 2
        val h = art.dp(if (compacto) 76f else 96f) + if (compacto || t.depois != null || t.aviso != null) art.dp(if (compacto) 28f else 34f) else 0f
        cartao.set(cx - w / 2, top, cx + w / 2, top + h)
    }

    /** A seta, a distância grande, a rua e, embaixo, o aviso ou o que vem depois. */
    fun desenhaCartao(c: Canvas, t: RotaTela, compacto: Boolean) {
        val b = cartao
        val rad = art.dp(14f)
        // no modo Carro o fundo da cena já é escuro: o cartão fica no tom dos outros da tela
        cheio.color = if (compacto) art.panel else FUNDO
        c.drawRoundRect(b, rad, rad, cheio)
        val alto = art.dp(if (compacto) 76f else 96f)
        val pad = art.dp(14f)
        val lado = alto - art.dp(22f)
        val sb = RectF(b.left + pad, b.top + art.dp(11f), b.left + pad + lado, b.top + art.dp(11f) + lado)
        seta(c, sb, t.vira, t.angulo, t.saida, art.ciano)
        val x = sb.right + art.dp(16f)
        val maxW = b.right - pad - x
        val grande = art.dp(if (compacto) 32f else 40f)
        art.text(c, t.dist, x, b.top + art.dp(12f) + grande * 0.80f, grande, art.text, art.semibold, maxW = maxW)
        rua(c, t.rua, x, b.top + alto - art.dp(if (compacto) 11f else 14f), art.dp(if (compacto) 18f else 21f), art.text, maxW)
        // a faixa de baixo: o aviso, o que vem depois ou, sem a barra embaixo, a chegada
        val aviso = t.aviso
        if (aviso != null || t.depois != null || compacto) {
            val y0 = b.top + alto
            cheio.color = if (compacto) art.line else FAIXA
            path.reset()
            path.addRoundRect(b.left, y0, b.right, b.bottom, floatArrayOf(0f, 0f, 0f, 0f, rad, rad, rad, rad), Path.Direction.CW)
            c.drawPath(path, cheio)
            val cy = (y0 + b.bottom) / 2
            val size = art.dp(if (compacto) 15f else 16f)
            if (aviso != null) {
                art.text(c, aviso, b.left + pad, cy + size * 0.36f, size, art.ambar, art.medium, maxW = b.width() - 2 * pad)
            } else if (compacto) {
                art.text(c, "chegada ${t.chegada} · ${t.tempo} · ${t.km}", b.left + pad, cy + size * 0.36f, size, art.muted, art.medium, maxW = b.width() - 2 * pad)
            } else {
                val w = art.text(c, "depois", b.left + pad, cy + size * 0.36f, size, art.muted, art.medium)
                val m = art.dp(13f)
                val ix = b.left + pad + w + art.dp(10f)
                seta(c, RectF(ix, cy - m, ix + 2 * m, cy + m), t.depois!!, t.depoisAngulo, null, art.text)
            }
        }
    }

    /** O nome da rua numa linha: diminui um pouco e, se ainda não couber, corta com reticências (a voz diz inteiro). */
    fun rua(c: Canvas, nome: String, x: Float, y: Float, size: Float, cor: Int, maxW: Float) {
        var s = nome
        art.fit(s, size, art.medium, maxW)
        if (art.paint.textSize < size * 0.78f) {
            art.fit(s, size * 0.82f, art.medium, 0f)
            while (s.length > 6 && art.paint.measureText("$s…") > maxW) s = s.dropLast(1)
            s = s.trimEnd(' ', ',') + "…"
            art.text(c, s, x, y, size * 0.82f, cor, art.medium)
        } else {
            art.text(c, s, x, y, size, cor, art.medium, maxW = maxW)
        }
    }

    // ---------- a barra ----------

    /** O lugar da barra: embaixo, da esquerda até [x1] (antes do botão Carro/Mapa). */
    fun lugarDaBarra(t: RotaTela, x0: Float, x1: Float, bottom: Float) {
        val h = art.dp(68f)
        barra.set(x0, bottom - h, x1, bottom)
        val g = art.dp(6f)
        val by = barra.top + g
        val bb = barra.bottom - g
        // os botões na direita da barra: encerrar, o Waze e a voz
        val w = min(art.dp(92f), (barra.width() * 0.52f - 2 * g) / 3)
        btVoz.set(barra.right - g - w, by, barra.right - g, bb)
        btWaze.set(btVoz.left - g - w, by, btVoz.left - g, bb)
        btFim.set(btWaze.left - g - w * (if (t.confirmaFim) 1.35f else 1f), by, btWaze.left - g, bb)
    }

    /** A hora da chegada grande, o tempo e a distância que faltam, e os botões. */
    fun desenhaBarra(c: Canvas, t: RotaTela) {
        val b = barra
        cheio.color = FUNDO
        c.drawRoundRect(b, art.dp(14f), art.dp(14f), cheio)
        val x = b.left + art.dp(16f)
        val maxW = btFim.left - art.dp(8f) - x
        art.text(c, t.chegada, x, b.top + art.dp(33f), art.dp(28f), art.text, art.semibold, maxW = maxW)
        art.text(c, "${t.tempo} · ${t.km}", x, b.bottom - art.dp(13f), art.dp(16f), art.muted, art.medium, maxW = maxW)
        botao(c, btFim, if (t.confirmaFim) "Toque de novo" else "Encerrar", if (t.confirmaFim) art.ambar else art.text, t.confirmaFim)
        botao(c, btWaze, "Waze", art.text, false)
        botao(c, btVoz, if (t.mudo) "Sem voz" else "Voz", if (t.mudo) art.muted else art.ciano, false)
    }

    private fun botao(c: Canvas, r: RectF, texto: String, cor: Int, aceso: Boolean) {
        art.card(c, r, edge = if (aceso) art.ambar else art.line, background = art.bg)
        art.text(c, texto, r.centerX(), r.centerY() + art.dp(6f), art.dp(17f), cor, art.medium, Paint.Align.CENTER, r.width() - art.dp(10f))
    }

    companion object {
        const val FUNDO = 0xF20A111E.toInt()
        const val FAIXA = 0xFF13233A.toInt()
    }
}
