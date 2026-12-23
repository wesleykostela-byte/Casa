package com.wesley.carhome

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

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

    // ---------- v96: o mapa 3D (as ruas por perto e o trânsito, pelo TomTom) ----------

    private val m3Path = Path()
    private val m3Line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.ROUND
    }
    private val m3Text = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fogShader: LinearGradient? = null
    private var fogTop = 0f
    private var fogBottom = 0f

    /** Onde o desenho pôs o começo de cada trecho lento ou parado da nossa via (um ponto na beira): x, y e a marca. */
    internal val mapLabels = mutableListOf<Triple<Float, Float, Transito.Marca>>()

    /** Para os testes: a largura da nossa faixa e a do carro no último desenho (px), e onde ficou o meio do carro. */
    internal var lastLanePx = 0f
        private set
    internal var lastCarPx = 0f
        private set
    internal var lastCarCx = 0f
        private set
    internal var lastLaneCx = 0f
        private set

    // a câmera do último desenho
    private var pf = 0.0
    private var pcx = 0.0
    private var pcy = 0.0
    private var psin = 0.0
    private var pcos = 0.0
    /** v130: a altura e a distância da câmera (com a rota, ela se afasta para ver mais longe). */
    private var camH = M3_HC
    private var camB = M3_BC

    private fun dep(z: Double) = maxOf(camH * psin + (z + camB) * pcos, 1.0)
    private fun px(x: Double, z: Double): Float = (pcx + pf * x / dep(z)).toFloat()
    private fun py(z: Double): Float = (pcy - pf * (-camH * pcos + (z + camB) * psin) / dep(z)).toFloat()

    // um pedaço de linha cortado entre a frente e o fundo da vista (reaproveitado a cada desenho)
    private var bx = DoubleArray(256)
    private var bz = DoubleArray(256)
    private var bn = 0

    private fun push(x: Double, z: Double) {
        if (bn == bx.size) {
            bx = bx.copyOf(bn * 2)
            bz = bz.copyOf(bn * 2)
        }
        bx[bn] = x
        bz[bn] = z
        bn++
    }

    /** Corta a linha entre [zMin] e [zMax] (metros à frente) e chama [draw] para cada pedaço que fica ([bx], [bz], [bn]). */
    private inline fun pedacos(xs: DoubleArray, zs: DoubleArray, zMin: Double, zMax: Double, draw: () -> Unit) {
        bn = 0
        for (i in xs.indices) {
            val inside = zs[i] in zMin..zMax
            if (i > 0) {
                val before = zs[i - 1] in zMin..zMax
                if (before != inside) {
                    val zb = if (inside) (if (zs[i - 1] < zMin) zMin else zMax) else (if (zs[i] < zMin) zMin else zMax)
                    val t = (zb - zs[i - 1]) / (zs[i] - zs[i - 1])
                    push(xs[i - 1] + t * (xs[i] - xs[i - 1]), zb)
                    if (!inside) {
                        if (bn >= 2) draw()
                        bn = 0
                    }
                } else if (!inside && ((zs[i - 1] < zMin && zs[i] > zMax) || (zs[i - 1] > zMax && zs[i] < zMin))) {
                    // o segmento atravessa a vista inteira
                    val t1 = (zMin - zs[i - 1]) / (zs[i] - zs[i - 1])
                    val t2 = (zMax - zs[i - 1]) / (zs[i] - zs[i - 1])
                    val (a, b) = if (t1 < t2) t1 to t2 else t2 to t1
                    push(xs[i - 1] + a * (xs[i] - xs[i - 1]), zs[i - 1] + a * (zs[i] - zs[i - 1]))
                    push(xs[i - 1] + b * (xs[i] - xs[i - 1]), zs[i - 1] + b * (zs[i] - zs[i - 1]))
                    draw()
                    bn = 0
                }
            }
            if (inside) push(xs[i], zs[i])
        }
        if (bn >= 2) draw()
    }

    // a normal do último [normal] (sem criar objetos a cada ponto)
    private var nx = 0.0
    private var nz = 0.0

    /** A normal para a direita de quem anda, no ponto [i] do pedaço atual, em [nx], [nz]. */
    private fun normal(i: Int) {
        val a = maxOf(0, i - 1)
        val b = minOf(bn - 1, i + 1)
        val dx = bx[b] - bx[a]
        val dz = bz[b] - bz[a]
        val len = hypot(dx, dz)
        if (len <= 1e-6) {
            nx = 1.0
            nz = 0.0
        } else {
            nx = dz / len
            nz = -dx / len
        }
    }

    /** A fita entre [a] e [b] metros para a direita da linha do pedaço atual, pintada de [color]. */
    private fun fita(c: Canvas, a: Double, b: Double, color: Int) {
        m3Path.reset()
        for (i in 0 until bn) {
            normal(i)
            val x = px(bx[i] + nx * a, bz[i] + nz * a)
            val y = py(bz[i] + nz * a)
            if (i == 0) m3Path.moveTo(x, y) else m3Path.lineTo(x, y)
        }
        for (i in bn - 1 downTo 0) {
            normal(i)
            m3Path.lineTo(px(bx[i] + nx * b, bz[i] + nz * b), py(bz[i] + nz * b))
        }
        m3Path.close()
        p.style = Paint.Style.FILL
        p.color = color
        c.drawPath(m3Path, p)
    }

    /** A linha do pedaço atual deslocada [off] metros para a direita (tracejada ou não). */
    private fun linha(c: Canvas, off: Double, color: Int, width: Float, dashed: Boolean) {
        m3Path.reset()
        for (i in 0 until bn) {
            normal(i)
            val x = px(bx[i] + nx * off, bz[i] + nz * off)
            val y = py(bz[i] + nz * off)
            if (i == 0) m3Path.moveTo(x, y) else m3Path.lineTo(x, y)
        }
        m3Line.color = color
        m3Line.strokeWidth = width
        m3Line.pathEffect = if (dashed) dashEffect else null
        c.drawPath(m3Path, m3Line)
        m3Line.pathEffect = null
    }

    private val dashEffect = android.graphics.DashPathEffect(floatArrayOf(art.dp(12f), art.dp(14f)), 0f)

    /** O pedaço de [xs], [zs] de [de] a [ate] metros ao longo da linha (a partir do primeiro ponto). */
    private fun trecho(xs: DoubleArray, zs: DoubleArray, de: Double, ate: Double): Pair<DoubleArray, DoubleArray>? {
        val ox = ArrayList<Double>()
        val oz = ArrayList<Double>()
        var acc = 0.0
        for (i in 1 until xs.size) {
            val len = hypot(xs[i] - xs[i - 1], zs[i] - zs[i - 1])
            val a = acc
            val b = acc + len
            if (len > 1e-6 && b >= de && a <= ate) {
                val t0 = ((de - a) / len).coerceIn(0.0, 1.0)
                val t1 = ((ate - a) / len).coerceIn(0.0, 1.0)
                if (ox.isEmpty()) {
                    ox += xs[i - 1] + t0 * (xs[i] - xs[i - 1])
                    oz += zs[i - 1] + t0 * (zs[i] - zs[i - 1])
                }
                ox += xs[i - 1] + t1 * (xs[i] - xs[i - 1])
                oz += zs[i - 1] + t1 * (zs[i] - zs[i - 1])
            }
            acc = b
            if (acc > ate) break
        }
        return if (ox.size >= 2) ox.toDoubleArray() to oz.toDoubleArray() else null
    }

    private fun corDo(n: Transito.Nivel): Int = when (n) {
        Transito.Nivel.LIVRE -> GREEN
        Transito.Nivel.LENTO -> MAP_SLOW
        Transito.Nivel.PARADO, Transito.Nivel.FECHADO -> MAP_STOP
    }

    /**
     * O mapa 3D (v96): as ruas por perto vistas de cima e de trás do carro, girando com ele, com o trânsito colorido em
     * todas as ruas que o TomTom conhece. A via em que o carro está aparece larga, com uma faixa só do nosso lado (a do
     * carro, pedido do Wesley em 15/12: "deixa uma pista só nele, centraliza e o carro cabe certinho"), pintada pelo
     * trânsito dela. Sem a via ([v] sem ruas), uma via reta, sem cor.
     */
    fun drawMapa3D(c: Canvas, r: RectF, v: MapaRuas.Vista?, s: Cena, now: Long) {
        // v97: o mapa é desenhado numa imagem só quando a vista muda (1 vez por segundo, andando); a cada quadro vai só a
        // imagem e o carro por cima. Em 15/12 a memória do app subiu de 145 para 320 MB em 5 minutos com o mapa: cada
        // quadro desenhava centenas de caminhos novos na tela.
        // v130: com a rota, a imagem tem uma sobra dos lados e embaixo, porque entre uma vista e a outra ela anda e gira com o
        // carro
        val passeio = v?.rota?.passeio
        mapSobra = if (passeio != null) (r.width() * M3_SOBRA).toInt() else 0
        mapSobraBaixo = if (passeio != null) (r.height() * M3_SOBRA_BAIXO).toInt() else 0
        val w = r.width().toInt().coerceAtLeast(1) + 2 * mapSobra
        val h = r.height().toInt().coerceAtLeast(1) + mapSobraBaixo
        var bmp = mapBmp
        if (bmp == null || bmp.width != w || bmp.height != h) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
            mapBmp = bmp
            mapCanvas = Canvas(bmp)
            mapFor = null
        }
        val key = v ?: SEM_VISTA
        if (mapFor !== key || mapLeft != r.left || mapTop != r.top || mapEvitar != m3Evitar) {
            val bc = mapCanvas!!
            bc.save()
            bc.translate(mapSobra - r.left, -r.top)
            val t0 = System.nanoTime()
            desenharMapa3D(bc, r, v)
            if (passeio != null) TempoDoMapa.mais(System.nanoTime() - t0)
            bc.restore()
            mapFor = key
            mapLeft = r.left
            mapTop = r.top
            mapEvitar.set(m3Evitar)
            mapasDesenhados++
        }
        val andando = if (passeio == null) {
            c.drawBitmap(bmp, r.left, r.top, null)
            false
        } else {
            mapaAndando(c, r, bmp, v.rota, passeio, now)
        }
        // o nosso sedã no meio da nossa faixa (a cada quadro: as setas piscam)
        if (s.left) leftUntil = now + SIGNAL_HOLD_MS
        if (s.right) rightUntil = now + SIGNAL_HOLD_MS
        val showLeft = now < leftUntil
        val showRight = now < rightUntil
        val blinkOn = (now / BLINK_MS) % 2 == 0L
        c.save()
        c.translate(carBox.left - SEDA_X0 * carSc, carBox.top - SEDA_Y0 * carSc)
        c.scale(carSc, carSc)
        Seda.draw(c, p, s, blinkOn, showLeft, showRight)
        c.restore()
        nextFrameMs = if (andando) FRAME_MS else if (showLeft || showRight) BLINK_FRAME_MS else 0L
    }

    // ---------- v130: o mapa da rota andando liso ----------

    // a vista que está na tela e o que falta acertar com ela (metros de Mercator, graus e o afastamento da câmera)
    private var passeioDe: Passeio? = null
    private var erroX = 0.0
    private var erroY = 0.0
    private var erroRumo = 0.0
    private var erroLonge = 0.0
    private var erroEm = 0L
    private var longeDe = 1.0
    /** Para os testes: de onde o último quadro foi visto. */
    internal var naTela: Pose? = null
        private set
    private val movimento = Matrix()
    private val deOnde = FloatArray(8)
    private val paraOnde = FloatArray(8)
    private val lisa = Paint(Paint.FILTER_BITMAP_FLAG)

    /** O giro de [a] para [b] graus, pelo lado mais curto (positivo = para a direita). */
    private fun giro(a: Double, b: Double): Double = ((b - a) % 360.0 + 540.0) % 360.0 - 180.0

    /**
     * A imagem do mapa é desenhada duas vezes por segundo; entre uma e outra ela é levada para onde o carro está em [now]. O
     * chão é plano: para ele, andar, girar e afastar a câmera são só uma mudança de perspectiva da mesma imagem. Quando chega
     * uma vista nova, a diferença entre onde a tela estava e a conta nova some em meio segundo, sem pulo. Devolve se ainda há
     * movimento (é preciso outro quadro).
     */
    private fun mapaAndando(c: Canvas, r: RectF, bmp: Bitmap, t: RotaNaVista, ps: Passeio, now: Long): Boolean {
        val alvo = ps.poseEm(now)
        fun resto() = exp(-(now - erroEm).coerceAtLeast(0L) / ACERTO_MS)
        val antes = passeioDe
        if (ps !== antes) {
            val f = resto()
            if (antes != null && now - antes.em < 3_000L) {
                val a = antes.poseEm(now)
                erroX = alvo.cx - (a.cx - erroX * f)
                erroY = alvo.cy - (a.cy - erroY * f)
                erroRumo = giro(a.rumo - erroRumo * f, alvo.rumo)
                erroLonge = t.escala - (longeDe - erroLonge * f)
            }
            // outra rota, ou o GPS achando o carro em outro lugar: vai direto
            if (antes == null || now - antes.em >= 3_000L || hypot(erroX, erroY) * alvo.k > 60.0 || abs(erroRumo) > 75.0) {
                erroX = 0.0
                erroY = 0.0
                erroRumo = 0.0
                erroLonge = 0.0
            }
            erroEm = now
            longeDe = t.escala
            passeioDe = ps
        }
        val f = resto()
        val x = alvo.cx - erroX * f
        val y = alvo.cy - erroY * f
        val rumo = alvo.rumo - erroRumo * f
        val longe = longeDe - erroLonge * f
        levar(r, ps.base, t.escala, x, y, rumo, longe)
        naTela = Pose(x, y, alvo.k, rumo)
        p.style = Paint.Style.FILL
        p.color = M3_GROUND
        c.drawRect(r, p)
        c.save()
        c.clipRect(r)
        c.concat(movimento)
        c.drawBitmap(bmp, 0f, 0f, lisa)
        c.restore()
        nevoa(c, r)
        val falta = (hypot(erroX, erroY) * alvo.k + abs(erroRumo) + abs(erroLonge) * 40.0) * f
        return (ps.kmh >= 1.0 && now - ps.em < 1_500L) || falta > 0.4
    }

    /**
     * Põe em [movimento] a perspectiva que leva a imagem desenhada de [base] (com a câmera em [longeBase]) para a tela vista
     * de ([x], [y]) olhando para [rumo], com a câmera em [longe]: quatro pontos do chão, antes e depois.
     */
    private fun levar(r: RectF, base: Pose, longeBase: Double, x: Double, y: Double, rumo: Double, longe: Double) {
        val leste = (x - base.cx) * base.k
        val norte = (y - base.cy) * base.k
        val b = Math.toRadians(base.rumo)
        val aoLado = leste * cos(b) - norte * sin(b)
        val adiante = leste * sin(b) + norte * cos(b)
        val g = Math.toRadians(giro(base.rumo, rumo))
        fun ponto(i: Int): Pair<Double, Double> =
            (if (i == 0 || i == 3) -110.0 else 110.0) * longeBase to (if (i < 2) 0.0 else 380.0) * longeBase
        camera(r, longeBase, true)
        for (i in 0..3) {
            val (px0, pz0) = ponto(i)
            deOnde[2 * i] = px(px0, pz0) - r.left + mapSobra
            deOnde[2 * i + 1] = py(pz0) - r.top
        }
        camera(r, longe, true)
        for (i in 0..3) {
            val (px0, pz0) = ponto(i)
            val dx = px0 - aoLado
            val dz = pz0 - adiante
            val xn = dx * cos(g) - dz * sin(g)
            val zn = dx * sin(g) + dz * cos(g)
            paraOnde[2 * i] = px(xn, zn)
            paraOnde[2 * i + 1] = py(zn)
        }
        camera(r, longeBase, true)
        if (!movimento.setPolyToPoly(deOnde, 0, paraOnde, 0, 4)) movimento.setTranslate(r.left - mapSobra, r.top)
    }

    /** Para os testes: onde um ponto do chão (metros vistos da base) aparece na tela pela imagem levada. */
    internal fun levado(r: RectF, base: Pose, longeBase: Double, x: Double, y: Double, rumo: Double, longe: Double, gx: Double, gz: Double): FloatArray {
        mapSobra = (r.width() * M3_SOBRA).toInt()
        levar(r, base, longeBase, x, y, rumo, longe)
        val pt = floatArrayOf(px(gx, gz) - r.left + mapSobra, py(gz) - r.top)
        movimento.mapPoints(pt)
        return pt
    }

    /** Para os testes: onde o mesmo ponto apareceria com o mapa desenhado de novo dali. */
    internal fun direto(r: RectF, longe: Double, gx: Double, gz: Double): FloatArray {
        camera(r, longe, true)
        return floatArrayOf(px(gx, gz), py(gz))
    }

    /** A névoa no alto do mapa: a distância some. */
    private fun nevoa(c: Canvas, r: RectF) {
        val fogB = r.top + r.height() * 0.26f
        if (fogShader == null || fogTop != r.top || fogBottom != fogB) {
            fogShader = LinearGradient(0f, r.top, 0f, fogB, SKY, SKY and 0x00FFFFFF, Shader.TileMode.CLAMP)
            fogTop = r.top
            fogBottom = fogB
        }
        p.shader = fogShader
        c.drawRect(r.left, r.top, r.right, fogB, p)
        p.shader = null
    }

    /** Põe a câmera do mapa: [longe] vezes mais longe que a de sempre; devolve quantos pixels tem um metro no carro. */
    private fun camera(r: RectF, longe: Double, naRota: Boolean): Double {
        val h = r.height()
        camH = M3_HC * longe
        camB = M3_BC * longe
        pf = M3_F * h / M3_REF_H
        psin = sin(Math.toRadians(M3_TH))
        pcos = cos(Math.toRadians(M3_TH))
        val d0 = camH * psin + camB * pcos
        val v0 = -camH * pcos + camB * psin
        pcx = r.centerX().toDouble()
        pcy = r.top + h * (if (naRota) M3_YCAR_ROTA else M3_YCAR) + pf * v0 / d0
        return pf / d0
    }

    // v97: a imagem do mapa e para que vista ela foi desenhada
    private var mapBmp: Bitmap? = null
    private var mapCanvas: Canvas? = null
    private var mapFor: Any? = null
    private var mapLeft = 0f
    private var mapTop = 0f
    private val mapEvitar = RectF()
    /** v130: quantos pixels a imagem tem a mais de cada lado e embaixo (só com a rota andando). */
    private var mapSobra = 0
    private var mapSobraBaixo = 0
    private var carSc = 1f

    /** Onde não pôr nomes de ruas (o cartão dos pneus, em cima na direita), marcado pela tela antes de desenhar. */
    internal val m3Evitar = RectF()
    /** v130: o mesmo, para o cartão da próxima manobra, a barra e o fundo da velocidade (vazios sem rota aberta). */
    internal val m3Cartao = RectF()
    internal val m3Barra = RectF()
    internal val m3Velocidade = RectF()

    /** Para os testes: quantas vezes a imagem do mapa foi desenhada. */
    internal var mapasDesenhados = 0
        private set

    /** O mapa sem o carro: o chão, as ruas, o trânsito, a nossa via, os nomes e a névoa. Marca onde o carro vai. */
    private fun desenharMapa3D(c: Canvas, r: RectF, v: MapaRuas.Vista?) {
        // a câmera: 70 m de altura, 120 m atrás do carro, olhando 46 graus para baixo; o carro a 81% da altura da vista
        // v130: com a rota aberta, a câmera se afasta ([RotaNaVista.escala]) e o carro fica um pouco mais para cima (a barra
        // da rota fica embaixo)
        val rota = v?.rota
        val longe = rota?.escala ?: 1.0
        val escala0 = camera(r, longe, rota != null)
        p.style = Paint.Style.FILL
        p.color = M3_GROUND
        c.drawRect(r.left - mapSobra, r.top, r.right + mapSobra, r.bottom + mapSobraBaixo, p)
        // girando com o carro, aparece um pouco mais do que ficou para trás
        val zMin = -(MapaRuas.ATRAS_M + if (rota?.passeio != null) 50.0 else 0.0) * longe
        val zMax = (MapaRuas.FRENTE_M + 100.0) * longe
        // de longe, as ruas engrossam um pouco para não virarem fios
        val grossa = longe.pow(0.6)
        // as ruas: as menores primeiro, as maiores por cima; depois o trânsito delas
        if (v != null) {
            // v110 (auditoria EST-05): numa passada só, na ordem já separada (as menores primeiro)
            for (w in v.paraDesenhar) {
                val classe = w.classe
                if (classe !in 0..4) continue
                val half = M3_LARG[classe] / 2 * grossa
                pedacos(w.xs, w.zs, zMin, zMax) { fita(c, -half, half, M3_COR[classe]) }
            }
            for (f in v.fluxos) {
                val half = M3_LARG[f.classe] * 0.2
                val color = corDo(f.nivel) and 0x00FFFFFF or (if (f.nivel == Transito.Nivel.LIVRE) 0x8C000000.toInt() else 0xD9000000.toInt())
                pedacos(f.xs, f.zs, zMin, zMax) { fita(c, -half, half, color) }
            }
        }
        // a nossa via: uma faixa do nosso lado, do tamanho do carro (o carro ocupa 82% dela)
        val carPx = r.width() * M3_CARRO
        val laneM = carPx / M3_CABE / escala0
        val nossa = v?.nossa
        // v130: com a rota, o carro anda em cima da linha dela
        val maoUnica = rota != null || nossa?.maoUnica ?: false
        val cxs: DoubleArray
        val czs: DoubleArray
        if (nossa != null && nossa.xs.size >= 2) {
            // a via continua reta para trás do carro até a beira de baixo da vista (na direção dos primeiros metros dela)
            var j = 1
            while (j < nossa.xs.size - 1 && hypot(nossa.xs[j] - nossa.xs[0], nossa.zs[j] - nossa.zs[0]) < 2.0) j++
            var ux = nossa.xs[j] - nossa.xs[0]
            var uz = nossa.zs[j] - nossa.zs[0]
            if (hypot(ux, uz) < 1e-6) {
                ux = 0.0
                uz = 1.0
            }
            val ul = hypot(ux, uz)
            cxs = DoubleArray(nossa.xs.size + 1)
            czs = DoubleArray(nossa.zs.size + 1)
            cxs[0] = nossa.xs[0] - ux / ul * (MapaRuas.ATRAS_M + 20.0)
            czs[0] = nossa.zs[0] - uz / ul * (MapaRuas.ATRAS_M + 20.0)
            nossa.xs.copyInto(cxs, 1)
            nossa.zs.copyInto(czs, 1)
        } else {
            cxs = doubleArrayOf(0.0, 0.0)
            czs = doubleArrayOf(-MapaRuas.ATRAS_M - 20.0, MapaRuas.FRENTE_M + 100.0)
        }
        val atras = MapaRuas.ATRAS_M + 20.0
        // mão dupla: a outra mão na esquerda e a nossa faixa na direita; mão única: só a nossa faixa, no meio
        val esq = if (maoUnica) -laneM / 2 else -laneM
        val dir = if (maoUnica) laneM / 2 else laneM
        val faixaDe = if (maoUnica) -laneM / 2 else 0.0
        if (rota == null) pedacos(cxs, czs, zMin, zMax) {
            fita(c, esq, dir, M3_OUTRA)
            fita(c, faixaDe, dir, M3_NOSSA)
        }
        // o trânsito da nossa faixa
        mapLabels.clear()
        if (nossa != null) {
            for (m in nossa.marcas) {
                val n = m.nivel ?: continue
                // a marca que começa no carro pinta também o pedaço de trás
                val de = if (m.de < 1.0) 0.0 else m.de + atras
                val (tx, tz) = trecho(cxs, czs, de, m.ate + atras) ?: continue
                val color = corDo(n)
                pedacos(tx, tz, zMin, zMax) {
                    fita(c, faixaDe + laneM * 0.06, dir - laneM * 0.06, color and 0x00FFFFFF or 0x66000000)
                    linha(c, dir - laneM * 0.04, color, art.dp(3f), false)
                }
                if (m.de > 20.0 && n != Transito.Nivel.LIVRE) {
                    val (ux, uz) = trecho(cxs, czs, m.de + atras, m.de + atras + 5.0)?.let { (ax, az) -> ax[0] to az[0] } ?: continue
                    if (uz in zMin..zMax) {
                        val lx = px(ux + dir, uz)
                        val ly = py(uz)
                        if (lx in r.left..r.right && ly in r.top..r.bottom) mapLabels += Triple(lx, ly, m)
                    }
                }
            }
        }
        // as bordas e a linha do meio da nossa via
        if (rota != null) desenharRota(c, rota, art.dp(ROTA_DP) / escala0, zMin, zMax) else pedacos(cxs, czs, zMin, zMax) {
            linha(c, esq, EDGE, art.dp(1.5f), false)
            linha(c, dir, EDGE, art.dp(1.5f), false)
            if (!maoUnica) linha(c, 0.0, LINE and 0x00FFFFFF or 0x8C000000.toInt(), art.dp(2f), true)
        }
        // os nomes das ruas
        if (v != null) nomes(c, r, v, nossa?.nome)
        // a névoa no alto: a distância some (com a rota andando, ela fica parada na tela e a imagem anda embaixo)
        if (rota?.passeio == null) nevoa(c, r)
        // onde vai o nosso sedã: no meio da nossa faixa (desenhado a cada quadro, por cima da imagem)
        val carX = if (maoUnica) 0.0 else laneM / 2
        val sc = carPx / SEDA_W
        val carH = (SEDA_Y1 - SEDA_Y0) * sc
        val ccx = px(carX, 0.0)
        val bottom = py(-2.5) + carH * 0.05f
        val left = ccx - (SEDA_CX - SEDA_X0) * sc
        val top = bottom - carH
        carBox.set(left, top, left + carPx, bottom)
        carSc = sc
        lastLanePx = (laneM * escala0).toFloat()
        lastCarPx = carPx
        lastCarCx = ccx
        lastLaneCx = px((faixaDe + dir) / 2, 0.0)
    }

    /**
     * Os nomes de até 4 ruas, ao longo delas, entre 40 m e 420 m à frente, longe dos números (velocidade, plaquinha e
     * cartões na esquerda em cima, a legenda e o botão embaixo) e uns dos outros; cada nome uma vez só.
     */
    private fun nomes(c: Canvas, r: RectF, v: MapaRuas.Vista, nossa: String?) {
        val feitos = HashSet<String>()
        val pontos = ArrayList<Pair<Float, Float>>()
        val size = art.dp(12.5f)
        m3Text.typeface = art.regular
        m3Text.textSize = size
        m3Text.textAlign = Paint.Align.CENTER
        val ordem = v.nomeadas.filter { it.nome != null && it.nome != nossa }.sortedBy { it.classe }
        // v130: com a câmera da rota, mais longe: cabem mais nomes
        val longe = v.rota?.escala ?: 1.0
        val naTelaDela = v.rota?.let { linhaNaTela(it) } ?: FloatArray(0)
        for (w in ordem) {
            if (pontos.size >= (if (v.rota != null) 6 else 4)) break
            val nome = w.nome ?: continue
            if (nome in feitos) continue
            // o ponto da rua mais perto do meio da tela, fora da nossa via (35 m para cada lado), entre 40 e 420 m à
            // frente e longe dos números; o nome vai na direção da rua ali
            var best = Float.MAX_VALUE
            var ax = 0f
            var ay = 0f
            var ang = 0f
            val meio = m3Text.measureText(nome) / 2
            for (i in 0 until w.xs.size - 1) {
                val sx = w.xs[i + 1] - w.xs[i]
                val sz = w.zs[i + 1] - w.zs[i]
                if (hypot(sx, sz) < 30.0) continue
                for (q in 1..19) {
                    val t = q / 20.0
                    val gx = w.xs[i] + t * sx
                    val gz = w.zs[i] + t * sz
                    if (gz !in 40.0 * longe..420.0 * longe || abs(gx) < 35.0 * longe) continue
                    val mx = px(gx, gz)
                    val my = py(gz)
                    if (mx < r.left + r.width() * 0.06f || mx > r.right - r.width() * 0.06f) continue
                    if (v.rota == null && mx < r.left + r.width() * 0.36f && my < r.top + r.height() * 0.68f) continue
                    if (my < r.top + r.height() * 0.12f || my > r.bottom - r.height() * 0.18f) continue
                    if (!m3Evitar.isEmpty && mx in m3Evitar.left - art.dp(70f)..m3Evitar.right + art.dp(70f) &&
                        my in m3Evitar.top - art.dp(16f)..m3Evitar.bottom + art.dp(16f)) continue
                    val d = abs(mx - r.centerX())
                    if (d >= best) continue
                    // a direção da rua na tela, num passo pequeno em volta do ponto
                    val t0 = (t - 0.02).coerceAtLeast(0.0)
                    val t1 = (t + 0.02).coerceAtMost(1.0)
                    val x0 = px(w.xs[i] + t0 * sx, w.zs[i] + t0 * sz)
                    val y0 = py(w.zs[i] + t0 * sz)
                    val x1 = px(w.xs[i] + t1 * sx, w.zs[i] + t1 * sz)
                    val y1 = py(w.zs[i] + t1 * sz)
                    var a = Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()
                    if (a > 90f) a -= 180f
                    if (a < -90f) a += 180f
                    // v130: com a rota, o nome inteiro fora dos cartões e da faixa da rota
                    if (v.rota != null && !livre(naTelaDela, mx, my, meio, a)) continue
                    best = d
                    ax = mx
                    ay = my
                    ang = a
                }
            }
            if (best == Float.MAX_VALUE) continue
            if (pontos.any { (qx, qy) -> hypot((qx - ax).toDouble(), (qy - ay).toDouble()) < r.width() * 0.16f }) continue
            feitos += nome
            pontos += ax to ay
            c.save()
            c.rotate(ang, ax, ay)
            m3Text.style = Paint.Style.STROKE
            m3Text.strokeWidth = art.dp(3f)
            m3Text.color = M3_GROUND
            c.drawText(nome, ax, ay + size * 0.35f, m3Text)
            m3Text.style = Paint.Style.FILL
            m3Text.color = M3_NOME
            c.drawText(nome, ax, ay + size * 0.35f, m3Text)
            c.restore()
        }
    }

    /**
     * v130: um nome de [meio] px para cada lado, no meio em ([x], [y]) e inclinado [graus], cabe sem encostar num cartão nem
     * cair em cima da rota ([linha], de [linhaNaTela])?
     */
    private fun livre(linha: FloatArray, x: Float, y: Float, meio: Float, graus: Float): Boolean {
        val a = Math.toRadians(graus.toDouble())
        val ca = cos(a).toFloat()
        val sa = sin(a).toFloat()
        val hx = abs(ca) * meio + art.dp(6f)
        val hy = abs(sa) * meio + art.dp(12f)
        fun bate(b: RectF) = !b.isEmpty && x + hx > b.left && x - hx < b.right && y + hy > b.top && y - hy < b.bottom
        if (bate(m3Cartao) || bate(m3Barra) || bate(m3Velocidade) || bate(m3Evitar)) return false
        val folga = art.dp(20f)
        for (k in -2..2) {
            val qx = x + ca * meio * k / 2
            val qy = y + sa * meio * k / 2
            for (i in linha.indices step 4) {
                val sx = linha[i + 2] - linha[i]
                val sy = linha[i + 3] - linha[i + 1]
                val l2 = sx * sx + sy * sy
                val q = if (l2 < 1e-3f) 0f else (((qx - linha[i]) * sx + (qy - linha[i + 1]) * sy) / l2).coerceIn(0f, 1f)
                if (hypot(linha[i] + q * sx - qx, linha[i + 1] + q * sy - qy) < folga) return false
            }
        }
        return true
    }

    /** v130: os trechos da rota na tela (x0, y0, x1, y1 de cada um), só os que estão na frente da câmera. */
    private fun linhaNaTela(t: RotaNaVista): FloatArray {
        val out = FloatArray(4 * (t.xs.size - 1).coerceAtLeast(0))
        val zMin = -MapaRuas.ATRAS_M * t.escala
        var n = 0
        for (i in 1 until t.xs.size) {
            if (t.zs[i - 1] < zMin || t.zs[i] < zMin) continue
            out[n++] = px(t.xs[i - 1], t.zs[i - 1])
            out[n++] = py(t.zs[i - 1])
            out[n++] = px(t.xs[i], t.zs[i])
            out[n++] = py(t.zs[i])
        }
        return out.copyOf(n)
    }

    // ---------- v130: a rota no chão ----------

    /** O caminho (o que falta forte, o que passou apagado), a seta branca na próxima manobra e o alfinete da chegada. */
    private fun desenharRota(c: Canvas, t: RotaNaVista, larga: Double, zMin: Double, zMax: Double) {
        faixa(c, t.feitoXs, t.feitoZs, larga / 2, ROTA_FEITA, zMin, zMax)
        faixa(c, t.xs, t.zs, larga * 0.64, ROTA_BORDA, zMin, zMax)
        faixa(c, t.xs, t.zs, larga / 2, ROTA_COR, zMin, zMax)
        val sx = t.setaXs
        val sz = t.setaZs
        if (sx != null && sz != null && sx.size >= 2) seta(c, sx, sz, larga, zMin, zMax)
        t.fim?.let { alfinete(c, it[0], it[1], zMin, zMax) }
    }

    /**
     * Uma linha grossa no chão, sem falha nas dobras: um pedaço por trecho e uma bolinha em cada ponto, tudo num desenho só
     * (a [fita] das ruas afina na esquina, e na rota isso aparece).
     */
    private fun faixa(c: Canvas, xs: DoubleArray, zs: DoubleArray, meia: Double, color: Int, zMin: Double, zMax: Double) {
        if (xs.size < 2) return
        m3Path.reset()
        m3Path.fillType = Path.FillType.WINDING
        pedacos(xs, zs, zMin, zMax) {
            for (i in 0 until bn) {
                bola(bx[i], bz[i], meia)
                if (i > 0) tijolo(bx[i - 1], bz[i - 1], bx[i], bz[i], meia)
            }
        }
        p.style = Paint.Style.FILL
        p.color = color
        c.drawPath(m3Path, p)
    }

    /** Um círculo no chão (na tela, uma elipse), no desenho atual. */
    private fun bola(x: Double, z: Double, raio: Double) {
        val cx = px(x, z)
        val rx = (pf * raio / dep(z)).toFloat()
        m3Path.addOval(cx - rx, py(z + raio), cx + rx, py(z - raio), Path.Direction.CW)
    }

    /** Um retângulo no chão de um ponto ao outro, sempre no mesmo sentido (no sentido contrário, abriria um buraco). */
    private fun tijolo(x1: Double, z1: Double, x2: Double, z2: Double, meia: Double) {
        val dx = x2 - x1
        val dz = z2 - z1
        val len = hypot(dx, dz)
        if (len < 1e-3) return
        val ox = dz / len * meia
        val oz = -dx / len * meia
        quatro(x1 + ox, z1 + oz, x2 + ox, z2 + oz, x2 - ox, z2 - oz, x1 - ox, z1 - oz)
    }

    private fun quatro(ax: Double, az: Double, bx: Double, bz: Double, cx: Double, cz: Double, dx: Double, dz: Double) {
        val x = floatArrayOf(px(ax, az), px(bx, bz), px(cx, cz), px(dx, dz))
        val y = floatArrayOf(py(az), py(bz), py(cz), py(dz))
        var area = 0f
        for (i in 0..3) {
            val j = (i + 1) and 3
            area += x[i] * y[j] - x[j] * y[i]
        }
        val ordem = if (area >= 0f) DIRETO else INVERSO
        m3Path.moveTo(x[ordem[0]], y[ordem[0]])
        for (i in 1..3) m3Path.lineTo(x[ordem[i]], y[ordem[i]])
        m3Path.close()
    }

    /** A seta branca no chão, pelo caminho da manobra (a rota tem [larga] metros de largura). */
    private fun seta(c: Canvas, xs: DoubleArray, zs: DoubleArray, larga: Double, zMin: Double, zMax: Double) {
        val n = xs.size
        // a ponta: na direção dos últimos metros, com o cabo parando antes dela
        var j = n - 2
        while (j > 0 && hypot(xs[n - 1] - xs[j], zs[n - 1] - zs[j]) < larga) j--
        val dx = xs[n - 1] - xs[j]
        val dz = zs[n - 1] - zs[j]
        val len = hypot(dx, dz)
        if (len < 1.0 || zs[n - 1] !in zMin..zMax) return
        val ux = dx / len
        val uz = dz / len
        faixa(c, xs, zs, larga * 0.22, SETA_COR, zMin, zMax)
        val bico = larga * 1.15
        val aba = larga * 0.72
        val tx = xs[n - 1] + ux * bico
        val tz = zs[n - 1] + uz * bico
        val bx0 = xs[n - 1] - ux * larga * 0.2
        val bz0 = zs[n - 1] - uz * larga * 0.2
        m3Path.reset()
        m3Path.moveTo(px(tx, tz), py(tz))
        m3Path.lineTo(px(bx0 + uz * aba, bz0 - ux * aba), py(bz0 - ux * aba))
        m3Path.lineTo(px(bx0 - uz * aba, bz0 + ux * aba), py(bz0 + ux * aba))
        m3Path.close()
        p.color = SETA_COR
        c.drawPath(m3Path, p)
    }

    /** O alfinete da chegada, em pé no fim da rota. */
    private fun alfinete(c: Canvas, x: Double, z: Double, zMin: Double, zMax: Double) {
        if (z !in zMin..zMax) return
        val cx = px(x, z)
        val by = py(z)
        val alto = art.dp(38f)
        val raio = art.dp(13f)
        p.style = Paint.Style.FILL
        p.color = SHADOW and 0x00FFFFFF or 0x66000000
        c.drawOval(cx - raio * 0.7f, by - raio * 0.28f, cx + raio * 0.7f, by + raio * 0.28f, p)
        m3Path.reset()
        m3Path.moveTo(cx, by)
        m3Path.lineTo(cx - raio * 0.86f, by - alto + raio * 0.5f)
        m3Path.lineTo(cx + raio * 0.86f, by - alto + raio * 0.5f)
        m3Path.close()
        p.color = SETA_COR
        c.drawPath(m3Path, p)
        c.drawCircle(cx, by - alto, raio, p)
        p.color = MAP_STOP
        c.drawCircle(cx, by - alto, raio * 0.5f, p)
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

        // v106 (auditoria EST-04): 20 quadros por segundo (eram 30); as faixas andam pelo tempo, não pelo quadro
        const val FRAME_MS = 50L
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

        // v96: o mapa 3D
        /** A câmera: altura, distância atrás do carro (m), quanto olha para baixo (graus) e o foco (px numa vista de 408 de altura). */
        const val M3_HC = 70.0
        const val M3_BC = 120.0
        const val M3_TH = 46.0
        const val M3_F = 600.0
        const val M3_REF_H = 408f
        /** Onde fica o carro, na altura da vista. */
        const val M3_YCAR = 0.81f
        /** v130: o mesmo com a rota aberta. */
        const val M3_YCAR_ROTA = 0.74f
        /** v130: a sobra de cada lado da imagem do mapa da rota, para ela girar numa curva sem mostrar a beira. */
        const val M3_SOBRA = 0.20f
        const val M3_SOBRA_BAIXO = 0.14f
        /** v130: em quanto tempo a tela acerta com a conta nova (ms). */
        private const val ACERTO_MS = 380.0
        /** v130: a rota: a largura perto do carro (dp) e as cores (o que falta, a borda, o que passou, a seta da manobra). */
        const val ROTA_DP = 30f
        const val ROTA_COR = 0xFF3ED6EA.toInt()
        const val ROTA_BORDA = 0xFF0B4A5A.toInt()
        const val ROTA_FEITA = 0xFF3A5373.toInt()
        const val SETA_COR = 0xFFF5FAFF.toInt()
        private val DIRETO = intArrayOf(0, 1, 2, 3)
        private val INVERSO = intArrayOf(3, 2, 1, 0)
        /** A largura do carro (fração da largura da vista) e quanto da faixa dele ele ocupa. */
        const val M3_CARRO = 0.064f
        const val M3_CABE = 0.82f
        /** A largura das ruas no desenho (m), da rodovia à rua, e as cores. */
        val M3_LARG = doubleArrayOf(20.0, 16.0, 13.0, 11.0, 9.0)
        val M3_COR = intArrayOf(0xFF33466A.toInt(), 0xFF2E4060.toInt(), 0xFF2A3B5A.toInt(), 0xFF24344F.toInt(), 0xFF1E2C44.toInt())
        const val M3_GROUND = 0xFF101A2B.toInt()
        const val M3_OUTRA = 0xFF263755.toInt()
        const val M3_NOSSA = 0xFF31476E.toInt()
        const val M3_NOME = 0xFF8FA3BF.toInt()
        /** A chave da imagem do mapa sem vista (o aviso de sem chave, por exemplo). */
        private val SEM_VISTA = Any()
        const val MAP_SLOW = 0xFFFF8A3D.toInt()
        const val MAP_STOP = 0xFFE5484D.toInt()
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

/** v130: quanto a imagem do mapa da rota leva para ser desenhada nesta central (vai para o registro no fim da rota). */
internal object TempoDoMapa {
    private var n = 0
    private var soma = 0L
    private var pior = 0L

    @Synchronized
    fun mais(ns: Long) {
        n++
        soma += ns
        pior = maxOf(pior, ns)
    }

    /** "540 desenhos do mapa, 12 ms em média, 35 no pior", e zera; vazio = nenhum. */
    @Synchronized
    fun tira(): String {
        val s = if (n == 0) "" else "$n desenhos do mapa, ${soma / n / 1_000_000} ms em média, ${pior / 1_000_000} no pior"
        n = 0
        soma = 0L
        pior = 0L
        return s
    }
}
