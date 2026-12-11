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

/**
 * A janela da previsão do tempo: agora, as próximas horas (de 2 em 2) e os próximos dias.
 * Chance de chuva a partir de 40% aparece em ciano.
 */
class WeatherPanel(val root: View) {
    private val ctx: Context = root.context
    private val tvNow: TextView = root.findViewById(R.id.tvTempoNow)
    private val tvDesc: TextView = root.findViewById(R.id.tvTempoDesc)
    private val tvDetail: TextView = root.findViewById(R.id.tvTempoDetail)
    private val tvPlace: TextView = root.findViewById(R.id.tvTempoPlace)
    private val hoursBox: LinearLayout = root.findViewById(R.id.tempoHours)
    private val daysBox: LinearLayout = root.findViewById(R.id.tempoDays)
    val btnClose: TextView = root.findViewById(R.id.btnTempoClose)

    private val texto = ctx.getColor(R.color.text)
    private val suave = ctx.getColor(R.color.muted)
    private val ciano = ctx.getColor(R.color.ciano)
    private val regular: Typeface? = font(R.font.fira_sans_regular)
    private val medium: Typeface? = font(R.font.fira_sans_medium)

    private fun font(id: Int): Typeface? = try { ctx.resources.getFont(id) } catch (e: Exception) { null }

    fun fill(f: Weather.Forecast, now: Long = System.currentTimeMillis()) {
        tvNow.text = Weather.temp(f.now.temp)
        tvDesc.text = Weather.describe(f.now.code).replaceFirstChar { it.uppercase() }
        val detail = mutableListOf("sensação ${Weather.temp(f.now.feels)}")
        if (f.now.humidity >= 0) detail += "umidade ${f.now.humidity}%"
        detail += "vento ${Math.round(f.now.windKmh)} km/h"
        tvDetail.text = detail.joinToString(", ")
        tvPlace.text = (f.place?.let { "$it\n" } ?: "") + "às " + Fmt.clock(f.at)

        hoursBox.removeAllViews()
        f.hours.filterIndexed { i, _ -> i % 2 == 0 }.take(8).forEach { h ->
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            col.addView(text(Weather.hourName(h.time), 15f, suave, regular))
            col.addView(text(Weather.temp(h.temp), 22f, texto, regular))
            col.addView(text("${h.rainChance}%", 15f, if (h.rainChance >= 40) ciano else suave, medium))
            hoursBox.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        daysBox.removeAllViews()
        f.days.take(5).forEach { d ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            row.addView(
                text(Weather.dayName(d.time, now), 19f, texto, regular).apply { gravity = Gravity.START },
                LinearLayout.LayoutParams(dp(130), LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            row.addView(
                text(Weather.describe(d.code).replaceFirstChar { it.uppercase() }, 17f, suave, regular).apply {
                    maxLines = 1
                    gravity = Gravity.START
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                text("chuva ${d.rainChance}%", 16f, if (d.rainChance >= 40) ciano else suave, medium).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(dp(110), LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            row.addView(
                text("${Weather.temp(d.max)} / ${Weather.temp(d.min)}", 19f, texto, regular).apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(dp(110), LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            daysBox.addView(row)
        }
    }

    private fun text(s: String, sp: Float, color: Int, face: Typeface?) = TextView(ctx).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (face != null) typeface = face
        gravity = Gravity.CENTER_HORIZONTAL
    }

    private fun dp(v: Int): Int = Math.round(v * ctx.resources.displayMetrics.density)

    companion object {
        /** Abre a janela da previsão por cima da tela. */
        fun show(ctx: Context, f: Weather.Forecast): Dialog {
            val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_tempo, null)
            val panel = WeatherPanel(view)
            panel.fill(f)
            val dialog = Dialog(ctx)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.setContentView(view)
            panel.btnClose.setOnClickListener { dialog.dismiss() }
            dialog.window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val dm = ctx.resources.displayMetrics
                val max = Math.round(860 * dm.density)
                w.setLayout(minOf(dm.widthPixels - Math.round(48 * dm.density), max), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            dialog.show()
            return dialog
        }
    }
}
