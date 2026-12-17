package com.wesley.carhome

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * A janela dos dados do carro: bateria e tanque em destaque, e embaixo autonomia, temperatura,
 * ar, janelas, portas, pneus e hodômetro. O que precisa de atenção aparece em âmbar.
 */
class CarPanel(val root: View) {
    private val ctx: Context = root.context
    private val boxBattery: View = root.findViewById(R.id.boxCarBattery)
    private val boxFuel: View = root.findViewById(R.id.boxCarFuel)
    private val tvBattery: TextView = root.findViewById(R.id.tvCarBattery)
    private val tvFuel: TextView = root.findViewById(R.id.tvCarFuel)
    private val tvRead: TextView = root.findViewById(R.id.tvCarRead)
    private val rows: LinearLayout = root.findViewById(R.id.carRows)
    val btnWindows: TextView = root.findViewById(R.id.btnCarWindows)
    val btnClose: TextView = root.findViewById(R.id.btnCarClose)

    private val texto = ctx.getColor(R.color.text)
    private val suave = ctx.getColor(R.color.muted)
    private val ambar = ctx.getColor(R.color.ambar)
    private val regular: Typeface? = font(R.font.fira_sans_regular)

    private fun font(id: Int): Typeface? = try { ctx.resources.getFont(id) } catch (e: Exception) { null }

    /** Mostra uma leitura; sem leitura, mostra `waiting` (ex.: "Lendo o carro…"). */
    fun fill(s: CarState?, waiting: String? = null) {
        rows.removeAllViews()
        if (s == null || !s.hasData) {
            boxBattery.visibility = View.GONE
            boxFuel.visibility = View.GONE
            tvRead.text = ""
            row("Carro", waiting ?: "O carro ainda não mandou dados.", false)
            btnWindows.visibility = View.GONE
            return
        }
        boxBattery.visibility = if (s.battery != null) View.VISIBLE else View.GONE
        boxFuel.visibility = if (s.fuel != null) View.VISIBLE else View.GONE
        tvBattery.text = s.battery?.let { "${it.roundToInt()}%" }.orEmpty()
        tvFuel.text = s.fuel?.let { CarState.fuelText(it) } ?: ""
        tvRead.text = (waiting?.let { "$it\n" } ?: "") + "lido às " + Fmt.clock(s.at)

        val range = listOfNotNull(
            s.evRange?.let { "${CarState.num(it)} km elétrico" },
            s.fuelRange?.let { "${CarState.num(it)} km a combustível" },
        )
        if (range.isNotEmpty()) {
            // v106: estes km são os da BYD (o Jarvis tem a conta dele na aba Estrada)
            row("Autonomia (BYD)", range.joinToString(", ") + if (range.size == 2) ", ${CarState.num(s.range!!)} km no total" else "", false)
        }
        s.outside?.let { row("Lá fora", "$it °C", false) }
        acLine(s)?.let { row("Ar", it, false) }
        if (s.windows.any { it != null }) {
            val open = s.openWindows()
            val text = if (open.isEmpty()) "todas fechadas" else open.joinToString(", ") { i ->
                val p = s.windows[i] ?: 0
                CarState.WINDOW[i].removePrefix("do ") + if (p >= 97) " toda aberta" else " $p% aberta"
            }
            row("Janelas", text, open.isNotEmpty())
        }
        if (s.doors.any { it != null }) {
            val open = s.doors.indices.filter { s.doors[it] == 1 }
            val text = when {
                open.isEmpty() -> "fechadas, inclusive capô e porta-malas"
                else -> CarState.joinPt(open.map { CarState.DOOR[it] }) + if (open.size > 1) " abertos" else " aberto"
            }
            row("Portas", text, open.isNotEmpty())
        }
        tyresLine(s)?.let { (text, alert) -> row("Pneus", text, alert) }
        s.odometer?.let { row("Hodômetro", "${CarState.num(it)} km", false) }
        val use = listOfNotNull(s.elecUse?.let { "${CarState.dec(it)} kWh/100 km" }, s.fuelUse?.let { "${CarState.dec(it)} L/100 km" })
        if (use.isNotEmpty()) row("Consumo médio", use.joinToString(" e "), false)
        btnWindows.visibility = if (s.openWindows().isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun acLine(s: CarState): String? {
        val on = s.acOn ?: return null
        if (!on) return "desligado"
        val parts = mutableListOf("ligado")
        s.acTemp?.let { parts += "$it °C" }
        s.fan?.let { parts += "ventilação $it" }
        if (s.acAuto == true) parts += "automático"
        if (s.recirculate == true) parts += "recirculando"
        return parts.joinToString(", ")
    }

    private fun tyresLine(s: CarState): Pair<String, Boolean>? {
        if (s.tyres.all { it == null }) return null
        fun v(i: Int) = s.tyres[i]?.let { "${CarState.psi(it)}" } ?: "?"
        val alerts = s.tyres.indices.mapNotNull { i ->
            when {
                s.leaks[i] == 1 || s.leaks[i] == 2 -> "vazamento no ${CarState.TYRE[i]}"
                s.tyreStates[i] == 2 -> "baixo no ${CarState.TYRE[i]}"
                s.tyreStates[i] == 1 -> "alto no ${CarState.TYRE[i]}"
                else -> null
            }
        }
        val text = "frente ${v(0)} e ${v(1)} psi, trás ${v(2)} e ${v(3)} psi" +
            if (alerts.isNotEmpty()) "; " + CarState.joinPt(alerts) else ""
        return text to alerts.isNotEmpty()
    }

    private fun row(label: String, value: String, alert: Boolean) {
        val line = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(0, dp(7), 0, dp(7))
        }
        line.addView(text(label, 17f, suave), LinearLayout.LayoutParams(dp(170), LinearLayout.LayoutParams.WRAP_CONTENT))
        line.addView(text(value, 19f, if (alert) ambar else texto), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        rows.addView(line)
    }

    private fun text(s: String, sp: Float, color: Int) = TextView(ctx).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (regular != null) typeface = regular
        gravity = Gravity.START
    }

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).roundToInt()

    companion object {
        /** Abre a janela dos dados do carro por cima da tela. */
        fun show(ctx: Context, s: CarState?, waiting: String?): Pair<Dialog, CarPanel> {
            val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_carro, null)
            val panel = CarPanel(view)
            panel.fill(s, waiting)
            val dialog = Dialog(ctx)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(view)
            panel.btnClose.setOnClickListener { dialog.dismiss() }
            dialog.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val dm = ctx.resources.displayMetrics
                val max = (860 * dm.density).roundToInt()
                w.setLayout(minOf(dm.widthPixels - (48 * dm.density).roundToInt(), max), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            dialog.show()
            return dialog to panel
        }
    }
}
