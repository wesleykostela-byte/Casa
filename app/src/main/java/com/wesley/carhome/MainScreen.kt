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
    val btnOpen: TextView = root.findViewById(R.id.btnOpen)
    val btnClose: TextView = root.findViewById(R.id.btnClose)
    val btnRemote: TextView = root.findViewById(R.id.btnRemote)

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

    /** A última fala (em cima, pequena) e a resposta (grande; quanto mais longa, menor a letra). */
    fun showExchange(said: String?, answer: String, muted: Boolean) {
        tvSaid.visibility = if (said.isNullOrBlank()) View.GONE else View.VISIBLE
        tvSaid.text = said.orEmpty()
        tvAnswer.text = answer
        tvAnswer.setTextColor(if (muted) suave else texto)
        tvAnswer.textSize = answerSize(answer.length)
        answerScroll.scrollTo(0, 0)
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
            GateInfo.State.OPEN, GateInfo.State.CLOSED, GateInfo.State.PARTLY -> info.since?.let { "desde " + Fmt.day(it, now) } ?: ("lido às " + Fmt.clock(info.readAt))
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
