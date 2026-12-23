package com.wesley.carhome

import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * v130: "Nova rota" pela tela, sem falar: a casa, o trabalho, os últimos destinos e, com o carro parado, um lugar digitado
 * (para quando a voz não entende o nome). Andando, o campo de digitar não aparece.
 */
internal object RotaDialogo {
    /** A velocidade até a qual dá para digitar (km/h). */
    const val PARADO_KMH = 5.0

    fun podeDigitar(kmh: Double?): Boolean = kmh == null || kmh < PARADO_KMH

    fun show(a: AppCompatActivity, vai: (Navegador.Alvo) -> Unit): AlertDialog {
        val d = a.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val lista = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
        }
        val dialogo = AlertDialog.Builder(a)
            .setTitle("Para onde?")
            .setView(ScrollView(a).apply { addView(lista) })
            .setNegativeButton("Fechar", null)
            .create()
        // as cores da tela, e não o cinza do sistema
        dialogo.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(a.getColor(R.color.panel))
                cornerRadius = 18f * d
                setStroke(dp(1), a.getColor(R.color.contorno))
            },
        )

        fun botao(texto: String, cor: Int = R.color.text, quando: () -> Unit) = Button(a).apply {
            text = texto
            isAllCaps = false
            textSize = 18f
            setTextColor(a.getColor(cor))
            setBackgroundResource(R.drawable.btn_contorno)
            stateListAnimator = null
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(18), dp(10), dp(18), dp(10))
            minHeight = dp(60)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener { quando() }
        }
        fun escolhe(alvo: Navegador.Alvo) {
            dialogo.dismiss()
            vai(alvo)
        }
        fun nota(texto: String) = TextView(a).apply {
            text = texto
            textSize = 15f
            setTextColor(a.getColor(R.color.muted))
            setPadding(dp(4), dp(14), dp(4), dp(4))
        }

        val cfg = Config(a)
        cfg.home()?.let { h -> lista.addView(botao("Casa") { escolhe(Navegador.Alvo("casa", h.first, h.second, casa = true)) }) }
        cfg.work()?.let { w -> lista.addView(botao("Trabalho") { escolhe(Navegador.Alvo("o trabalho", w.first, w.second, trabalho = true)) }) }

        if (podeDigitar(Navegador.kmhDeAgora())) {
            val achados = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            val campo = EditText(a).apply {
                hint = "Digite o lugar ou o endereço, com a cidade"
                textSize = 18f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setSingleLine()
            }
            val procurar = {
                val texto = campo.text.toString().trim()
                if (texto.length >= 3) {
                    // o teclado cobre meia tela: sai para os lugares achados aparecerem
                    a.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(campo.windowToken, 0)
                    campo.clearFocus()
                    achados.removeAllViews()
                    achados.addView(nota("Procurando..."))
                    val perto = CarLocation.recent() ?: CarLocation.lastNamed()
                    a.lifecycleScope.launch {
                        val r = withContext(Dispatchers.IO) { Geo.search(texto, perto) }
                        achados.removeAllViews()
                        when {
                            r == null -> achados.addView(nota("Sem resposta do mapa agora. Confira a internet e tente de novo."))
                            r.isEmpty() -> achados.addView(nota("Não achei. Tente com a rua e a cidade."))
                            else -> for (p in r) {
                                val longe = perto?.let { " · ${Fmt.shortDistance(CarLocation.distanceM(it.lat, it.lon, p.lat, p.lon))}" }.orEmpty()
                                achados.addView(botao(p.name + longe) { escolhe(Navegador.Alvo(p.name, p.lat, p.lon)) })
                            }
                        }
                    }
                }
            }
            // a lupa ou o "ir" do teclado, ou o Enter de um teclado de verdade (que vem sem ação, ao apertar e ao soltar)
            campo.setOnEditorActionListener { _, acao, tecla ->
                if (tecla == null || tecla.action == KeyEvent.ACTION_DOWN) procurar()
                acao != EditorInfo.IME_ACTION_NONE
            }
            lista.addView(campo)
            lista.addView(botao("Procurar", R.color.ciano) { procurar() })
            lista.addView(achados)
        } else {
            lista.addView(nota("Com o carro andando, peça pela voz: \"me leva para...\"."))
        }

        val recentes = Navegador.recentes(a)
        if (recentes.isNotEmpty()) {
            val grupo = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            grupo.addView(nota("Últimos destinos"))
            for (r in recentes) grupo.addView(botao(r.nome) { escolhe(r) })
            grupo.addView(
                Button(a, null, android.R.attr.borderlessButtonStyle).apply {
                    text = "Apagar os últimos destinos"
                    isAllCaps = false
                    setOnClickListener {
                        Navegador.apagaRecentes(a)
                        grupo.visibility = View.GONE
                    }
                },
            )
            lista.addView(grupo)
        }
        dialogo.show()
        return dialogo
    }
}
