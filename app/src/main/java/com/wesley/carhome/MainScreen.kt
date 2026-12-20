package com.wesley.carhome

import android.content.res.ColorStateList
import android.view.View
import android.widget.ScrollView
import android.widget.TextView

/**
 * As peças da tela principal (modelo B) e como mostrar cada coisa nelas. Só cuida do desenho:
 * quem decide o que mostrar é a [MainActivity]. Serve igual para a central deitada e em pé.
 */
class MainScreen(val root: View) {
    private val ctx = root.context

    val chipWheel: TextView = root.findViewById(R.id.chipWheel)
    val chipGate: TextView = root.findViewById(R.id.chipGate)
    val chipCar: TextView = root.findViewById(R.id.chipCar)
    val chipWeather: TextView = root.findViewById(R.id.chipWeather)
    val chipPlace: TextView = root.findViewById(R.id.chipPlace)
    /** v96: com o Jarvis no painel de instrumentos, "Tirar do painel" em todas as abas. */
    val chipPainel: TextView = root.findViewById(R.id.chipPainel)
    val orb: OrbView = root.findViewById(R.id.orb)
    private val tvOrbHint: TextView = root.findViewById(R.id.tvOrbHint)
    private val tvSaid: TextView = root.findViewById(R.id.tvSaid)
    private val answerScroll: ScrollView = root.findViewById(R.id.answerScroll)
    private val tvAnswer: TextView = root.findViewById(R.id.tvAnswer)
    val workBox: View = root.findViewById(R.id.workBox)
    private val tvWorkWho: TextView = root.findViewById(R.id.tvWorkWho)
    private val tvWorkTag: TextView = root.findViewById(R.id.tvWorkTag)
    private val tvWorkText: TextView = root.findViewById(R.id.tvWorkText)
    val btnReply: TextView = root.findViewById(R.id.btnReply)
    val btnSettings: TextView = root.findViewById(R.id.btnSettings)
    val btnClear: TextView = root.findViewById(R.id.btnClear)
    private val tvGateState: TextView = root.findViewById(R.id.tvGateState)
    private val tvGateSince: TextView = root.findViewById(R.id.tvGateSince)
    private val tvGateHome: TextView = root.findViewById(R.id.tvGateHome)
    private val gateView: GateView = root.findViewById(R.id.gateView)

    // ---------- abas (v71) ----------
    val tabs: TabsView = root.findViewById(R.id.tabs)
    private val jarvisTab: View = root.findViewById(R.id.jarvisTab)
    val estrada: EstradaView = root.findViewById(R.id.estradaView)
    val viagem: ViagemView = root.findViewById(R.id.viagemView)
    val ultimaHora: UltimaHoraView = root.findViewById(R.id.ultimaHoraView)
    val pneus: PneusView = root.findViewById(R.id.pneusView)
    val portao: PortaoView = root.findViewById(R.id.portaoView)

    /** Mostra a aba [i] (veja [Abas]) e esconde as outras. */
    fun showTab(i: Int) {
        tabs.select(i)
        jarvisTab.visibility = if (i == Abas.JARVIS) View.VISIBLE else View.GONE
        estrada.visibility = if (i == Abas.ESTRADA) View.VISIBLE else View.GONE
        viagem.visibility = if (i == Abas.VIAGEM) View.VISIBLE else View.GONE
        ultimaHora.visibility = if (i == Abas.ULTIMA_HORA) View.VISIBLE else View.GONE
        pneus.visibility = if (i == Abas.PNEUS) View.VISIBLE else View.GONE
        portao.visibility = if (i == Abas.PORTAO) View.VISIBLE else View.GONE
    }

    /** Desenho do portão na tela (Configurações > Portão > tipo do portão). */
    fun setGateStyle(basculante: Boolean) {
        gateView.basculante = basculante
    }

    /** Toque no estado ("Aberto"/"Fechado") ou no desenho: corrige à mão o que a tela mostra. */
    fun onGateStateTap(action: () -> Unit) {
        tvGateState.setOnClickListener { action() }
        gateView.setOnClickListener { action() }
    }
    val btnOpen: TextView = root.findViewById(R.id.btnOpen)
    val btnClose: TextView = root.findViewById(R.id.btnClose)
    val btnRemote: TextView = root.findViewById(R.id.btnRemote)
    /** v122: abre a câmera da garagem numa janelinha por cima dos outros apps. */
    val btnCamera: TextView = root.findViewById(R.id.btnCamera)
    private val tvDate: TextView = root.findViewById(R.id.tvDate)
    private val tvGear: TextView = root.findViewById(R.id.tvGear)
    val carDash: View = root.findViewById(R.id.carDash)
    private val dashSpeed: View = root.findViewById(R.id.dashSpeed)
    private val dashBattery: View = root.findViewById(R.id.dashBattery)
    private val dashFuel: View = root.findViewById(R.id.dashFuel)
    private val dashTyres: View = root.findViewById(R.id.dashTyres)
    private val tvDashSpeed: TextView = root.findViewById(R.id.tvDashSpeed)
    private val tvDashBattery: TextView = root.findViewById(R.id.tvDashBattery)
    private val tvDashBatteryNote: TextView = root.findViewById(R.id.tvDashBatteryNote)
    private val tvDashFuel: TextView = root.findViewById(R.id.tvDashFuel)
    private val tvDashFuelNote: TextView = root.findViewById(R.id.tvDashFuelNote)
    private val carFigure: CarDashView = root.findViewById(R.id.carFigure)
    private val tvTyreNote: TextView = root.findViewById(R.id.tvTyreNote)

    private val ciano = ctx.getColor(R.color.ciano)
    private val ambar = ctx.getColor(R.color.ambar)
    private val ambarTinta = ctx.getColor(R.color.ambar_tinta)
    private val texto = ctx.getColor(R.color.text)
    private val suave = ctx.getColor(R.color.muted)
    private val apagado = 0xFF52667F.toInt()

    /** Cor da bolinha de um item da barra de cima. */
    enum class Tone { VOICE, HOME, OFF }

    /** Mostra um item da barra de cima; texto null esconde. */
    fun setChip(chip: TextView, text: String?, tone: Tone?) {
        if (text.isNullOrBlank()) {
            chip.visibility = View.GONE
            return
        }
        chip.visibility = View.VISIBLE
        chip.text = text
        if (tone != null) {
            chip.compoundDrawableTintList = ColorStateList.valueOf(
                when (tone) {
                    Tone.VOICE -> ciano
                    Tone.HOME -> ambar
                    Tone.OFF -> apagado
                },
            )
        }
    }

    /** Bateria e tanque na barra de cima; um alerta (pneu baixo, porta-malas aberto) aparece em âmbar. */
    fun setCarChip(text: String?, alert: Boolean) {
        setChip(chipCar, text, null)
        chipCar.setTextColor(if (alert) ambar else suave)
    }

    fun setOrb(mode: OrbView.Mode, hint: String) {
        orb.mode = mode
        tvOrbHint.text = hint
    }

    /**
     * A última fala (em cima, pequena) e a resposta (grande; quanto mais longa, menor a letra).
     * A saudação ("Boa tarde.") fica menor, para sobrar espaço para o painel do carro.
     */
    fun showExchange(said: String?, answer: String, muted: Boolean, greeting: Boolean = false) {
        tvSaid.visibility = if (said.isNullOrBlank()) View.GONE else View.VISIBLE
        tvSaid.text = said.orEmpty()
        tvAnswer.text = answer
        tvAnswer.setTextColor(if (muted) suave else texto)
        tvAnswer.textSize = if (greeting) 30f else answerSize(answer.length)
        answerScroll.scrollTo(0, 0)
    }

    /**
     * A data, a marcha (no canto) e o painel do carro: velocidade, bateria, tanque e os quatro pneus.
     * `full` = a leitura completa (a cada minuto); `quick` = a rápida do vigia (a cada 5 s); `live` = a do painel
     * (a cada meio segundo, [CarLive]). Vale a mais nova de cada número. Com [stale], a leitura parou há alguns
     * segundos: a velocidade fica apagada e o motor aparece "sem leitura", em vez de parecerem atuais.
     * Sem dados do carro, só a data aparece.
     */
    fun showDash(date: String, full: CarState?, quick: CarState?, live: CarState? = null, stale: Boolean = false) {
        tvDate.text = date
        val newest = listOfNotNull(live, quick, full).maxByOrNull { it.gotAt }
        val gear = newest?.gear ?: full?.gear
        tvGear.visibility = if (gear != null) View.VISIBLE else View.GONE
        tvGear.text = gear?.let { gearText(it) } ?: ""
        tvGear.contentDescription = gear?.let { "Marcha $it" }

        val speed = newest?.speed
        dashSpeed.visibility = if (speed != null) View.VISIBLE else View.GONE
        tvDashSpeed.text = speed?.let { Math.round(it).toString() }.orEmpty()
        tvDashSpeed.setTextColor(if (stale) apagado else texto)

        // bateria e tanque: a leitura do painel traz os dois a cada meio segundo; as autonomias vêm da completa
        val battery = listOfNotNull(live, full).filter { it.battery != null }.maxByOrNull { it.gotAt }?.battery
        dashBattery.visibility = if (battery != null) View.VISIBLE else View.GONE
        tvDashBattery.text = battery?.let { "${Math.round(it)}%" }.orEmpty()
        tvDashBatteryNote.text = "bateria" + (full?.evRange?.let { ", ${CarState.num(it)} km" } ?: "")

        val fuel = listOfNotNull(live, full).filter { it.fuel != null }.maxByOrNull { it.gotAt }?.fuel
        dashFuel.visibility = if (fuel != null) View.VISIBLE else View.GONE
        tvDashFuel.text = fuel?.let { CarState.fuelText(it, suave) } ?: ""
        tvDashFuelNote.text = "tanque" + (full?.fuelRange?.let { ", ${CarState.num(it)} km" } ?: "")

        val tyres = full?.tyres.orEmpty()
        val hasTyres = tyres.any { it != null }
        // o motor muda a toda hora no modo HEV: vale a leitura mais nova que trouxe a rotação
        val engine = listOfNotNull(live, quick, full).filter { it.engineRpm != null }.maxByOrNull { it.gotAt }
        dashTyres.visibility = if (hasTyres || engine != null) View.VISIBLE else View.GONE
        carFigure.show(
            List(4) { tyres.getOrNull(it) },
            (0..3).map { full?.tyreAlert(it) == true },
            if (stale) null else engine?.engineOn,
            if (stale) null else engine?.engineRpm,
            hasEngine = engine != null,
        )
        var warn: String? = null
        for (i in 0..3) {
            val leak = full?.leaks?.getOrNull(i)
            val st = full?.tyreStates?.getOrNull(i)
            val alert = leak == 1 || leak == 2 || st == 1 || st == 2
            if (alert && warn == null) {
                warn = when {
                    leak == 1 || leak == 2 -> "vazamento no " + CarState.TYRE[i]
                    st == 2 -> "baixo no " + CarState.TYRE[i]
                    else -> "alto no " + CarState.TYRE[i]
                }
            }
        }
        tvTyreNote.text = warn ?: if (hasTyres) "pneus, em psi" else "motor"
        tvTyreNote.setTextColor(if (warn != null) ambar else suave)

        carDash.visibility = if (speed != null || battery != null || fuel != null || hasTyres || engine != null) View.VISIBLE else View.GONE
    }

    /** "P R N D" com a marcha atual acesa e maior (ré em âmbar); S ou M entram no fim quando forem a atual. */
    private fun gearText(gear: String): CharSequence {
        val letters = listOf("P", "R", "N", "D").let { if (gear in it) it else it + gear }
        val sb = android.text.SpannableStringBuilder()
        letters.forEachIndexed { i, l ->
            if (i > 0) sb.append("  ")
            val start = sb.length
            sb.append(l)
            val on = l == gear
            sb.setSpan(android.text.style.ForegroundColorSpan(if (on) (if (l == "R") ambar else texto) else apagado), start, sb.length, 0)
            if (on) sb.setSpan(android.text.style.RelativeSizeSpan(1.3f), start, sb.length, 0)
        }
        return sb
    }

    private fun answerSize(len: Int): Float = when {
        len <= 60 -> 44f
        len <= 120 -> 36f
        len <= 220 -> 30f
        len <= 400 -> 25f
        else -> 22f
    }

    /** Faixa do Jarvis do trabalho: a última mensagem dele (ou o convite para mandar um recado). */
    fun showWork(msg: JarvisListener.WorkMessage?, now: Long = System.currentTimeMillis()) {
        if (msg == null) {
            tvWorkWho.text = "Jarvis do trabalho"
            tvWorkTag.visibility = View.GONE
            tvWorkText.text = "Nenhuma mensagem ainda."
            tvWorkText.setTextColor(suave)
            btnReply.text = "Mandar recado"
        } else {
            tvWorkWho.text = "Jarvis do trabalho, " + Fmt.day(msg.at, now)
            tvWorkTag.visibility = View.VISIBLE
            tvWorkText.text = msg.text
            tvWorkText.setTextColor(texto)
            btnReply.text = "Responder"
        }
    }

    /**
     * Coluna do portão. `homeLine` = distância de casa (null se a casa não está salva); `far` = longe
     * demais para acionar (os botões ficam apagados). `armed` = botão esperando o segundo toque
     * (false = Abrir, true = Fechar).
     */
    fun showGate(
        info: GateInfo,
        homeLine: String?,
        far: Boolean,
        armed: Boolean?,
        now: Long = System.currentTimeMillis(),
        remoteOffer: Boolean = false,
    ) {
        // longe de casa e ainda bloqueado: o link "Liberar de longe por 5 minutos"
        btnRemote.visibility = if (remoteOffer) View.VISIBLE else View.GONE
        val (word, color) = when (info.state) {
            GateInfo.State.OPEN -> "Aberto" to ambar
            GateInfo.State.CLOSED -> "Fechado" to texto
            GateInfo.State.OPENING -> "Abrindo" to ambar
            GateInfo.State.CLOSING -> "Fechando" to ambar
            GateInfo.State.PARTLY -> "Entreaberto" to ambar
            GateInfo.State.UNKNOWN -> "Sem leitura" to suave
            GateInfo.State.OFFLINE -> "Sem conexão" to suave
            GateInfo.State.NOT_SET -> "Não configurado" to suave
        }
        tvGateState.text = word
        tvGateState.setTextColor(color)
        tvGateSince.text = when (info.state) {
            GateInfo.State.OPEN, GateInfo.State.CLOSED, GateInfo.State.PARTLY -> when {
                info.manual -> "marcado à mão" + (info.since?.let { " (" + Fmt.day(it, now) + ")" } ?: "")
                // "Fechei às 05:11, mas o sensor não confirmou. Se fechou, toque aqui."
                info.note != null -> info.note
                else -> info.since?.let { "desde " + Fmt.day(it, now) } ?: ("lido às " + Fmt.clock(info.readAt))
            }
            GateInfo.State.OPENING, GateInfo.State.CLOSING -> info.since?.let { "em movimento desde " + Fmt.clock(it) } ?: "em movimento"
            else -> info.note.orEmpty()
        }
        tvGateSince.visibility = if (tvGateSince.text.isNullOrBlank()) View.GONE else View.VISIBLE
        tvGateHome.visibility = if (homeLine == null) View.GONE else View.VISIBLE
        tvGateHome.text = homeLine.orEmpty()
        gateView.show(info.state)
        val primary = when (info.state) {
            GateInfo.State.CLOSED -> btnOpen
            GateInfo.State.OPEN -> btnClose
            else -> null
        }
        // longe de casa: nenhum botão em destaque e os dois apagados (tocar explica por que não aciona)
        styleButton(btnOpen, !far && primary === btnOpen, if (armed == false) "Toque de novo" else "Abrir", far)
        styleButton(btnClose, !far && primary === btnClose, if (armed == true) "Toque de novo" else "Fechar", far)
    }

    private fun styleButton(b: TextView, primary: Boolean, label: String, far: Boolean) {
        b.text = label
        b.setBackgroundResource(if (primary) R.drawable.btn_ambar else R.drawable.btn_contorno)
        b.setTextColor(
            when {
                primary -> ambarTinta
                far -> apagado
                else -> texto
            },
        )
    }
}
