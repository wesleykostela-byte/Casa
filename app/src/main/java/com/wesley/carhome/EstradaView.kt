package com.wesley.carhome

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/** O que o painel de estrada mostra (a tela monta com as leituras do carro e a posição). */
class EstradaData(
    val clock: String,
    val outside: Int?,
    val speed: Int?,
    /** A leitura parou (o número fica apagado, como no painel da aba Jarvis). */
    val stale: Boolean,
    val gear: String?,
    val engineOn: Boolean?,
    val rpm: Int?,
    /** true = modo EV, false = HEV, null = não informado. */
    val ev: Boolean?,
    val fuel: Int?,
    val fuelRange: Int?,
    val battery: Int?,
    val evRange: Int?,
    val tyres: List<Int?>,
    val tyreAlerts: List<Boolean>,
    /** Quilômetros até em casa pela estrada (estimativa); null = sem casa salva ou sem posição. */
    val homeKm: Int?,
    /** A autonomia total (tanque + bateria); null = o carro não informou. */
    val range: Int?,
    /** A autonomia do tanque ([fuelRange]) vem do consumo real medido pelo Jarvis (v76); false = é a da BYD. */
    val fuelRangeReal: Boolean = false,
    /** A viagem: tempo com o carro ligado ("2 h 10 min") e quilômetros; null = sem viagem. */
    val tripTime: String? = null,
    val tripKm: Int? = null,
    /** O consumo real em km/l no HEV e no geral ([Consumo]); null = ainda medindo. */
    val hevKmL: Double? = null,
    val overallKmL: Double? = null,
    /** Litros já medidos para o consumo real (para o "medindo"); null = sem medição. */
    val measuredL: Double? = null,
    /** A velocidade máxima da via ([Limite], v79) e de onde veio ("Waze" ou "mapa"); null = sem limite conhecido. */
    val limit: Int? = null,
    val limitSource: String? = null,
    /** A distância até em casa veio da rota de verdade (v81); false = linha reta vezes 1,3. */
    val homeMeasured: Boolean = false,
    /** v90: o ACC, a faixa e as luzes para a visão do carro ([Cena]); null = a leitura não trouxe (só a estrada e o carro). */
    val scene: Cena? = null,
    /** v95: a aba mostra o mapa (a avenida à frente com o trânsito) no lugar do carro. */
    val modoMapa: Boolean = false,
    /** v96: as ruas por perto e o trânsito ([MapaRuas]); null fora do modo mapa. */
    val mapa: MapaRuas.Vista? = null,
    /** v130: a rota aberta no próprio Jarvis ([Navegador]); null = nenhuma. */
    val rota: RotaTela? = null,
)

/** A viagem e o consumo real mudam devagar: a aba e o pop-up leem no máximo a cada 5 s (a leitura do carro vem a cada meio segundo). */
private object EstradaCache {
    @Volatile var at = 0L
    @Volatile var trip: Viagem.Trip? = null
    @Volatile var real: Consumo.Real? = null
}

/**
 * As leituras de agora para a aba Estrada e para o pop-up da Estrada por cima do Waze (v75: o pop-up monta os números
 * fora da tela do Jarvis). [withHome] = calcular a distância até em casa (o pop-up não mostra).
 */
internal fun estradaNow(ctx: Context, withHome: Boolean = true): EstradaData {
    val app = ctx.applicationContext
    val cfg = Config(app)
    val mono = SystemClock.elapsedRealtime()
    val full = CarLink.full?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 5 * 60_000L }
    val quick = CarLink.quick?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
    val live = CarLink.live?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
    val newest = listOfNotNull(live, quick, full).maxByOrNull { it.gotAt }
    val limit = if (CarLive.active) CarLive.STALE_MS else CarLive.STALE_SLOW_MS
    val age = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxOfOrNull { it.gotAt }?.let { mono - it }
    val stale = CarLive.carOn && age != null && age > limit
    val engine = listOfNotNull(live, quick, full).filter { it.engineRpm != null }.maxByOrNull { it.gotAt }
    val battery = listOfNotNull(live, full).filter { it.battery != null }.maxByOrNull { it.gotAt }?.battery
    val fuel = listOfNotNull(live, full).filter { it.fuel != null }.maxByOrNull { it.gotAt }?.fuel
    val ev = listOfNotNull(live, quick, full).filter { it.evMode != null }.maxByOrNull { it.gotAt }?.evMode
    if (mono - EstradaCache.at > 5_000L || EstradaCache.at == 0L) {
        val t = try { Viagem.current(app) } catch (e: Exception) { null }
        EstradaCache.trip = t
        EstradaCache.real = try { Consumo.real(t) } catch (e: Exception) { null }
        EstradaCache.at = mono
    }
    val trip = EstradaCache.trip
    val real = EstradaCache.real
    // v81: o tanque pelo consumo só da gasolina (sem medição, um consumo de estrada conservador, nunca o da BYD) e a
    // casa pela rota de verdade ([Autonomia])
    val auto = Autonomia.calc(app, fuel, full?.evRange, real, withHome)
    val fuelRange = auto.tank?.km
    val range = auto.range
    val sign = try { Limite.sign() } catch (e: Exception) { null }
    val homeKm = auto.home?.km
    return EstradaData(
        clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale("pt", "BR")).format(java.util.Date()),
        outside = full?.outside,
        speed = newest?.speed?.let { Math.round(it).toInt() },
        stale = stale,
        gear = newest?.gear ?: full?.gear,
        engineOn = engine?.engineOn,
        rpm = engine?.engineRpm,
        ev = ev,
        fuel = fuel,
        fuelRange = fuelRange,
        battery = battery?.let { Math.round(it).toInt() },
        evRange = full?.evRange,
        tyres = List(4) { full?.tyres?.getOrNull(it) },
        tyreAlerts = (0..3).map { full?.tyreAlert(it) == true },
        homeKm = homeKm,
        range = range,
        fuelRangeReal = auto.tank?.measured == true,
        homeMeasured = auto.home?.measured == true,
        tripTime = trip?.takeIf { it.onMs >= 60_000L }?.let { Viagem.duration(it.onMs) },
        tripKm = trip?.km?.let { Math.round(it).toInt() },
        hevKmL = real?.hevKmL,
        overallKmL = real?.overallKmL,
        measuredL = real?.liters,
        limit = sign?.kmh,
        limitSource = sign?.source,
        // v90: a visão do carro só com a leitura de agora (o painel com a aba Estrada aberta traz a cena a cada meio segundo)
        scene = CarLink.live?.takeIf { cfg.carEnabled && mono - it.gotAt < SCENE_MS }?.scene?.copy(speed = newest?.speed),
        modoMapa = cfg.estradaMapa,
        mapa = if (cfg.estradaMapa) MapaRuas.vista(app) else null,
        rota = Navegador.tela,
    )
}

/** Até quanto tempo a cena (ACC, faixa, luzes) vale na tela: mais velha que isso, some (fica a estrada sem o ACC). */
private const val SCENE_MS = 5_000L

/**
 * A aba Estrada (v71; v90 redesenhada na opção B que o Wesley escolheu em 14/12): a visão grande do carro na esquerda,
 * como a da Tesla, com a estrada andando no ritmo da velocidade, o nosso sedã branco (freio, setas, ré), o carro da
 * frente, o ACC e o alerta de saída de faixa; em cima dela a velocidade com a plaquinha da máxima e, em volta do carro,
 * a pressão de cada pneu. Na direita, a marcha, a bateria e o tanque, o motor a combustão e quanto sobra para chegar em
 * casa. Em pé, a visão em cima e os cartões embaixo.
 *
 * A velocidade fica sempre branca: acima da máxima só a plaquinha muda (fica vermelha), a pedido do Wesley (14/12).
 * O botão "pop-up", na linha de cima, troca a janelinha pequena do carro pela maior ([CarBubble]).
 */
class EstradaView(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val art = TelaArt(ctx)
    private val car = CarArt(ctx)
    private val cena = CenaArt(art)
    private var data: EstradaData? = null
    private val button = RectF()
    /** v94: o botão "painel" (manda a tela do painel para o painel de instrumentos). */
    private val button2 = RectF()
    private val view = RectF()

    // v107 (auditoria EST-04): os retângulos do desenho criados uma vez só (antes eram uns 15 objetos novos a cada quadro,
    // 20 a 30 quadros por segundo com o carro andando)
    private val areaBox = RectF()
    private val colBox = RectF()
    private val restBox = RectF()
    private val leftBox = RectF()
    private val rightBox = RectF()
    private val engineBox = RectF()
    private val homeInner = RectF()

    /** Põe o retângulo nestas bordas e devolve ele mesmo (sem criar outro). */
    private fun RectF.at(l: Float, t: Float, r: Float, b: Float): RectF {
        set(l, t, r, b)
        return this
    }
    private val clip = Path()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG)

    /** O próximo quadro da visão já foi pedido (as faixas andando, a seta piscando). */
    private var framePending = false
    private val frame = Runnable {
        framePending = false
        invalidate()
    }

    /** Toque em "pop-up". */
    var onPopup: (() -> Unit)? = null

    /** v94: toque em "painel". */
    var onPainel: (() -> Unit)? = null

    /** v95: toque em "Carro" (false) ou "Mapa" (true), embaixo na direita da visão. */
    var onModo: ((Boolean) -> Unit)? = null

    /** v95: os dois lados do botão Carro/Mapa. */
    private val modoCarro = RectF()
    private val modoMapa = RectF()
    /** v96, para os testes: o desenho da visão (onde ficaram o carro e a faixa dele no mapa). */
    internal val cenaParaTeste: CenaArt get() = cena

    /** v95: a setinha da curva (reaproveitada a cada desenho). */
    private val iconPath = Path()

    /** v130: o cartão, a seta e os botões da rota aberta. */
    private val rota = RotaArt(art)

    /** v130: um toque na rota: [ROTA_FIM], [ROTA_WAZE], [ROTA_VOZ], [ROTA_REPETE] ou [ROTA_NOVA]. */
    var onRota: ((Int) -> Unit)? = null

    /** v130: o botão "Rota" do mapa, sem rota aberta (escolher para onde ir sem falar). */
    private val btRota = RectF()

    /** Para os testes: onde ficaram o cartão e os botões da rota. */
    internal val rotaParaTeste: RotaArt get() = rota

    private var contaInv = 0
    private var contaDes = 0
    override fun invalidate() {
        super.invalidate()
        if (++contaInv % 60 == 0) android.util.Log.w("QUEM", "estrada invalidada $contaInv vezes; desenhada $contaDes; proximo ${cena.nextFrameMs}", Throwable("quem pediu"))
    }

    fun show(d: EstradaData) {
        data = d
        fixoSujo = true
        contentDescription = describe(d)
        invalidate()
    }

    /** O que um leitor de tela fala da aba (e o que os testes conferem). */
    internal fun describe(d: EstradaData): String {
        val sb = StringBuilder("Painel de estrada: ")
        sb.append(d.speed?.let { "$it quilômetros por hora" } ?: "sem velocidade")
        d.limit?.let { limit ->
            sb.append(", máxima ").append(limit).append(" pelo ").append(d.limitSource ?: "mapa")
            if (!d.stale && Limite.over(d.speed, limit)) sb.append(", acima da máxima")
        }
        d.rota?.let { sb.append(", ").append(it.descreve()) }
        if (d.modoMapa) {
            // v95: o mapa
            val v = d.mapa
            sb.append(", mapa")
            when {
                v == null -> {}
                v.status != null -> sb.append(": ").append(v.status)
                else -> {
                    sb.append(", ").append(v.vias.size).append(if (v.vias.size == 1) " rua" else " ruas")
                    val n = v.nossa
                    if (n != null) {
                        n.nome?.let { sb.append(", na ").append(it) }
                        n.curva?.let { sb.append(", curva à ").append(if (it.direita) "direita" else "esquerda").append(" em ").append(Transito.metros(it.emM)) }
                        n.marcas.firstOrNull { it.nivel != null && it.nivel != Transito.Nivel.LIVRE }?.let { m ->
                            sb.append(", ").append(if (m.de < 20.0) "agora" else "em " + Transito.metros(m.de)).append(": ")
                                .append(when (m.nivel) { Transito.Nivel.LENTO -> "lento"; Transito.Nivel.FECHADO -> "fechado"; else -> "parado" })
                        } ?: if (n.marcas.any { it.nivel == Transito.Nivel.LIVRE }) sb.append(", trânsito livre") else sb
                    }
                    v.aviso?.let { sb.append(", ").append(it) }
                }
            }
            return sb.toString()
        }
        val s = d.scene ?: return sb.toString()
        if (s.accActive) {
            sb.append(", ACC ativo")
            s.accSet?.let { sb.append(" em ").append(it) }
        } else if (s.accStandby) {
            sb.append(", ACC em espera")
        }
        s.leadText?.let { sb.append(", ").append(it) }
        if (s.departLeft) sb.append(", saindo da faixa pela esquerda")
        if (s.departRight) sb.append(", saindo da faixa pela direita")
        return sb.toString()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        framePending = false
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) return !button.isEmpty
        if (e.action == MotionEvent.ACTION_UP) {
            val slop = art.dp(12f)
            // v94: os dois botões ficam lado a lado: a folga do toque não passa da metade do espaço entre eles
            val gapHalf = if (button2.isEmpty) slop else minOf(slop, (button2.left - button.right) / 2)
            if (e.x in button.left - slop..button.right + gapHalf && e.y in button.top - slop..button.bottom + slop) {
                performClick()
                onPopup?.invoke()
            } else if (!button2.isEmpty && e.x in button2.left - gapHalf..button2.right + slop && e.y in button2.top - slop..button2.bottom + slop) {
                performClick()
                onPainel?.invoke()
            } else if (toqueNaRota(e.x, e.y)) {
                performClick()
            } else if (!modoCarro.isEmpty && e.x in modoCarro.left - slop..modoCarro.right && e.y in modoCarro.top - slop..modoCarro.bottom + slop) {
                performClick()
                onModo?.invoke(false)
            } else if (!modoMapa.isEmpty && e.x in modoMapa.left..modoMapa.right + slop && e.y in modoMapa.top - slop..modoMapa.bottom + slop) {
                performClick()
                onModo?.invoke(true)
            }
        }
        return true
    }

    /** v130: o toque caiu na rota? (avisa quem ouve e devolve true) */
    private fun toqueNaRota(x: Float, y: Float): Boolean {
        val f = art.dp(3f)
        fun dentro(b: RectF) = !b.isEmpty && x in b.left - f..b.right + f && y in b.top - f..b.bottom + f
        val o = when {
            data?.rota == null -> if (dentro(btRota)) ROTA_NOVA else return false
            dentro(rota.btFim) -> ROTA_FIM
            dentro(rota.btWaze) -> ROTA_WAZE
            dentro(rota.btVoz) -> ROTA_VOZ
            dentro(rota.cartao) -> ROTA_REPETE
            else -> return false
        }
        onRota?.invoke(o)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // v110 (auditoria EST-04): a linha de cima e os cartões mudam no máximo duas vezes por segundo (a cada leitura), mas a
    // visão do carro anda 20 vezes por segundo. Com aceleração (a central), a parte fixa fica gravada numa RenderNode e só é
    // refeita quando chega uma leitura nova ou o tamanho muda; a cada quadro vai só a visão.
    private val fixo: android.graphics.RenderNode? =
        if (android.os.Build.VERSION.SDK_INT >= 29) android.graphics.RenderNode("estrada-fixa") else null
    private var fixoSujo = true

    /** Onde ficam os quatro cartões (calculado antes de desenhar). */
    private val cardGear = RectF()
    private val cardEnergy = RectF()
    private val cardEngine = RectF()
    private val cardHome = RectF()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fixoSujo = true
    }

    override fun onDraw(c: Canvas) {
        if (++contaDes % 60 == 0) android.util.Log.w("QUEM", "estrada desenhada $contaDes vezes; invalidada $contaInv; proximo ${cena.nextFrameMs}")
        val d = data ?: EMPTY
        val w = width.toFloat()
        val h = height.toFloat()
        val land = w >= h
        val padX = art.dp(if (land) 24f else 20f)
        val top = art.dp(12f)
        // linha de cima (v76): o botão pop-up na esquerda e, do lado, a hora e a temperatura, a viagem, o consumo real e a
        // distância de casa
        val headH = art.dp(46f)
        val area = areaBox.at(padX, top + headH + art.dp(12f), w - padX, h - art.dp(12f))
        if (land) landscape(area) else portrait(area)
        val node = fixo
        if (android.os.Build.VERSION.SDK_INT >= 29 && node != null && c.isHardwareAccelerated && width > 0 && height > 0) {
            if (fixoSujo || !node.hasDisplayList() || node.width != width || node.height != height) {
                node.setPosition(0, 0, width, height)
                val rc = node.beginRecording(width, height)
                try {
                    drawFixed(rc, d, w, padX, top, headH)
                } finally {
                    node.endRecording()
                }
                fixoSujo = false
            }
            c.drawRenderNode(node)
        } else {
            drawFixed(c, d, w, padX, top, headH)
        }
        scene(c, d, view)
        // as faixas andando e a seta piscando: o próximo quadro (parado e sem seta, nada)
        if (cena.nextFrameMs > 0 && !framePending) {
            framePending = true
            postDelayed(frame, cena.nextFrameMs)
        }
    }

    /** A parte fixa: a linha de cima (botões, hora, viagem, consumo) e os quatro cartões. */
    private fun drawFixed(c: Canvas, d: EstradaData, w: Float, padX: Float, top: Float, headH: Float) {
        val bw = art.dp(112f)
        val bh = art.dp(44f)
        button.set(padX, top + (headH - bh) / 2, padX + bw, top + (headH + bh) / 2)
        art.card(c, button, edge = art.ciano, background = art.bg)
        art.text(c, "pop-up", button.centerX(), button.centerY() + art.dp(7f), art.dp(20f), art.text, art.medium, Paint.Align.CENTER, bw - art.dp(16f))
        // v94: "painel" ao lado (com a tela do painel aberta, "sair do painel")
        val painelOn = Painel.open()
        val label2 = if (painelOn) "sair do painel" else "painel"
        art.fit(label2, art.dp(20f), art.medium, 0f)
        val bw2 = art.paint.measureText(label2) + art.dp(40f)
        button2.set(button.right + art.dp(12f), button.top, button.right + art.dp(12f) + bw2, button.bottom)
        art.card(c, button2, edge = if (painelOn) art.ciano else art.line, background = art.bg)
        art.text(c, label2, button2.centerX(), button2.centerY() + art.dp(7f), art.dp(20f), if (painelOn) art.text else art.muted, art.medium, Paint.Align.CENTER, bw2 - art.dp(16f))
        infoLine(c, d, button2.right + art.dp(22f), button.centerY() + art.dp(7f), w - padX)
        gearCard(c, d, cardGear)
        energyCard(c, d, cardEnergy)
        engineCard(c, d, cardEngine)
        homeCard(c, d, cardHome)
    }

    /** Deitada (a opção B): a visão com dois terços da largura e a coluna dos cartões na direita. */
    private fun landscape(a: RectF) {
        val gap = art.dp(16f)
        val viewW = (a.width() - gap) * 0.668f
        view.set(a.left, a.top, a.left + viewW, a.bottom)
        val col = colBox.at(view.right + gap, a.top, a.right, a.bottom)
        val g = art.dp(12f)
        val rem = col.height() - 3 * g
        var y = col.top
        fun next(r: RectF, f: Float): RectF = r.at(col.left, y, col.right, y + rem * f).also { y = it.bottom + g }
        next(cardGear, 0.188f)
        next(cardEnergy, 0.295f)
        next(cardEngine, 0.231f)
        cardHome.at(col.left, y, col.right, col.bottom)
    }

    /** Em pé: a visão em cima; embaixo a marcha e o motor lado a lado, a bateria e o tanque, e a casa. */
    private fun portrait(a: RectF) {
        val g = art.dp(14f)
        val viewH = min(a.height() * 0.50f, a.width() * 0.80f)
        view.set(a.left, a.top, a.right, a.top + viewH)
        val rest = restBox.at(a.left, view.bottom + g, a.right, a.bottom)
        val rem = rest.height() - 2 * g
        val row1 = rem * 0.30f
        val row2 = rem * 0.36f
        val half = (rest.width() - g) / 2
        cardGear.at(rest.left, rest.top, rest.left + half, rest.top + row1)
        cardEngine.at(rest.left + half + g, rest.top, rest.right, rest.top + row1)
        val y2 = rest.top + row1 + g
        cardEnergy.at(rest.left, y2, rest.right, y2 + row2)
        cardHome.at(rest.left, y2 + row2 + g, rest.right, rest.bottom)
    }

    /** A cor da velocidade: branca; apagada sem leitura ou com a leitura parada (acima da máxima, só a plaquinha muda). */
    internal fun speedColor(d: EstradaData): Int = if (d.speed == null || d.stale) art.dim else art.text

    // ---------- a visão do carro ----------

    private fun scene(c: Canvas, d: EstradaData, r: RectF) {
        val s = d.scene ?: Cena(speed = d.speed?.toDouble())
        val rad = art.dp(14f)
        c.save()
        clip.reset()
        clip.addRoundRect(r, rad, rad, Path.Direction.CW)
        c.clipPath(clip)
        val now = android.os.SystemClock.uptimeMillis()
        if (d.modoMapa) {
            // v96: o mapa 3D (as ruas por perto e o trânsito do TomTom); v97: com os pneus num cartão em cima na direita
            val pneus = d.tyres.any { it != null }
            if (pneus) tyreBox(r) else tyreRect.setEmpty()
            cena.m3Evitar.set(tyreRect)
            val t = d.rota
            lugarDaRota(t, r, compacto = false)
            if (t != null) cena.m3Velocidade.set(r.left + art.dp(14f), r.top + art.dp(14f), r.left + art.dp(172f), speedBlockBottom(d, r) + art.dp(4f))
            cena.drawMapa3D(c, r, d.mapa, s, now)
            if (t != null) {
                // a rota passa por trás da velocidade: um fundo, para o número não se perder nela
                chip.style = Paint.Style.FILL
                chip.color = MAP_CARD
                c.drawRoundRect(cena.m3Velocidade, art.dp(12f), art.dp(12f), chip)
            }
            speedOverlay(c, d, r)
            if (t == null) mapOverlay(c, d, r) else rotaOverlay(c, d, r, t)
            if (pneus) tyreCard(c, d)
        } else {
            cena.draw(c, r, s, now, moving = !d.stale && d.speed != null)
            tyreNumbers(c, d)
            laneWarning(c, s)
            speedOverlay(c, d, r)
            accOverlay(c, s, r)
            // v130: no modo Carro, só o cartão (a barra ficaria em cima do carro)
            tyreRect.setEmpty()
            lugarDaRota(d.rota, r, compacto = true)
            d.rota?.let { rota.desenhaCartao(c, it, compacto = true) }
        }
        modoToggle(c, d, r)
        c.restore()
        edge.color = art.line
        edge.strokeWidth = art.dp(1f)
        val e = edge.strokeWidth / 2
        c.drawRoundRect(r.left + e, r.top + e, r.right - e, r.bottom - e, rad, rad, edge)
    }

    // ---------- v130: a rota aberta no Jarvis ----------

    /** Onde ficam o cartão da próxima manobra e a barra (vazios sem rota), marcados antes de desenhar o mapa. */
    private fun lugarDaRota(t: RotaTela?, r: RectF, compacto: Boolean) {
        rota.limpa()
        if (t != null) {
            // entre a velocidade e os pneus (ou, no modo Carro, o ACC)
            val x0 = r.left + art.dp(184f)
            val x1 = if (compacto) r.right - art.dp(210f) else if (tyreRect.isEmpty) r.right - art.dp(14f) else tyreRect.left - art.dp(12f)
            rota.lugarDoCartao(t, x0, x1, r.top + art.dp(14f), compacto)
            if (!compacto) rota.lugarDaBarra(t, r.left + art.dp(14f), modoEsquerda(r) - art.dp(10f), r.bottom - art.dp(12f))
        }
        cena.m3Cartao.set(rota.cartao)
        cena.m3Barra.set(rota.barra)
        cena.m3Velocidade.setEmpty()
    }

    /** Por cima do mapa com a rota: o cartão, a barra e o crédito do mapa aberto. */
    private fun rotaOverlay(c: Canvas, d: EstradaData, r: RectF, t: RotaTela) {
        d.mapa?.status?.let { statusCard(c, it, r) }
        rota.desenhaCartao(c, t, compacto = false)
        rota.desenhaBarra(c, t)
        val size = art.dp(11f)
        val y = rota.barra.top - art.dp(9f)
        art.fit(CREDITO_ROTA, size, art.regular, r.width() * 0.44f)
        val w = art.paint.measureText(CREDITO_ROTA)
        val x = rota.barra.left + art.dp(6f)
        chip.style = Paint.Style.FILL
        chip.color = CREDITO_FUNDO
        c.drawRoundRect(x - art.dp(6f), y - art.dp(12f), x + w + art.dp(6f), y + art.dp(4f), art.dp(5f), art.dp(5f), chip)
        art.text(c, CREDITO_ROTA, x, y, size, art.muted, art.regular, maxW = r.width() * 0.44f)
    }

    // ---------- v95: o mapa ----------

    /** Onde termina o bloco da velocidade (com a plaquinha, se tiver): o aviso da curva vem embaixo dele. */
    private fun speedBlockBottom(d: EstradaData, r: RectF): Float {
        val size = min(art.dp(84f), r.height() * 0.21f)
        val base = r.top + art.dp(16f) + size * 0.80f
        val unitBase = base + size * 0.42f
        if (d.limit == null) return unitBase + art.dp(6f)
        val radius = min(art.dp(31f), size * 0.37f)
        return unitBase + art.dp(14f) + 2 * radius
    }

    /**
     * Por cima do mapa: o aviso (sem a chave, buscando a via...), os pontos em que o trânsito muda ("400 m: lento"), a
     * próxima curva embaixo da velocidade e, embaixo na esquerda, a legenda com a fonte do trânsito.
     */
    private fun mapOverlay(c: Canvas, d: EstradaData, r: RectF) {
        val v = d.mapa
        val status = v?.status ?: if (v == null) MapaRuas.BAIXANDO else null
        if (status != null) {
            statusCard(c, status, r)
            return
        }
        // um ponto na beira da via onde começa cada trecho lento ou parado (quando ele aparece na tela)
        for ((x, y, m) in cena.mapLabels) {
            chip.style = Paint.Style.FILL
            chip.color = art.bg
            c.drawCircle(x, y, art.dp(7f), chip)
            chip.color = if (m.nivel == Transito.Nivel.LENTO) CenaArt.MAP_SLOW else CenaArt.MAP_STOP
            c.drawCircle(x, y, art.dp(5f), chip)
        }
        // embaixo da velocidade: a próxima curva e a próxima mudança do trânsito
        var top = speedBlockBottom(d, r) + art.dp(12f)
        val left = r.left + art.dp(22f)
        v?.nossa?.curva?.let { cv ->
            val text = "curva à ${if (cv.direita) "direita" else "esquerda"} em ${Transito.metros(cv.emM)}"
            val size = art.dp(16f)
            art.fit(text, size, art.medium, 0f)
            val tw = art.paint.measureText(text)
            val ic = art.dp(22f)
            val box = RectF(left, top, left + art.dp(14f) + ic + art.dp(10f) + tw + art.dp(14f), top + art.dp(40f))
            chip.style = Paint.Style.FILL
            chip.color = MAP_CARD
            c.drawRoundRect(box, art.dp(10f), art.dp(10f), chip)
            // a seta da curva
            val ix = box.left + art.dp(14f)
            val iy = box.centerY()
            icon.color = art.text
            icon.strokeWidth = art.dp(2.2f)
            val path = iconPath
            path.reset()
            val sx = if (cv.direita) 1f else -1f
            path.moveTo(ix + ic * 0.30f, iy + ic * 0.45f)
            path.lineTo(ix + ic * 0.30f, iy + ic * 0.05f)
            path.quadTo(ix + ic * 0.30f, iy - ic * 0.30f, ix + ic * 0.30f + sx * ic * 0.40f, iy - ic * 0.30f)
            c.drawPath(path, icon)
            art.text(c, text, ix + ic + art.dp(10f), box.centerY() + size * 0.36f, size, art.text, art.medium)
            top = box.bottom + art.dp(8f)
        }
        v?.nossa?.let { trafficCard(c, it.marcas, left, top) }
        // a legenda, embaixo na esquerda, num fundo escuro (a nossa via passa por baixo dela)
        val size = art.dp(13f)
        var x = r.left + art.dp(22f)
        val y = r.bottom - art.dp(22f)
        val itens = listOf("livre" to CenaArt.GREEN, "lento" to CenaArt.MAP_SLOW, "parado" to CenaArt.MAP_STOP)
        art.fit("x", size, art.regular, 0f)
        var largura = art.paint.measureText("ruas e trânsito: TomTom")
        for ((label, _) in itens) largura += art.dp(24f) + art.paint.measureText(label) + art.dp(14f)
        chip.style = Paint.Style.FILL
        chip.color = MAP_CARD
        c.drawRoundRect(x - art.dp(10f), y - art.dp(19f), x + largura + art.dp(10f), y + art.dp(9f), art.dp(9f), art.dp(9f), chip)
        for ((label, color) in itens) {
            chip.style = Paint.Style.FILL
            chip.color = color
            c.drawRoundRect(x, y - art.dp(7f), x + art.dp(18f), y - art.dp(1f), art.dp(3f), art.dp(3f), chip)
            x += art.dp(24f)
            x += art.text(c, label, x, y, size, art.muted, art.regular) + art.dp(14f)
        }
        art.text(c, "ruas e trânsito: TomTom", x, y, size, art.muted, art.regular)
        // um recado pequeno em cima da legenda (sem o trânsito: a chave sem o Traffic API, sem internet)
        v?.aviso?.let { art.text(c, it, r.left + art.dp(22f), y - art.dp(22f), size, art.ambar, art.regular, maxW = r.width() * 0.62f) }
    }

    /** Um aviso no meio do mapa, entre a velocidade (em cima) e o carro (embaixo). */
    private fun statusCard(c: Canvas, status: String, r: RectF) {
        val size = art.dp(17f)
        val w = r.width() * 0.72f
        val y0 = r.top + r.height() * 0.50f
        val box = RectF(r.centerX() - w / 2, y0, r.centerX() + w / 2, y0 + art.dp(50f))
        chip.style = Paint.Style.FILL
        chip.color = MAP_CARD
        c.drawRoundRect(box, art.dp(10f), art.dp(10f), chip)
        art.text(c, status, box.centerX(), box.centerY() + size * 0.36f, size, art.text, art.medium, Paint.Align.CENTER, w - art.dp(24f))
    }

    /** O texto da próxima mudança do trânsito à frente ("lento em 400 m"); null = livre ou sem dado. */
    internal fun trafficText(marcas: List<Transito.Marca>): Pair<String, Int>? {
        val m = marcas.firstOrNull { it.nivel != null && it.nivel != Transito.Nivel.LIVRE } ?: return null
        val color = if (m.nivel == Transito.Nivel.LENTO) CenaArt.MAP_SLOW else CenaArt.MAP_STOP
        val now = m.de < 20.0
        val text = when (m.nivel) {
            Transito.Nivel.FECHADO -> if (now) "via fechada" else "via fechada em ${Transito.metros(m.de)}"
            Transito.Nivel.LENTO -> if (now) "lento por ${Transito.metros(m.ate)}" else "lento em ${Transito.metros(m.de)}"
            else -> if (now) "parado por ${Transito.metros(m.ate)}" else "parado em ${Transito.metros(m.de)}"
        }
        return text to color
    }

    /** O cartão da próxima mudança do trânsito, com a bolinha na cor dela. */
    private fun trafficCard(c: Canvas, marcas: List<Transito.Marca>, left: Float, top: Float) {
        val (text, color) = trafficText(marcas) ?: return
        val size = art.dp(16f)
        art.fit(text, size, art.medium, 0f)
        val tw = art.paint.measureText(text)
        val dot = art.dp(6f)
        val box = RectF(left, top, left + art.dp(14f) + 2 * dot + art.dp(10f) + tw + art.dp(14f), top + art.dp(40f))
        chip.style = Paint.Style.FILL
        chip.color = MAP_CARD
        c.drawRoundRect(box, art.dp(10f), art.dp(10f), chip)
        chip.color = color
        c.drawCircle(box.left + art.dp(14f) + dot, box.centerY(), dot, chip)
        art.text(c, text, box.left + art.dp(14f) + 2 * dot + art.dp(10f), box.centerY() + size * 0.36f, size, color, art.medium)
    }

    /** v97: onde fica o cartão dos pneus no mapa (em cima na direita da visão). */
    private val tyreRect = RectF()
    private val tyreCar = RectF()

    private fun tyreBox(r: RectF) {
        val w = art.dp(156f)
        val h = art.dp(98f)
        val right = r.right - art.dp(14f)
        val top = r.top + art.dp(14f)
        tyreRect.set(right - w, top, right, top + h)
    }

    /**
     * v97, pedido do Wesley em 15/12 ("vê um lugar para a pressão dos pneus aparecer nessa tela também"): no mapa, os
     * pneus num cartão em cima na direita: o carro visto de cima e a pressão de cada pneu do lado dele (em âmbar o pneu
     * com alerta), com "pneus em psi" ou o pneu com problema embaixo.
     */
    private fun tyreCard(c: Canvas, d: EstradaData) {
        val b = tyreRect
        chip.style = Paint.Style.FILL
        chip.color = MAP_CARD
        c.drawRoundRect(b, art.dp(12f), art.dp(12f), chip)
        // o carro visto de cima, no meio
        val cw = art.dp(24f)
        val ch = art.dp(46f)
        val cx = b.centerX()
        val top = b.top + art.dp(12f)
        tyreCar.set(cx - cw / 2, top, cx + cw / 2, top + ch)
        icon.color = art.muted
        icon.strokeWidth = art.dp(1.6f)
        c.drawRoundRect(tyreCar, art.dp(8f), art.dp(8f), icon)
        c.drawLine(tyreCar.left + art.dp(4f), tyreCar.top + ch * 0.32f, tyreCar.right - art.dp(4f), tyreCar.top + ch * 0.32f, icon)
        c.drawLine(tyreCar.left + art.dp(4f), tyreCar.bottom - ch * 0.20f, tyreCar.right - art.dp(4f), tyreCar.bottom - ch * 0.20f, icon)
        // a pressão de cada pneu, do lado dele
        val size = art.dp(17f)
        val yFront = tyreCar.top + ch * 0.22f + size * 0.36f
        val yRear = tyreCar.bottom - ch * 0.20f + size * 0.36f
        for (i in 0..3) {
            val t = d.tyres.getOrNull(i)?.let { CarState.psi(it).toString() } ?: "--"
            val color = if (d.tyreAlerts.getOrElse(i) { false }) art.ambar else art.text
            val y = if (i < 2) yFront else yRear
            if (i % 2 == 0) art.text(c, t, tyreCar.left - art.dp(12f), y, size, color, art.medium, Paint.Align.RIGHT)
            else art.text(c, t, tyreCar.right + art.dp(12f), y, size, color, art.medium)
        }
        val warn = d.tyreAlerts.indexOfFirst { it }
        val cap = if (warn >= 0) "atenção: pneu ${CarState.TYRE[warn]}" else "pneus em psi"
        art.text(
            c, cap, b.centerX(), b.bottom - art.dp(12f), art.dp(12.5f), if (warn >= 0) art.ambar else art.muted, art.regular,
            Paint.Align.CENTER, b.width() - art.dp(16f),
        )
    }

    private fun modoLargura(texto: String): Float {
        art.fit(texto, art.dp(17f), art.medium, 0f)
        return art.paint.measureText(texto) + art.dp(36f)
    }

    /** v130: a beira esquerda do botão Carro/Mapa. */
    private fun modoEsquerda(r: RectF): Float = r.right - art.dp(14f) - modoLargura("Carro") - modoLargura("Mapa") - art.dp(12f)

    /** v95: o botão Carro/Mapa, embaixo na direita da visão (o lado escolhido aceso). */
    private fun modoToggle(c: Canvas, d: EstradaData, r: RectF) {
        val h = art.dp(44f)
        val pad = art.dp(4f)
        val size = art.dp(17f)
        val w1 = modoLargura("Carro")
        val w2 = modoLargura("Mapa")
        val right = r.right - art.dp(14f)
        val bottom = r.bottom - art.dp(12f)
        val outer = RectF(right - w1 - w2 - 3 * pad, bottom - h - 2 * pad, right, bottom)
        chip.style = Paint.Style.FILL
        chip.color = MAP_CARD
        c.drawRoundRect(outer, art.dp(12f), art.dp(12f), chip)
        modoCarro.set(outer.left + pad, outer.top + pad, outer.left + pad + w1, outer.bottom - pad)
        modoMapa.set(modoCarro.right + pad, outer.top + pad, outer.right - pad, outer.bottom - pad)
        val on = if (d.modoMapa) modoMapa else modoCarro
        chip.color = art.ciano
        c.drawRoundRect(on, art.dp(9f), art.dp(9f), chip)
        art.text(c, "Carro", modoCarro.centerX(), modoCarro.centerY() + size * 0.36f, size, if (d.modoMapa) art.muted else TOGGLE_INK, art.medium, Paint.Align.CENTER)
        art.text(c, "Mapa", modoMapa.centerX(), modoMapa.centerY() + size * 0.36f, size, if (d.modoMapa) TOGGLE_INK else art.muted, art.medium, Paint.Align.CENTER)
        // v130: no mapa sem rota, o botão para começar uma, em cima do Carro/Mapa
        btRota.setEmpty()
        if (d.modoMapa && d.rota == null) {
            btRota.set(outer.left, outer.top - art.dp(10f) - h - 2 * pad, outer.right, outer.top - art.dp(10f))
            chip.color = MAP_CARD
            c.drawRoundRect(btRota, art.dp(12f), art.dp(12f), chip)
            art.text(c, "Nova rota", btRota.centerX(), btRota.centerY() + size * 0.36f, size, art.ciano, art.medium, Paint.Align.CENTER)
        }
    }

    /** A velocidade em cima, na esquerda, e embaixo dela a plaquinha da máxima com de onde veio. */
    private fun speedOverlay(c: Canvas, d: EstradaData, r: RectF) {
        val x0 = r.left + art.dp(26f)
        val maxW = r.width() * 0.42f
        val size = min(art.dp(84f), r.height() * 0.21f)
        val base = r.top + art.dp(16f) + size * 0.80f
        art.text(c, d.speed?.toString() ?: "--", x0 - size * 0.04f, base, size, speedColor(d), art.light, maxW = maxW)
        val unitBase = base + size * 0.42f
        val unitText = if (d.stale && d.speed != null) "km/h · leitura parada" else "km/h"
        art.text(c, unitText, x0, unitBase, min(art.dp(18f), size * 0.22f), art.muted, art.regular, maxW = maxW)
        val limit = d.limit ?: return
        val radius = min(art.dp(31f), size * 0.37f)
        val cy = unitBase + art.dp(14f) + radius
        art.speedSign(c, x0 + radius, cy, radius, limit, !d.stale && Limite.over(d.speed, limit))
        d.limitSource?.let {
            art.text(c, "pelo $it", x0 + 2 * radius + art.dp(10f), cy + art.dp(5f), art.dp(13f), art.muted, art.regular, maxW = maxW - 2 * radius)
        }
    }

    /** Em cima, na direita: o ACC (verde ativo com a velocidade programada, cinza esperando) e a distância escolhida. */
    private fun accOverlay(c: Canvas, s: Cena, r: RectF) {
        val xr = r.right - art.dp(20f)
        var y = r.top + art.dp(18f)
        if (s.accActive || s.accStandby) {
            val label = if (s.accActive) "ACC" + (s.accSet?.takeIf { it in 1..250 }?.let { " $it" } ?: "") else "ACC"
            val size = art.dp(20f)
            art.fit(label, size, art.semibold, 0f)
            val tw = art.paint.measureText(label)
            val ch = size + art.dp(14f)
            val box = RectF(xr - tw - art.dp(28f), y, xr, y + ch)
            val rad = art.dp(8f)
            if (s.accActive) {
                chip.style = Paint.Style.FILL
                chip.color = CenaArt.GREEN
                c.drawRoundRect(box, rad, rad, chip)
            } else {
                chip.style = Paint.Style.STROKE
                chip.strokeWidth = art.dp(1.5f)
                chip.color = art.muted
                c.drawRoundRect(box, rad, rad, chip)
            }
            art.text(c, label, box.centerX(), box.centerY() + size * 0.36f, size, if (s.accActive) CHIP_INK else art.muted, art.semibold, Paint.Align.CENTER)
            y = box.bottom + art.dp(12f)
        }
        s.gap?.let { g ->
            val bw = art.dp(24f)
            val bh = art.dp(7f)
            val gap = art.dp(5f)
            var x = xr - 4 * bw - 3 * gap
            art.text(c, "distância", x - art.dp(8f), y + bh, art.dp(14f), art.muted, art.regular, Paint.Align.RIGHT)
            for (i in 0 until 4) {
                chip.style = Paint.Style.FILL
                chip.color = if (i < g) CenaArt.GREEN else CenaArt.BAR_OFF
                c.drawRoundRect(x, y, x + bw, y + bh, bh / 2, bh / 2, chip)
                x += bw + gap
            }
            y += bh + art.dp(14f)
        }
        // v91: o carro da frente fica só no desenho, com a faixa na cor do painel (o texto "carro à frente: perto" saiu:
        // o painel não tem texto, e o "sem carro à frente" afirmava mais do que a central diz)
    }

    /**
     * A pressão de cada pneu do lado da sua roda (os da frente na altura das lanternas, os de trás embaixo), cada uma
     * numa plaquinha escura para não sumir em cima das linhas da faixa. Embaixo, na esquerda, "pneus em psi" ou qual
     * pneu o carro marcou.
     */
    private fun tyreNumbers(c: Canvas, d: EstradaData) {
        val cb = cena.carBox
        if (cb.isEmpty) return
        val size = art.dp(17f)
        val padX = art.dp(6f)
        val padY = art.dp(4f)
        val yFront = cb.top + cb.height() * 0.45f
        val yRear = cb.bottom - cb.height() * 0.04f
        var rearLeft = cb.left
        for (i in 0..3) {
            val t = d.tyres.getOrNull(i)?.let { CarState.psi(it).toString() } ?: "--"
            val color = if (d.tyreAlerts.getOrElse(i) { false }) art.ambar else art.text
            art.fit(t, size, art.medium, 0f)
            val tw = art.paint.measureText(t)
            val x = if (i % 2 == 0) cb.left - art.dp(12f) - tw else cb.right + art.dp(12f)
            val y = if (i < 2) yFront else yRear
            val pill = RectF(x - padX, y - size * 0.70f - padY, x + tw + padX, y + padY)
            chip.style = Paint.Style.FILL
            chip.color = PILL
            c.drawRoundRect(pill, art.dp(6f), art.dp(6f), chip)
            art.text(c, t, x, y, size, color, art.medium)
            if (i == 2) rearLeft = pill.left
        }
        val warn = d.tyreAlerts.indexOfFirst { it }
        val cap = if (warn >= 0) "atenção: pneu ${CarState.TYRE[warn]}" else "pneus em psi"
        val x0 = view.left + art.dp(24f)
        art.text(
            c, cap, x0, view.bottom - art.dp(14f), art.dp(if (warn >= 0) 15f else 13f), if (warn >= 0) art.ambar else art.muted,
            art.regular, maxW = (rearLeft - art.dp(14f) - x0).coerceAtLeast(art.dp(40f)),
        )
    }

    /** "saindo da faixa" do lado da linha que o carro está passando (o alerta de saída de faixa do carro). */
    private fun laneWarning(c: Canvas, s: Cena) {
        if (!s.departLeft && !s.departRight) return
        val cb = cena.carBox
        val y = cb.top + cb.height() * 0.33f
        val size = art.dp(15f)
        if (s.departLeft) art.text(c, "saindo da faixa", cb.left - art.dp(60f), y, size, art.ambar, art.medium, Paint.Align.RIGHT)
        if (s.departRight) art.text(c, "saindo da faixa", cb.right + art.dp(60f), y, size, art.ambar, art.medium, Paint.Align.LEFT)
    }

    // ---------- a linha de cima ----------

    /** Um pedaço da linha de cima: o texto, a cor e se é número (mais forte). */
    private class Seg(val text: String, val color: Int, val strong: Boolean = false)

    /**
     * Os grupos da linha de cima, na ordem em que aparecem. Se não couberem todos (a central em pé), saem nesta ordem:
     * a distância de casa, a hora e a temperatura, a viagem. O consumo real fica sempre.
     */
    private fun infoGroups(d: EstradaData): List<Pair<Int, List<Seg>>> {
        val out = mutableListOf<Pair<Int, List<Seg>>>()
        val clock = listOfNotNull(d.clock.ifBlank { null }, d.outside?.let { "$it° lá fora" }).joinToString(" · ")
        if (clock.isNotBlank()) out += 2 to listOf(Seg(clock, art.muted))
        if (d.tripTime != null || d.tripKm != null) {
            val segs = mutableListOf(Seg("viagem ", art.muted))
            d.tripTime?.let { segs += Seg(it, art.text, true) }
            d.tripKm?.let {
                if (d.tripTime != null) segs += Seg(" · ", art.muted)
                segs += Seg("${CarState.num(it)} km", art.text, true)
            }
            out += 3 to segs
        }
        val use = mutableListOf<Seg>()
        if (d.hevKmL != null || d.overallKmL != null) {
            use += Seg("consumo real ", art.muted)
            d.hevKmL?.let {
                use += Seg("${CarState.dec(it)} km/l", art.green, true)
                use += Seg(" no HEV", art.muted)
            }
            d.overallKmL?.let {
                if (d.hevKmL != null) use += Seg(" · ", art.muted)
                use += Seg("${CarState.dec(it)} km/l", art.text, true)
                use += Seg(" geral", art.muted)
            }
        } else if (d.measuredL != null) {
            use += Seg("consumo real: medindo (${CarState.dec(d.measuredL)} de ${CarState.dec(Consumo.MIN_LITERS)} L)", art.muted)
        }
        if (use.isNotEmpty()) out += 4 to use
        d.homeKm?.let { out += 1 to listOf(Seg("casa a ", art.muted), Seg("${CarState.num(it)} km", art.text, true)) }
        return out
    }

    private val infoSize get() = art.dp(20f)
    private val groupGap get() = art.dp(30f)

    private fun segWidth(s: Seg): Float {
        art.fit(s.text, infoSize, if (s.strong) art.medium else art.regular, 0f)
        return art.paint.measureText(s.text)
    }

    private fun groupWidth(g: List<Seg>): Float = g.sumOf { segWidth(it).toDouble() }.toFloat()

    /** A linha de cima, de [x0] até [x1]: os grupos que couberem, separados por um ponto. */
    private fun infoLine(c: Canvas, d: EstradaData, x0: Float, y: Float, x1: Float) {
        val groups = infoGroups(d).toMutableList()
        val avail = x1 - x0
        fun total() = groups.sumOf { groupWidth(it.second).toDouble() }.toFloat() + groupGap * (groups.size - 1).coerceAtLeast(0)
        // tira os de menor prioridade até caber (o consumo, prioridade 4, fica)
        while (groups.size > 1 && total() > avail) {
            val drop = groups.filter { it.first < 4 }.minByOrNull { it.first } ?: break
            groups.remove(drop)
        }
        var x = x0
        for ((i, g) in groups.withIndex()) {
            if (i > 0) {
                art.text(c, "·", x + groupGap / 2, y, infoSize, art.line, art.medium, Paint.Align.CENTER)
                x += groupGap
            }
            for (s in g.second) {
                if (x >= x1) break
                x += art.text(c, s.text, x, y, infoSize, s.color, if (s.strong) art.medium else art.regular, maxW = x1 - x)
            }
        }
    }

    // ---------- a coluna dos cartões ----------

    /** A marcha: P R N D lado a lado, a engatada em ciano (a ré em âmbar). */
    private fun gearCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val letters = listOf("P", "R", "N", "D").let { if (d.gear != null && d.gear !in it) it + d.gear else it }
        val step = r.width() / letters.size
        val size = min(art.dp(34f), r.height() * 0.5f)
        for ((i, l) in letters.withIndex()) {
            val on = l == d.gear
            val color = if (on) (if (l == "R") art.ambar else art.ciano) else art.dim
            art.text(c, l, r.left + step * (i + 0.5f), r.centerY() + size * 0.36f, size, color, if (on) art.semibold else art.medium, Paint.Align.CENTER)
        }
    }

    /** A bateria e o tanque no mesmo cartão (como na aba Jarvis: bateria primeiro, o tanque com os litros). */
    private fun energyCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val padX = art.dp(22f)
        val gap = art.dp(20f)
        val half = (r.width() - 2 * padX - gap) / 2
        val left = leftBox.at(r.left + padX, r.top, r.left + padX + half, r.bottom)
        val right = rightBox.at(left.right + gap, r.top, r.right - padX, r.bottom)
        block(c, left, d.battery?.let { "$it%" } ?: "--", art.ciano, "bateria" + (d.evRange?.let { " · ${CarState.num(it)} km" } ?: ""), art.muted, art.dp(40f), art.dp(14f))
        block(c, right, d.fuel?.let { "$it%" } ?: "--", art.text, tankCaption(d), art.muted, art.dp(40f), art.dp(14f), extra = d.fuel?.let { " (" + CarState.liters(it) + ")" })
    }

    /** "tanque · 834 km" pelo consumo real; com a autonomia ainda estimada, "tanque · 866 km (estimado)". */
    internal fun tankCaption(d: EstradaData): String =
        "tanque" + (d.fuelRange?.let { " · ${CarState.num(it)} km" + if (d.fuelRangeReal) "" else " (estimado)" } ?: "")

    /** O motor a combustão: o desenho pequeno do motor, a rotação (laranja ligado) e o modo EV/HEV. */
    private fun engineCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val on = if (d.stale) null else d.engineOn
        val rpm = if (d.stale) null else d.rpm
        val padX = art.dp(22f)
        val iw = min(art.dp(44f), r.height() * 0.5f)
        val ih = iw * 36f / 40f
        val color = car.engineTextColor(on)
        engineIcon(c, engineBox.at(r.left + padX, r.centerY() - ih / 2, r.left + padX + iw, r.centerY() + ih / 2), color)
        val mode = when (d.ev) { true -> "EV"; false -> "HEV"; null -> null }
        val what = when (on) {
            true -> "motor a combustão ligado"
            false -> "motor a combustão desligado"
            null -> "motor sem leitura"
        }
        val text = RectF(r.left + padX + iw + art.dp(16f), r.top, r.right - padX, r.bottom)
        block(c, text, car.engineText(on, rpm), color, listOfNotNull(what, mode).joinToString(" · "), art.muted, art.dp(28f), art.dp(14f), art.semibold)
    }

    /** O motor em linhas (o bloco, as duas tampas e as saídas), na cor do estado. */
    private fun engineIcon(c: Canvas, r: RectF, color: Int) {
        val sx = r.width() / 40f
        val sy = r.height() / 36f
        fun x(v: Float) = r.left + v * sx
        fun y(v: Float) = r.top + v * sy
        icon.color = color
        icon.strokeWidth = 2.4f * sx
        c.drawRoundRect(x(6f), y(10f), x(32f), y(30f), 3f * sx, 3f * sx, icon)
        for (x0 in listOf(10f, 22f)) {
            c.drawLine(x(x0), y(10f), x(x0), y(5f), icon)
            c.drawLine(x(x0), y(5f), x(x0 + 8f), y(5f), icon)
            c.drawLine(x(x0 + 8f), y(5f), x(x0 + 8f), y(10f), icon)
        }
        c.drawLine(x(2f), y(16f), x(6f), y(16f), icon)
        c.drawLine(x(2f), y(24f), x(6f), y(24f), icon)
        c.drawLine(x(32f), y(18f), x(38f), y(18f), icon)
    }

    private fun homeCard(c: Canvas, d: EstradaData, r: RectF) {
        art.card(c, r)
        val home = d.homeKm
        val range = d.range
        val inner = homeInner.at(r.left + art.dp(22f), r.top, r.right - art.dp(22f), r.bottom)
        fun show(big: String, color: Int, caption: String, capColor: Int = art.muted) =
            block(c, inner, big, color, caption, capColor, art.dp(32f), art.dp(15f), art.semibold)
        when {
            home == null -> show("--", art.muted, "casa não salva ou sem posição")
            range == null -> show("${CarState.num(home)} km", art.text, "até em casa (sem autonomia agora)")
            home <= 3 -> show("em casa", art.green, "a ${CarState.num(home)} km de casa")
            // v81: "de sobra" só com folga de 10% (no mínimo 20 km); abaixo disso, no limite
            else -> when (Autonomia.state(range, home)) {
                Autonomia.State.OK -> show("${CarState.num(range - home)} km", art.green, "de sobra até em casa")
                Autonomia.State.TIGHT -> show("${CarState.num(range - home)} km", art.ambar, "no limite: abasteça no caminho", art.ambar)
                Autonomia.State.SHORT -> show("faltam ${CarState.num(home - range)} km", art.ambar, "para chegar em casa: abasteça", art.ambar)
            }
        }
    }

    /**
     * O número grande e a legenda embaixo, os dois no meio da altura de [r] e encostados na esquerda. [extra] vai do
     * lado do número, com metade do tamanho (os litros do tanque).
     */
    private fun block(
        c: Canvas, r: RectF, big: String, color: Int, caption: String, capColor: Int, bigSize: Float, capSize: Float,
        face: android.graphics.Typeface? = art.medium, extra: String? = null,
    ) {
        val bs = min(bigSize, r.height() * 0.38f)
        val cs = min(capSize, r.height() * 0.17f)
        val between = art.dp(8f)
        val top = r.centerY() - (bs + between + cs) / 2
        val bigBase = top + bs * 0.86f
        val bigW = art.text(c, big, r.left, bigBase, bs, color, face, maxW = r.width())
        if (extra != null && r.width() - bigW > art.dp(30f)) {
            art.text(c, extra, r.left + bigW, bigBase, art.paint.textSize * 0.5f, color, face, maxW = r.width() - bigW)
        }
        art.text(c, caption, r.left, top + bs + between + cs * 0.86f, cs, capColor, art.regular, maxW = r.width())
    }

    companion object {
        private val EMPTY = EstradaData("", null, null, false, null, null, null, null, null, null, null, null, List(4) { null }, List(4) { false }, null, null)

        /** A letra do "ACC 115" no verde. */
        const val CHIP_INK = 0xFF08281A.toInt()
        /** v95: o fundo dos avisos por cima do mapa e do botão Carro/Mapa. */
        const val MAP_CARD = 0xE60A111E.toInt()
        const val TOGGLE_INK = 0xFF06222A.toInt()

        /** v130: os toques na rota. */
        const val ROTA_FIM = 1
        const val ROTA_WAZE = 2
        const val ROTA_VOZ = 3
        const val ROTA_REPETE = 4
        const val ROTA_NOVA = 5
        internal const val CREDITO_ROTA = MapaAberto.CREDITO + " · rota: OSRM"
        private const val CREDITO_FUNDO = 0x990A111E.toInt()

        /** O fundo dos números dos pneus em cima da estrada. */
        const val PILL = 0xD90A111E.toInt()
    }
}
