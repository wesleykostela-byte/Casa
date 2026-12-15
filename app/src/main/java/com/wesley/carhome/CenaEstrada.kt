package com.wesley.carhome

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min

/**
 * v90: o que a visão do carro (aba Estrada, a opção B que o Wesley escolheu em 14/12) mostra, das leituras do painel
 * com o ACC ("painel cena"). O que cada número quer dizer saiu das capturas do ACC de 14/12 ([AccCaptura]) e, na v91, das
 * anotações do Wesley dirigindo (18h40 às 19h00) contra a captura.
 */
data class Cena(
    /** km/h: as faixas andam nesse ritmo. */
    val speed: Double? = null,
    /** O ícone do ACC: 1 branco (ligado, esperando), 4 verde (ativo, controlando). */
    val accColor: Int? = null,
    /** A velocidade programada do ACC (km/h). */
    val accSet: Int? = null,
    /** A distância escolhida no volante, 1 a 4 (0 com o ACC não ativo). */
    val accGap: Int? = null,
    /**
     * O carro da frente como o painel mostra: 5 = faixa verde (distância segura), 4 = laranja, 3 = vermelha (muito perto);
     * 2 = nenhum carro (a constante da central NODISPLAY_FRONTCAR_DISTANCE; era o "carro fantasma" da v90). Vale com o ACC
     * desligado também. v92 (15/12: na v91 o carro verde apareceu uma vez só, e fora da hora do painel): o 6 também é carro
     * com a faixa verde. É o número que mais aparece seguindo um carro (14/12 12:57, com o ACC em 115 e o carro a 77 km/h;
     * 18:50, "o carrinho verde fica aceso" com 6, e sumiu quando virou 2). O 1 é carro sem a faixa (a constante
     * DISPLAY_FRONTCAR_NODISPLAY_DISTANCE).
     */
    val accLead: Int? = null,
    /** A posição na faixa: 1 no meio, 2 saindo pela esquerda, 3 saindo pela direita (o alerta de saída de faixa). */
    val lanePos: Int? = null,
    /** A seta: 1 apagada, 2/3 esquerda (toque curto/longo), 4/5 direita. */
    val turn: Int? = null,
    /** O pisca: 2 esquerda, 4 direita (a seta de um toque só aparece aqui, v91), 6 as duas (pisca-alerta). */
    val flash: Int? = null,
    /** A luz de freio: 1 acesa (3 apagada). */
    val brake: Int? = null,
    /** A luz de ré: 1 acesa (2 apagada). */
    val reverse: Int? = null,
    /** v91: as linhas da faixa como o painel: 1 vista (verde), 0 não vista (apagada), 3 sendo cruzada; null = sem leitura. */
    val leftLine: Int? = null,
    val rightLine: Int? = null,
) {
    val accActive: Boolean get() = accColor == 4
    val accStandby: Boolean get() = accColor == 1
    val left: Boolean get() = turn == 2 || turn == 3 || flash == 2 || flash == 6
    val right: Boolean get() = turn == 4 || turn == 5 || flash == 4 || flash == 6
    val braking: Boolean get() = brake == 1
    val reversing: Boolean get() = reverse == 1
    val departLeft: Boolean get() = lanePos == 2 || (leftLine ?: 0) >= 2
    val departRight: Boolean get() = lanePos == 3 || (rightLine ?: 0) >= 2

    /** O carro da frente a desenhar (v92: 1 sem faixa, 3 vermelha, 4 laranja, 5 e 6 verde), ou null (o painel não mostra). */
    val lead: Int? get() = accLead?.takeIf { it in LEAD_SHOWN }

    /** Quantas barras da distância acendem (1 a 4); null sem o ACC ativo. */
    val gap: Int? get() = accGap?.takeIf { accActive && it in 1..4 }

    /** O carro da frente em palavras, para o leitor de tela; null = o painel não mostra carro. */
    val leadText: String? get() = lead?.let { l -> LEAD_WORDS[l]?.let { "carro à frente: $it" } ?: "carro à frente" }

    companion object {
        /** v92: os números em que o painel mostra o carro da frente. */
        val LEAD_SHOWN = setOf(1, 3, 4, 5, 6)

        /**
         * Onde o carro da frente aparece em cada cor, em metros depois das barras da distância (ou do teto, sem elas): só
         * para o desenho (a central dá a cor, não os metros; a BYD não publica quantos metros é cada uma). v92: mais perto
         * que na v91 (o verde ficava a 20 m, pequeno lá no fundo); o 5 e o 6 no mesmo lugar, porque o painel mostra os dois
         * iguais.
         */
        val LEAD_AFTER_M = mapOf(1 to 8.0, 3 to 1.5, 4 to 4.0, 5 to 8.0, 6 to 8.0)
        val LEAD_WORDS = mapOf(3 to "muito perto", 4 to "atenção à distância", 5 to "distância segura", 6 to "distância segura")
    }
}

/**
 * Desenha a visão do carro: a estrada de três faixas em perspectiva, os traços andando no ritmo da velocidade, o carro
 * da frente no nível que a central dá, as barras da distância do ACC, o alerta de saída de faixa e o nosso sedã branco
 * visto de trás, com freio, setas, pisca-alerta e ré. O sedã é desenho nosso (de nenhum modelo de verdade), sem logo.
 *
 * Desenha só o que pedem: quem chama pede outro quadro em [nextFrameMs] (as faixas andando, a seta piscando, o carro
 * da frente chegando no lugar); parado, sem seta, não redesenha.
 */
internal class CenaArt(private val art: TelaArt) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    /** Metros andados, dentro de um traço mais o vão ([PATTERN_M]). */
    private var phase = 0.0
    private var lastAt = 0L
    private var leadD = Double.NaN

    /** Onde o sedã ficou no último desenho (para os números dos pneus em volta). */
    val carBox = RectF()

    /** Daqui a quantos ms pedir outro quadro; 0 = nada se mexe. */
    var nextFrameMs = 0L
        private set

    /**
     * A cena em [r]. [now] = relógio desde que a central ligou (ms); [moving] = a leitura está valendo (com ela parada,
     * as faixas param).
     */
    fun draw(c: Canvas, r: RectF, s: Cena, now: Long, moving: Boolean) {
        val dt = if (lastAt == 0L) 0.0 else (now - lastAt).coerceIn(0L, 200L) / 1000.0
        lastAt = now
        val v = if (moving) (s.speed ?: 0.0).coerceIn(0.0, 250.0) / 3.6 else 0.0
        phase = (phase + v * dt) % PATTERN_M
        val horizon = r.top + r.height() * 0.11f
        val bottom = r.bottom
        val depth = bottom - horizon
        val cx = r.centerX()
        // a faixa do carro embaixo: 282 de 812 deitada (o desenho aprovado); em pé, a visão é mais alta e a faixa (e o
        // carro) fica mais larga
        val laneBottom = min(r.width() * 0.42f, r.height() * 0.69f)
        val s0 = laneBottom / LANE_M.toFloat()
        fun k(d: Double) = (D0 / (D0 + d)).toFloat()
        fun y(d: Double) = horizon + depth * k(d)
        fun x(m: Double, d: Double) = cx + (m * s0 * k(d)).toFloat()
        /** A distância no chão que aparece na altura [py] da tela. */
        fun dAt(py: Float): Double = D0 * depth / (py - horizon).coerceAtLeast(1f) - D0

        // o nosso sedã: na beira de baixo, com três quartos da faixa (maior que a escala da estrada, como no desenho)
        val carW = laneBottom * 0.75f
        val sc = carW / SEDA_W
        val carH = (SEDA_Y1 - SEDA_Y0) * sc
        val left = cx - (SEDA_CX - SEDA_X0) * sc
        val top = bottom - r.height() * 0.02f - carH
        carBox.set(left, top, left + carW, top + carH)
        /** Os carros na mesma escala exagerada do nosso (a largura do desenho sobre a largura de um carro de verdade). */
        val carScale = carW / (CAR_WIDTH_M.toFloat() * s0)

        p.style = Paint.Style.FILL
        p.color = SKY
        c.drawRect(r, p)
        val far = 600.0
        val edge = 1.5 * LANE_M
        val half = 0.5 * LANE_M
        quad(c, ROAD, x(-edge, 0.0), bottom, x(-edge, far), y(far), x(edge, far), y(far), x(edge, 0.0), bottom)
        quad(c, OUR_LANE, x(-half, 0.0), bottom, x(-half, far), y(far), x(half, far), y(far), x(half, 0.0), bottom)
        for (m in listOf(-edge, edge)) strip(c, EDGE, m, 0.0, far, 0.16, ::x, ::y)
        // a nossa faixa: tracejada andando; v91: verde com a linha vista pela câmera e apagada sem ela, como no painel; a do
        // alerta de saída de faixa, contínua em âmbar
        for (side in listOf(-1, 1)) {
            val m = side * half
            if ((side < 0 && s.departLeft) || (side > 0 && s.departRight)) {
                strip(c, art.ambar, m, 0.0, far, 0.3, ::x, ::y)
            } else {
                val color = when (if (side < 0) s.leftLine else s.rightLine) {
                    1 -> LINE_SEEN
                    0 -> LINE_DIM
                    else -> LINE
                }
                var start = -phase
                while (start < 160.0) {
                    val a = maxOf(start, 0.0)
                    val b = minOf(start + DASH_M, 160.0)
                    if (b > a) strip(c, color, m, a, b, 0.15, ::x, ::y)
                    start += PATTERN_M
                }
            }
        }
        // as barras da distância do ACC, logo depois do teto do nosso carro (o chão mais perto fica escondido atrás dele)
        val barsFrom = maxOf(dAt(top) + 1.0, 4.0)
        val barsTo = barsFrom + 3 * BAR_STEP_M + BAR_M
        // o carro da frente (só nos números em que o painel mostra), chegando aos poucos no lugar da cor nova. v92: ele
        // continua um instante depois da última leitura com carro (a leitura vem a cada meio segundo e o número pisca entre
        // um carro e nenhum de uma leitura para a outra)
        val seen = s.lead
        if (seen != null) {
            heldLead = seen
            leadUntil = now + LEAD_HOLD_MS
        }
        val lead = seen ?: heldLead?.takeIf { now < leadUntil }
        if (lead == null) heldLead = null
        shownLead = lead
        val holding = seen == null && lead != null
        var settling = false
        if (lead == null) {
            leadD = Double.NaN
        } else {
            // depois das barras do ACC; sem elas, logo depois do teto (o "muito perto" fica perto mesmo)
            val target = (if (s.gap != null) barsTo else barsFrom) + Cena.LEAD_AFTER_M.getValue(lead)
            leadD = if (leadD.isNaN() || dt == 0.0) target else leadD + (target - leadD) * (1 - exp(-dt / 0.35))
            settling = kotlin.math.abs(leadD - target) > 0.3
            // a faixa no chão até ele, na cor do painel: clara perto de nós e forte embaixo dele (v92: o 1 é sem faixa)
            BAND[lead]?.let { band ->
                val w = 0.45 * LANE_M
                val d1 = barsFrom - 0.5
                val d2 = leadD
                if (d2 > d1) quad(c, band and 0x00FFFFFF or BAND_SOFT, x(-w, d1), y(d1), x(-w, d2), y(d2), x(w, d2), y(d2), x(w, d1), y(d1))
                val d0 = maxOf(d1, leadD - 1.6)
                quad(c, band, x(-w, d0), y(d0), x(-w, d2), y(d2), x(w, d2), y(d2), x(w, d0), y(d0))
            }
        }
        s.gap?.let { g ->
            val w = 0.42 * LANE_M
            for (i in 0 until 4) {
                val d = barsFrom + i * BAR_STEP_M
                quad(c, if (i < g) GREEN else BAR_OFF, x(-w, d), y(d), x(-w, d + BAR_M), y(d + BAR_M), x(w, d + BAR_M), y(d + BAR_M), x(w, d), y(d))
            }
        }
        if (lead != null) leadCar(c, cx, y(leadD), LEAD_WIDTH_M.toFloat() * s0 * k(leadD) * carScale * LEAD_SCALE)
        // v91: a seta de um toque (três piscadas) chega em um ou dois segundos de leitura: a tela segura um pouco mais
        if (s.left) leftUntil = now + SIGNAL_HOLD_MS
        if (s.right) rightUntil = now + SIGNAL_HOLD_MS
        val showLeft = now < leftUntil
        val showRight = now < rightUntil
        val blinkOn = (now / BLINK_MS) % 2 == 0L
        c.save()
        c.translate(left - SEDA_X0 * sc, top - SEDA_Y0 * sc)
        c.scale(sc, sc)
        Seda.draw(c, p, s, blinkOn, showLeft, showRight)
        c.restore()
        nextFrameMs = when {
            v > 0.3 || settling -> FRAME_MS
            showLeft || showRight -> BLINK_FRAME_MS
            // v92: segurando o carro da frente: um quadro quando acabar o tempo, para ele sumir
            holding -> (leadUntil - now).coerceAtLeast(FRAME_MS)
            else -> 0L
        }
    }

    /** v91: até quando a seta de cada lado continua piscando na tela (relógio de [draw]). */
    private var leftUntil = 0L
    private var rightUntil = 0L

    /** v92: o último carro da frente lido e até quando ele continua na tela sem leitura nova (relógio de [draw]). */
    private var heldLead: Int? = null
    private var leadUntil = 0L

    /** O carro da frente desenhado no último quadro (o número da central), ou null; para os testes. */
    internal var shownLead: Int? = null
        private set

    // ---------- v95: o mapa (a avenida à frente com o trânsito, pelo TomTom) ----------

    private val mapPath = Path()
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }

    /** Onde o desenho do mapa pôs o começo de cada trecho lento ou parado (um ponto na beira da via): x, y na tela e o nível. */
    internal val mapLabels = mutableListOf<Triple<Float, Float, Transito.Marca>>()

    /** O chão do mapa escurece até o horizonte (guardado: só muda com o tamanho da tela). */
    private var groundShader: LinearGradient? = null
    private var groundTop = 0f
    private var groundBottom = 0f

    /**
     * O mapa em perspectiva (o "mapa A" aprovado em 15/12): a avenida à frente com as curvas de verdade, a faixa do nosso
     * lado (o direito) na cor do trânsito de cada trecho e o nosso sedã embaixo. A distância vai num logaritmo: os
     * primeiros 400 m ocupam metade da altura e 1,5 km ainda aparece lá em cima. Sem a via ([v] sem pontos), uma avenida
     * reta, sem cor.
     */
    fun drawMapa(c: Canvas, r: RectF, v: Transito.Vista?, s: Cena, now: Long) {
        val horizon = r.top + r.height() * MAP_HORIZON
        val bottom = r.bottom
        val cx = r.centerX()
        val w0 = min(r.width() * 0.36f, r.height() * 0.70f)
        val logFar = ln(1.0 + MAP_FAR_M / MAP_ZS_M)
        fun t(z: Double): Float = (ln(1.0 + z.coerceAtLeast(0.0) / MAP_ZS_M) / logFar).toFloat().coerceIn(0f, 1f)
        fun y(z: Double): Float = horizon + (bottom - horizon) * (1f - t(z))
        fun x(xm: Double, z: Double): Float = cx + (xm * w0 / ROAD_HALF_M * (1f - 0.93f * t(z))).toFloat()

        p.style = Paint.Style.FILL
        p.color = SKY
        c.drawRect(r, p)
        if (groundShader == null || groundTop != horizon || groundBottom != bottom) {
            groundShader = LinearGradient(0f, horizon, 0f, bottom, SKY, MAP_GROUND, Shader.TileMode.CLAMP)
            groundTop = horizon
            groundBottom = bottom
        }
        p.shader = groundShader
        c.drawRect(r.left, horizon, r.right, bottom, p)
        p.shader = null
        // o afastamento da via para os lados diminui com a distância mais depressa que a largura da pista: só com a
        // perspectiva da pista, uma curva de 30 graus sai da tela antes de 300 m. Perto do carro fica igual.
        fun lateral(xm: Double, z: Double): Double {
            val zz = z.coerceAtLeast(0.0)
            return xm * MAP_SIDE_M / ((zz + MAP_SIDE_M) * (1.0 - 0.93 * t(zz)))
        }

        // a linha do meio da via (no referencial do carro), até onde a vista vai e sem voltar para trás
        val xs = mutableListOf<Double>()
        val zs = mutableListOf<Double>()
        val ds = mutableListOf<Double>()
        if (v != null && v.xs.size >= 2) {
            var maxZ = -1.0
            var acc = 0.0
            for (i in v.xs.indices) {
                val z = v.zs[i]
                if (i > 0) acc += hypot(v.xs[i] - v.xs[i - 1], v.zs[i] - v.zs[i - 1])
                if (z < maxZ - 5.0) break
                maxZ = maxOf(maxZ, z)
                xs += lateral(v.xs[i] - v.xs[0], z)
                zs += z
                ds += acc
                if (z > MAP_FAR_M) break
            }
        }
        if (xs.size < 2 || zs.max() < 20.0) {
            xs.clear(); zs.clear(); ds.clear()
            xs += 0.0; zs += 0.0; ds += 0.0
            xs += 0.0; zs += MAP_FAR_M; ds += MAP_FAR_M
        }
        // as bordas de cada lado: a linha do meio deslocada na direção perpendicular à via (no chão, em metros)
        val n = xs.size
        val nx = DoubleArray(n)
        val nz = DoubleArray(n)
        for (i in 0 until n) {
            val a = maxOf(0, i - 1)
            val b = minOf(n - 1, i + 1)
            val dx = xs[b] - xs[a]
            val dz = zs[b] - zs[a]
            val len = hypot(dx, dz).takeIf { it > 1e-6 } ?: 1.0
            // a normal para a direita de quem anda
            nx[i] = dz / len
            nz[i] = -dx / len
        }
        fun ribbon(from: Double, to: Double, i0: Int, i1: Int, color: Int) {
            mapPath.reset()
            for (i in i0..i1) {
                val px = x(xs[i] + nx[i] * from, zs[i] + nz[i] * from)
                val py = y(zs[i] + nz[i] * from)
                if (i == i0) mapPath.moveTo(px, py) else mapPath.lineTo(px, py)
            }
            for (i in i1 downTo i0) mapPath.lineTo(x(xs[i] + nx[i] * to, zs[i] + nz[i] * to), y(zs[i] + nz[i] * to))
            mapPath.close()
            p.style = Paint.Style.FILL
            p.color = color
            c.drawPath(mapPath, p)
        }
        // a avenida: a pista inteira, o canteiro do meio e as bordas
        ribbon(-ROAD_HALF_M, ROAD_HALF_M, 0, n - 1, MAP_ROAD)
        ribbon(-MEDIAN_HALF_M, MEDIAN_HALF_M, 0, n - 1, MAP_MEDIAN)
        // o trânsito do nosso lado, trecho a trecho
        mapLabels.clear()
        if (v != null) {
            for (m in v.marcas) {
                val color = when (m.nivel) {
                    Transito.Nivel.LIVRE -> GREEN
                    Transito.Nivel.LENTO -> MAP_SLOW
                    Transito.Nivel.PARADO, Transito.Nivel.FECHADO -> MAP_STOP
                    null -> continue
                }
                val f0 = ds.indexOfFirst { it >= m.de }
                val l1 = ds.indexOfLast { it <= m.ate }
                if (f0 < 0 || l1 < 0) continue
                val i0 = maxOf(0, f0 - 1)
                val i1 = minOf(n - 1, l1 + 1)
                if (i1 <= i0) continue
                ribbon(MEDIAN_HALF_M + 0.6, ROAD_HALF_M - 0.6, i0, i1, color and 0x00FFFFFF or MAP_TRAFFIC_ALPHA)
                // a borda de fora mais forte, como uma linha do trânsito
                mapPath.reset()
                for (i in i0..i1) {
                    val px = x(xs[i] + nx[i] * (ROAD_HALF_M - 0.3), zs[i] + nz[i] * (ROAD_HALF_M - 0.3))
                    val py = y(zs[i] + nz[i] * (ROAD_HALF_M - 0.3))
                    if (i == i0) mapPath.moveTo(px, py) else mapPath.lineTo(px, py)
                }
                dashPaint.pathEffect = null
                dashPaint.color = color
                dashPaint.strokeWidth = art.dp(4f)
                c.drawPath(mapPath, dashPaint)
                if (m.de > 20.0 && m.nivel != Transito.Nivel.LIVRE) {
                    val k = maxOf(0, ds.indexOfFirst { it >= m.de })
                    val lx = x(xs[k] + nx[k] * ROAD_HALF_M, zs[k] + nz[k] * ROAD_HALF_M)
                    val ly = y(zs[k] + nz[k] * ROAD_HALF_M)
                    if (lx in r.left..r.right && ly in r.top..r.bottom) mapLabels += Triple(lx, ly, m)
                }
            }
        }
        // as bordas e as faixas tracejadas
        fun line(off: Double, color: Int, width: Float, dashed: Boolean) {
            mapPath.reset()
            for (i in 0 until n) {
                val px = x(xs[i] + nx[i] * off, zs[i] + nz[i] * off)
                val py = y(zs[i] + nz[i] * off)
                if (i == 0) mapPath.moveTo(px, py) else mapPath.lineTo(px, py)
            }
            dashPaint.color = color
            dashPaint.strokeWidth = width
            dashPaint.pathEffect = if (dashed) android.graphics.DashPathEffect(floatArrayOf(art.dp(14f), art.dp(18f)), 0f) else null
            c.drawPath(mapPath, dashPaint)
        }
        line(-ROAD_HALF_M, EDGE, art.dp(2f), false)
        line(ROAD_HALF_M, EDGE, art.dp(2f), false)
        line(LANE_DIV_M, LINE and 0x00FFFFFF or 0x99000000.toInt(), art.dp(2.5f), true)
        line(-LANE_DIV_M, LINE and 0x00FFFFFF or 0x4D000000, art.dp(2.5f), true)
        dashPaint.pathEffect = null

        // o nosso sedã na faixa da esquerda do nosso lado, embaixo
        val laneX = x(xs[0] + LANE_OUR_M, 0.0)
        val carW = w0 * 0.45f
        val sc = carW / SEDA_W
        val carH = (SEDA_Y1 - SEDA_Y0) * sc
        val left = laneX - (SEDA_CX - SEDA_X0) * sc
        val top = bottom - r.height() * 0.02f - carH
        carBox.set(left, top, left + carW, top + carH)
        if (s.left) leftUntil = now + SIGNAL_HOLD_MS
        if (s.right) rightUntil = now + SIGNAL_HOLD_MS
        val showLeft = now < leftUntil
        val showRight = now < rightUntil
        val blinkOn = (now / BLINK_MS) % 2 == 0L
        c.save()
        c.translate(left - SEDA_X0 * sc, top - SEDA_Y0 * sc)
        c.scale(sc, sc)
        Seda.draw(c, p, s, blinkOn, showLeft, showRight)
        c.restore()
        nextFrameMs = if (showLeft || showRight) BLINK_FRAME_MS else 0L
    }

    /** Uma faixa pintada no chão de [d1] a [d2] metros, com [wM] metros de largura, centrada em [m]. */
    private fun strip(
        c: Canvas, color: Int, m: Double, d1: Double, d2: Double, wM: Double,
        x: (Double, Double) -> Float, y: (Double) -> Float,
    ) {
        quad(c, color, x(m - wM / 2, d1), y(d1), x(m - wM / 2, d2), y(d2), x(m + wM / 2, d2), y(d2), x(m + wM / 2, d1), y(d1))
    }

    private fun quad(c: Canvas, color: Int, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float, x4: Float, y4: Float) {
        path.reset()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        path.lineTo(x4, y4)
        path.close()
        p.style = Paint.Style.FILL
        p.color = color
        c.drawPath(path, p)
    }

    /** O carro da frente, de trás, simples, em verde como no painel: [cx] no meio, [by] a base, [w] a largura. */
    private fun leadCar(c: Canvas, cx: Float, by: Float, w: Float) {
        val h = w * 0.52f
        p.style = Paint.Style.FILL
        p.color = SHADOW
        c.drawOval(cx - w * 0.58f, by - h * 0.10f, cx + w * 0.58f, by + h * 0.10f, p)
        path.reset()
        path.moveTo(cx - w * 0.36f, by - h * 0.62f)
        path.lineTo(cx - w * 0.27f, by - h)
        path.lineTo(cx + w * 0.27f, by - h)
        path.lineTo(cx + w * 0.36f, by - h * 0.62f)
        path.close()
        p.color = LEAD_GLASS
        c.drawPath(path, p)
        // v91: verde, como o carrinho do painel
        p.color = LEAD_BODY
        c.drawRoundRect(cx - w / 2, by - h * 0.66f, cx + w / 2, by - h * 0.02f, w * 0.1f, w * 0.1f, p)
        p.color = TAIL
        c.drawRoundRect(cx - w * 0.46f, by - h * 0.50f, cx - w * 0.28f, by - h * 0.40f, w * 0.03f, w * 0.03f, p)
        c.drawRoundRect(cx + w * 0.28f, by - h * 0.50f, cx + w * 0.46f, by - h * 0.40f, w * 0.03f, w * 0.03f, p)
        // v92: um contorno claro, para o carro verde não sumir em cima da faixa verde
        p.style = Paint.Style.STROKE
        p.strokeWidth = maxOf(art.dp(1.5f), w * 0.035f)
        p.color = LEAD_EDGE
        c.drawPath(path, p)
        c.drawRoundRect(cx - w / 2, by - h * 0.66f, cx + w / 2, by - h * 0.02f, w * 0.1f, w * 0.1f, p)
        p.style = Paint.Style.FILL
    }

    /** O nosso sedã branco, de trás (desenho próprio, nas medidas de um quadro 600 x 486). */
    private object Seda {
        private fun pathOf(d: String): Path = svgPath(d)

        private val shadow = RectF(50f, 438f, 550f, 466f)
        private val tyres = listOf(RectF(96f, 392f, 158f, 450f), RectF(442f, 392f, 504f, 450f))
        private val mirrors = listOf(pathOf("M82 238 Q62 236 58 250 Q60 262 84 260 Z"), pathOf("M518 238 Q538 236 542 250 Q540 262 516 260 Z"))
        private val cabin = pathOf("M150 252 Q160 176 214 160 Q300 146 386 160 Q440 176 450 252 Z")
        private val glass = pathOf("M172 248 Q182 192 226 178 Q300 167 374 178 Q418 192 428 248 Z")
        private val shine = pathOf("M196 226 Q300 200 404 226 L407 236 Q300 212 193 236 Z")
        private val fin = pathOf("M288 152 Q300 130 312 152 Z")
        private val body = pathOf("M90 250 Q300 236 510 250 Q526 252 528 272 L530 380 Q530 402 508 404 L92 404 Q70 402 70 380 L72 272 Q74 252 90 250 Z")
        private val shoulder = pathOf("M73 304 Q300 294 527 304 L527 314 Q300 304 73 314 Z")
        private val trunkLine = pathOf("M120 256 Q300 246 480 256")
        private val lowLine = pathOf("M130 332 Q300 338 470 332")
        private val clusterL = pathOf("M84 274 L168 276 Q176 278 172 288 L164 298 L86 296 Q78 294 78 286 Z")
        private val clusterR = pathOf("M516 274 L432 276 Q424 278 428 288 L436 298 L514 296 Q522 294 522 286 Z")
        private val bumper = pathOf("M72 364 Q300 374 528 364 L530 384 Q530 404 508 406 L92 406 Q70 404 70 384 Z")
        // as setas do lado do vidro, acima dos números dos pneus
        private val arrowL = pathOf("M140 176 L106 204 L140 232 Z")
        private val arrowR = pathOf("M460 176 L494 204 L460 232 Z")

        fun draw(c: Canvas, p: Paint, s: Cena, blinkOn: Boolean, left: Boolean, right: Boolean) {
            p.style = Paint.Style.FILL
            p.color = SHADOW
            c.drawOval(shadow, p)
            p.color = TYRE
            for (t in tyres) c.drawRoundRect(t, 12f, 12f, p)
            p.color = WHITE_SHADE
            for (m in mirrors) c.drawPath(m, p)
            c.drawPath(cabin, p)
            p.color = GLASS
            c.drawPath(glass, p)
            p.color = GLASS_SHINE
            c.drawPath(shine, p)
            p.color = GLASS
            c.drawPath(fin, p)
            p.color = WHITE
            c.drawPath(body, p)
            p.color = WHITE_BAND
            c.drawPath(shoulder, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2f
            p.color = PANEL_LINE
            c.drawPath(trunkLine, p)
            c.drawPath(lowLine, p)
            p.style = Paint.Style.FILL
            // a barra de luz de ponta a ponta e as lanternas: acesas sempre (como andando à noite), fortes e com brilho em
            // volta no freio
            if (s.braking) {
                p.color = BRAKE_GLOW
                c.drawRoundRect(80f, 264f, 520f, 308f, 20f, 20f, p)
            }
            val tail = if (s.braking) BRAKE else TAIL
            p.color = tail
            c.drawRoundRect(96f, 282f, 504f, 290f, 4f, 4f, p)
            p.color = if (left && blinkOn) AMBER else tail
            c.drawPath(clusterL, p)
            p.color = if (right && blinkOn) AMBER else tail
            c.drawPath(clusterR, p)
            if (s.braking) {
                p.color = BRAKE
                c.drawRoundRect(270f, 170f, 330f, 177f, 3f, 3f, p)
            }
            p.color = PLATE
            c.drawRoundRect(252f, 314f, 348f, 348f, 4f, 4f, p)
            p.color = PLATE_BAND
            c.drawRect(253f, 315f, 347f, 323f, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2f
            p.color = PLATE_EDGE
            c.drawRoundRect(252f, 314f, 348f, 348f, 4f, 4f, p)
            p.style = Paint.Style.FILL
            p.color = WHITE_LOW
            c.drawPath(bumper, p)
            p.color = DIFFUSER
            c.drawRoundRect(180f, 386f, 420f, 398f, 6f, 6f, p)
            p.color = REFLECTOR
            c.drawRoundRect(100f, 372f, 140f, 378f, 3f, 3f, p)
            c.drawRoundRect(460f, 372f, 500f, 378f, 3f, 3f, p)
            if (s.reversing) {
                p.color = REVERSE_LIGHT
                c.drawRoundRect(196f, 384f, 256f, 400f, 6f, 6f, p)
            }
            if (blinkOn) {
                p.color = AMBER
                if (left) c.drawPath(arrowL, p)
                if (right) c.drawPath(arrowR, p)
            }
        }
    }

    companion object {
        /** Largura de uma faixa (m). */
        const val LANE_M = 3.5
        /** O traço e o vão das faixas na estrada (m): 4 de traço a cada 12. */
        const val DASH_M = 4.0
        const val PATTERN_M = 12.0
        /** A perspectiva: a esta distância (m) a estrada está na metade do caminho até o horizonte. */
        const val D0 = 8.0
        /** As barras da distância do ACC: meio metro de espessura, uma a cada 2,5 m. */
        const val BAR_M = 0.5
        const val BAR_STEP_M = 2.5
        /** A largura de um carro de verdade (o nosso e o da frente), para a escala do desenho. */
        const val CAR_WIDTH_M = 1.9
        const val LEAD_WIDTH_M = 1.85
        /** v92: o carro da frente um quarto maior que a escala da estrada (na v91 ficava miúdo). */
        const val LEAD_SCALE = 1.25f
        /** v92: quanto tempo o carro da frente continua na tela depois da última leitura com carro. */
        const val LEAD_HOLD_MS = 600L

        const val FRAME_MS = 33L
        const val BLINK_MS = 340L
        const val BLINK_FRAME_MS = 120L

        /** O quadro do desenho do sedã (sem a sombra embaixo e com os retrovisores). */
        const val SEDA_X0 = 58f
        const val SEDA_Y0 = 128f
        const val SEDA_Y1 = 466f
        const val SEDA_CX = 300f
        const val SEDA_W = 484f

        const val SKY = 0xFF0A111E.toInt()
        const val ROAD = 0xFF14213A.toInt()
        const val OUR_LANE = 0xFF17263F.toInt()
        const val EDGE = 0xFF4A5C78.toInt()
        const val LINE = 0xFFDCE6F2.toInt()
        const val GREEN = 0xFF3BCB7A.toInt()
        const val BAR_OFF = 0xFF2A3B57.toInt()
        const val SHADOW = 0xFF05090F.toInt()
        const val LEAD_BODY = 0xFF34B06E.toInt()
        const val LEAD_GLASS = 0xFF1B4A33.toInt()
        const val LEAD_EDGE = 0xFFE8FFF1.toInt()

        /** A faixa no chão até o carro da frente, nas cores do painel (5 e 6 verde, 4 laranja, 3 vermelha; o 1 sem faixa). */
        val BAND = mapOf(6 to 0xFF3BCB7A.toInt(), 5 to 0xFF3BCB7A.toInt(), 4 to 0xFFFF8A3D.toInt(), 3 to 0xFFE5484D.toInt())
        /** A transparência da faixa perto de nós (o mesmo tom, bem mais fraco). */
        const val BAND_SOFT = 0x4D000000

        /** v91: as linhas da faixa como o painel: verde com a linha vista, apagada sem ela. */
        const val LINE_SEEN = 0xFF5BE09A.toInt()
        const val LINE_DIM = 0xFF33445E.toInt()

        /** v91: a seta continua piscando na tela até 1,2 s depois da última leitura acesa. */
        const val SIGNAL_HOLD_MS = 1_200L
        const val TAIL = 0xFFBF3A40.toInt()
        const val BRAKE = 0xFFFF3B3B.toInt()
        const val BRAKE_GLOW = 0x55FF3B3B
        const val AMBER = 0xFFF5B841.toInt()
        const val TYRE = 0xFF0F141C.toInt()
        const val WHITE = 0xFFF5F8FB.toInt()
        const val WHITE_SHADE = 0xFFEEF2F6.toInt()
        const val WHITE_BAND = 0xFFE6ECF2.toInt()
        const val WHITE_LOW = 0xFFDCE3EA.toInt()
        const val PANEL_LINE = 0xFFCDD6E0.toInt()
        const val GLASS = 0xFF1B2636.toInt()
        const val GLASS_SHINE = 0xFF2A3A50.toInt()
        const val PLATE = 0xFFF7F9FB.toInt()
        const val PLATE_BAND = 0xFF1F5FAE.toInt()
        const val PLATE_EDGE = 0xFF9AA6B4.toInt()
        const val DIFFUSER = 0xFF2A3340.toInt()
        const val REFLECTOR = 0xFFA8383C.toInt()
        const val REVERSE_LIGHT = 0xFFFFFFFF.toInt()

        // v95: o mapa
        /** O horizonte do mapa (a fração da altura): mais céu que a visão do carro, para caber 1,5 km de via. */
        const val MAP_HORIZON = 0.17f
        /** A vista do mapa vai até 1,6 km; a escala de distância é um logaritmo com este passo. */
        const val MAP_FAR_M = 1_600.0
        const val MAP_ZS_M = 80.0
        /** Quanto a via encolhe para os lados com a distância (metros): a 300 m, um sexto do que seria. */
        const val MAP_SIDE_M = 30.0
        /** A avenida desenhada: 16 m de pista (duas faixas de cada lado) e um canteiro de 2 m. */
        const val ROAD_HALF_M = 8.0
        const val MEDIAN_HALF_M = 1.0
        /** O nosso lado tem duas faixas (de 1 a 4,5 m e de 4,5 a 8 m do meio); o carro vai no meio da de dentro. */
        const val LANE_DIV_M = 4.5
        const val LANE_OUR_M = 2.75
        const val MAP_GROUND = 0xFF0F1828.toInt()
        const val MAP_ROAD = 0xFF223050.toInt()
        const val MAP_MEDIAN = 0xFF33445F.toInt()
        const val MAP_SLOW = 0xFFFF8A3D.toInt()
        const val MAP_STOP = 0xFFE5484D.toInt()
        const val MAP_TRAFFIC_ALPHA = 0x66000000
    }
}

/**
 * Um caminho no formato do SVG, só com o que o desenho do sedã usa: M (move), L (linha), Q (curva) e Z (fecha), em
 * coordenadas absolutas.
 */
internal fun svgPath(d: String): Path {
    val path = Path()
    val tokens = Regex("[MLQZmlqz]|-?\\d+(?:\\.\\d+)?").findAll(d).map { it.value }.toList()
    var i = 0
    var cmd = 'M'
    fun num(): Float = tokens[i++].toFloat()
    while (i < tokens.size) {
        val t = tokens[i]
        if (t.length == 1 && t[0].isLetter()) {
            cmd = t[0].uppercaseChar()
            i++
            if (cmd == 'Z') {
                path.close()
                continue
            }
        }
        when (cmd) {
            'M' -> {
                path.moveTo(num(), num())
                cmd = 'L'
            }
            'L' -> path.lineTo(num(), num())
            'Q' -> path.quadTo(num(), num(), num(), num())
            else -> i++
        }
    }
    return path
}
