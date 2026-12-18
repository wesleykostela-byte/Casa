package com.wesley.jarviscelular

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.wesley.nuvem.EstadoCarro

/**
 * O widget do carro na tela inicial (v104; refeito na v105, pedido do Wesley: "pode melhorar ele e colocar mais
 * informação"). O Android escolhe o desenho pelo espaço:
 * - pequeno: a frase, a bateria e o tanque;
 * - largo e baixo (uma fileira): os anéis da bateria e do tanque, a frase e a autonomia;
 * - grande (o 4x2 e o 6x2): os anéis com os km, a frase e 4 linhas (onde está, ligado ou desligado, autonomia, pneus);
 * - alto (3 fileiras ou mais): mais 3 linhas (temperatura lá fora, km da semana e a próxima revisão).
 * Toque abre o app; o botão de atualizar lê o carro na hora. Sozinho, atualiza a cada 15 minutos e com o app aberto.
 */
class CarroWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        updateAll(context)
        if (Conta.connected(context)) Avisos.schedule(context)
    }

    /** Mudou de tamanho (no Android antes do 12 o desenho é escolhido aqui). */
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) {
        updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ATUALIZAR) {
            super.onReceive(context, intent)
            return
        }
        // o botão de atualizar: mostra "atualizando", lê o carro e redesenha. v106 (auditoria CEL-10): só o estado, com no
        // máximo 8 s (o Android dá pouco tempo a quem recebe um aviso); falhando, mostra "sem conexão" por um tempo
        val app = context.applicationContext
        val pending = goAsync()
        updateAll(app, atualizando = true)
        Thread({
            var ok = false
            try {
                if (Conta.connected(app)) {
                    val job = java.util.concurrent.Executors.newSingleThreadExecutor()
                    try {
                        val e = job.submit<com.wesley.nuvem.EstadoCarro?> { Conta.fetchEstado(app) }.get(8, java.util.concurrent.TimeUnit.SECONDS)
                        if (e != null) Avisos.notify(app, e)
                        ok = true
                    } finally {
                        job.shutdownNow()
                    }
                }
            } catch (x: Exception) {
                Log.i(TAG, "atualizar pelo widget falhou: ${x.javaClass.simpleName}")
            }
            if (!ok) falhouAt = System.currentTimeMillis()
            updateAll(app)
            pending.finish()
        }, "widget").start()
    }

    enum class Tamanho { PEQUENO, LARGO, GRANDE, ALTO }

    companion object {
        const val ATUALIZAR = "com.wesley.jarviscelular.ATUALIZAR"
        private const val TAG = "widget"
        /** v106: quando o botão de atualizar falhou (o widget mostra "sem conexão" por 2 minutos). */
        @Volatile private var falhouAt = 0L
        /** O anel da bateria e do tanque (dp). */
        private const val ANEL_DP = 52

        /** Os 7 lugares de linha do desenho grande (os 4 ao lado dos anéis e os 3 de baixo, no alto). */
        private val LINHAS = intArrayOf(R.id.wL1, R.id.wL2, R.id.wL3, R.id.wL4, R.id.wL5, R.id.wL6, R.id.wL7)
        private val ICONES = intArrayOf(R.id.wI1, R.id.wI2, R.id.wI3, R.id.wI4, R.id.wI5, R.id.wI6, R.id.wI7)
        private val TEXTOS = intArrayOf(R.id.wT1, R.id.wT2, R.id.wT3, R.id.wT4, R.id.wT5, R.id.wT6, R.id.wT7)

        fun updateAll(ctx: Context, atualizando: Boolean = false) {
            val app = ctx.applicationContext
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, CarroWidget::class.java))
            if (ids.isEmpty()) return
            val e = Conta.lastState(app)
            val now = System.currentTimeMillis()
            val conferido = Conta.conferido(app)
            for (id in ids) {
                try {
                    manager.updateAppWidget(id, views(app, e, now, conferido, atualizando, manager.getAppWidgetOptions(id)))
                } catch (x: Exception) {
                    // v106 (auditoria EST-06/COD-15): o erro fica no logcat em vez de sumir
                    Log.w(TAG, "não atualizei o widget $id: ${x.javaClass.simpleName}: ${x.message}")
                }
            }
        }

        /** O tamanho pelo espaço (dp), para o Android antes do 12 (do 12 em diante o próprio Android escolhe). */
        fun tamanho(w: Int, h: Int): Tamanho = when {
            w >= 230 && h >= 250 -> Tamanho.ALTO
            w >= 230 && h >= 160 -> Tamanho.GRANDE
            w >= 200 && h >= 80 -> Tamanho.LARGO
            else -> Tamanho.PEQUENO
        }

        private fun views(ctx: Context, e: EstadoCarro?, now: Long, conferido: Long, atualizando: Boolean, options: Bundle?): RemoteViews {
            val d = ctx.resources.displayMetrics.density
            val px = (ANEL_DP * d).toInt()
            val bat = anel(e?.bateria, ctx.getColor(R.color.ciano), ctx.getColor(R.color.contorno), px)
            val tan = anel(e?.tanque, ctx.getColor(R.color.text), ctx.getColor(R.color.contorno), px)
            // v118 (auditoria CEL-07, que ficou pela metade): o login foi recusado de vez (a conta saiu): o widget pede para
            // entrar de novo, em vez de seguir mostrando o último estado como se estivesse tudo certo
            val est = if (Conta.connected(ctx)) e else null
            fun b(t: Tamanho) = build(ctx, t, est, now, conferido, atualizando, bat, tan)
            if (Build.VERSION.SDK_INT >= 31) {
                return RemoteViews(
                    mapOf(
                        SizeF(100f, 40f) to b(Tamanho.PEQUENO),
                        SizeF(200f, 80f) to b(Tamanho.LARGO),
                        SizeF(230f, 160f) to b(Tamanho.GRANDE),
                        SizeF(230f, 250f) to b(Tamanho.ALTO),
                    ),
                )
            }
            val w = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0
            val h = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) ?: 0
            return b(if (w == 0 || h == 0) Tamanho.GRANDE else tamanho(w, h))
        }

        /** Um desenho do widget. [bat] e [tan]: os anéis já desenhados (os mesmos para todos os tamanhos). */
        fun build(
            ctx: Context, t: Tamanho, e: EstadoCarro?, now: Long, conferido: Long, atualizando: Boolean,
            bat: Bitmap? = null, tan: Bitmap? = null,
        ): RemoteViews {
            val layout = when (t) {
                Tamanho.PEQUENO -> R.layout.widget_carro_pequeno
                Tamanho.LARGO -> R.layout.widget_carro_largo
                else -> R.layout.widget_carro
            }
            val v = RemoteViews(ctx.packageName, layout)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            // v106 (auditoria CEL-12): com o app já aberto atrás, volta para ele em vez de abrir outra cópia da tela
            val open = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            v.setOnClickPendingIntent(R.id.wRoot, PendingIntent.getActivity(ctx, 1, open, flags))
            if (t != Tamanho.PEQUENO) {
                val refresh = Intent(ctx, CarroWidget::class.java).setAction(ATUALIZAR)
                v.setOnClickPendingIntent(R.id.wAtualizar, PendingIntent.getBroadcast(ctx, 2, refresh, flags))
            }
            val muted = ctx.getColor(R.color.muted)
            // v118 (auditoria CEL-10, que ficou pela metade): o largo também mostra "atualizando" e "sem conexão agora"
            if (t == Tamanho.GRANDE || t == Tamanho.ALTO || t == Tamanho.LARGO) {
                v.setTextViewText(
                    R.id.wConferido,
                    // v106 (auditoria CEL-05): é a hora em que o celular conferiu o banco, não a da leitura do carro (essa está
                    // nas linhas: "Desligado às", "Ligado, leitura às")
                    when {
                        atualizando -> "atualizando"
                        now - falhouAt in 0 until 2 * 60_000L -> "sem conexão agora"
                        conferido > 0L -> "conferido " + Formato.quando(conferido, now)
                        else -> ""
                    },
                )
            }
            if (e == null) {
                v.setTextViewText(R.id.wResumo, if (Conta.connected(ctx)) "O carro ainda não mandou nada" else "Abra o app para entrar")
                v.setTextColor(R.id.wResumo, ctx.getColor(R.color.text))
                when (t) {
                    Tamanho.PEQUENO -> v.setTextViewText(R.id.wLinha, "")
                    Tamanho.LARGO -> {
                        v.setViewVisibility(R.id.wAneis, View.GONE)
                        v.setTextViewText(R.id.wLinha, "")
                    }
                    else -> v.setViewVisibility(R.id.wCorpo, View.GONE)
                }
                return v
            }
            val r = Formato.widgetResumo(e, now)
            v.setTextViewText(R.id.wResumo, r.texto)
            v.setTextColor(R.id.wResumo, cor(ctx, r.tom, ctx.getColor(R.color.text)))
            when (t) {
                Tamanho.PEQUENO -> v.setTextViewText(R.id.wLinha, Formato.widgetPequeno(e, now))
                Tamanho.LARGO -> {
                    aneis(v, e, bat, tan)
                    v.setTextViewText(R.id.wLinha, Formato.widgetLargo(e, now))
                }
                Tamanho.GRANDE, Tamanho.ALTO -> {
                    aneis(v, e, bat, tan)
                    v.setTextViewText(R.id.wBatNome, if (e.carregando == true) "carregando" else "bateria")
                    v.setTextColor(R.id.wBatNome, if (e.carregando == true) ctx.getColor(R.color.ciano) else muted)
                    v.setTextViewText(R.id.wBatKm, e.autonomiaEletrica?.let { "${Formato.num(it)} km" } ?: "")
                    v.setTextViewText(R.id.wTanKm, e.autonomiaTanque?.let { "${Formato.num(it)} km" } ?: "")
                    val itens = Formato.widgetItens(e, now).take(if (t == Tamanho.ALTO) 7 else 4)
                    for (i in LINHAS.indices) {
                        val item = itens.getOrNull(i)
                        if (item == null) {
                            v.setViewVisibility(LINHAS[i], View.GONE)
                            continue
                        }
                        val atencao = item.tom == Formato.Tom.ATENCAO
                        v.setViewVisibility(LINHAS[i], View.VISIBLE)
                        v.setImageViewResource(ICONES[i], icone(item.icone))
                        v.setInt(ICONES[i], "setColorFilter", if (atencao) ctx.getColor(R.color.ambar) else muted)
                        v.setTextViewText(TEXTOS[i], item.texto)
                        v.setTextColor(TEXTOS[i], if (atencao) ctx.getColor(R.color.ambar) else ctx.getColor(R.color.text))
                    }
                    v.setViewVisibility(R.id.wMais, if (itens.size > 4) View.VISIBLE else View.GONE)
                }
            }
            return v
        }

        private fun aneis(v: RemoteViews, e: EstadoCarro, bat: Bitmap?, tan: Bitmap?) {
            bat?.let { v.setImageViewBitmap(R.id.wAnelBat, it) }
            tan?.let { v.setImageViewBitmap(R.id.wAnelTan, it) }
            v.setTextViewText(R.id.wBatPct, e.bateria?.let { "$it%" } ?: "--")
            v.setTextViewText(R.id.wTanPct, e.tanque?.let { "$it%" } ?: "--")
        }

        private fun cor(ctx: Context, tom: Formato.Tom, neutro: Int): Int = when (tom) {
            Formato.Tom.OK -> ctx.getColor(R.color.verde)
            Formato.Tom.ATENCAO -> ctx.getColor(R.color.ambar)
            Formato.Tom.NEUTRO -> neutro
        }

        private fun icone(i: Formato.Icone): Int = when (i) {
            Formato.Icone.CASA -> R.drawable.ic_w_casa
            Formato.Icone.LOCAL -> R.drawable.ic_w_local
            Formato.Icone.LIGADO -> R.drawable.ic_w_ligado
            Formato.Icone.PARADO -> R.drawable.ic_w_parado
            Formato.Icone.AUTONOMIA -> R.drawable.ic_w_autonomia
            Formato.Icone.PNEU -> R.drawable.ic_w_pneu
            Formato.Icone.TEMPERATURA -> R.drawable.ic_w_temperatura
            Formato.Icone.ROTA -> R.drawable.ic_w_rota
            Formato.Icone.REVISAO -> R.drawable.ic_w_revisao
        }

        /** O anel de 270° (aberto embaixo), como os do app: o trilho e a parte cheia. */
        fun anel(pct: Int?, cor: Int, trilho: Int, px: Int): Bitmap {
            val b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val largura = px * 0.09f
            val inset = largura / 2f + 1f
            val r = RectF(inset, inset, px - inset, px - inset)
            Anel.desenhar(c, r, pct, cor, trilho, largura, p)
            return b
        }

    }
}
