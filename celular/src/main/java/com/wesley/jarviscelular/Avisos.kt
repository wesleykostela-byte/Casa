package com.wesley.jarviscelular

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import com.wesley.nuvem.EstadoCarro
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Os avisos do celular (v104): mesmo com o app fechado, a cada 15 minutos o celular olha o carro e avisa uma vez:
 * - o carro desligado com janela, porta-malas ou capô aberto (e destravado, quando a central ficou acordada para ver);
 * - um pneu com o alerta do carro (uma vez por dia).
 * Avisos de leituras com mais de 6 horas não saem (seria notícia velha).
 */
object Avisos {
    const val CHANNEL = "avisos"
    private const val JOB_ID = 104
    private const val OLD_MS = 6 * 60 * 60_000L

    class Aviso(val key: String, val titulo: String, val texto: String)

    /** O que avisar agora (as chaves já avisadas ficam de fora). */
    internal fun check(e: EstadoCarro, now: Long, avisados: Set<String>): List<Aviso> {
        if (now - e.em > OLD_MS) return emptyList()
        val out = ArrayList<Aviso>()
        if (e.ligado == false) {
            val off = e.desligadoEm ?: e.em
            val itens = ArrayList<String>()
            val open = e.janelasAbertas
            if (open.isNotEmpty()) itens += if (open.size == 1) "a janela ${EstadoCarro.JANELA[open[0]]} aberta" else "${open.size} janelas abertas"
            if (e.portaMalasAberto) itens += "o porta-malas aberto"
            if (e.capoAberto) itens += "o capô aberto"
            if (Formato.depoisDeDesligar(e) && e.destravadas.isNotEmpty()) itens += "as portas destravadas"
            if (itens.isNotEmpty()) {
                val h = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date(off))
                out += Aviso("aberto-$off-${itens.size}", "O King ficou aberto", "Desligado às $h com " + junta(itens) + ".")
            }
        }
        val pneus = e.pneusAlerta.indices.filter { e.pneusAlerta[it] }
        if (pneus.isNotEmpty()) {
            val dia = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(now))
            val nomes = pneus.map { "${EstadoCarro.PNEU[it]} (${e.pneusPsi.getOrNull(it)?.let { p -> "$p psi" } ?: "sem leitura"})" }
            out += Aviso("pneu-$dia", "Pneu com pressão baixa", "O carro avisou: pneu " + junta(nomes) + ".")
        }
        return out.filter { it.key !in avisados }
    }

    private fun junta(l: List<String>): String = if (l.size <= 1) l.joinToString("") else l.dropLast(1).joinToString(", ") + " e " + l.last()

    fun channel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Avisos do carro", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Janela aberta, porta-malas aberto, pneu baixo"
            })
        }
    }

    /** Mostra os avisos novos e guarda as chaves (para não repetir). */
    fun notify(ctx: Context, e: EstadoCarro, now: Long = System.currentTimeMillis()) {
        val prefs = Conta.prefs(ctx)
        val done = prefs.getStringSet("avisados", emptySet()).orEmpty()
        val novos = check(e, now, done)
        if (novos.isEmpty()) return
        channel(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        for ((i, a) in novos.withIndex()) {
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_aviso)
                .setContentTitle(a.titulo)
                .setContentText(a.texto)
                .setStyle(Notification.BigTextStyle().bigText(a.texto))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try { nm.notify(a.key.hashCode() + i, n) } catch (x: SecurityException) { }
        }
        // guarda as últimas 30 chaves
        val keep = (done + novos.map { it.key }).toList().takeLast(30).toSet()
        prefs.edit().putStringSet("avisados", keep).apply()
    }

    /** Agenda a olhada a cada 15 minutos (com internet), que continua depois de reiniciar o celular. */
    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        if (js.getPendingJob(JOB_ID) != null) return
        val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, AvisosJob::class.java))
            .setPeriodic(15 * 60_000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        try { js.schedule(info) } catch (e: Exception) { }
    }

    fun cancel(ctx: Context) {
        ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }
}

/** A olhada de 15 em 15 minutos: lê o carro, avisa o que for novo e atualiza o widget. */
class AvisosJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        Thread({
            var retry = false
            try {
                if (Conta.connected(app)) {
                    val (e, _) = Conta.fetch(app)
                    if (e != null) Avisos.notify(app, e)
                    CarroWidget.updateAll(app)
                }
            } catch (x: Exception) {
                retry = false
            }
            jobFinished(params, retry)
        }, "avisos").start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

/**
 * O widget da tela inicial (v104): a frase principal (tudo certo ou o que está aberto), a bateria, o tanque, a autonomia e
 * de quando é a leitura. Toque abre o app. Atualiza com o app aberto e a cada 15 minutos.
 */
class CarroWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        updateAll(context)
        if (Conta.connected(context)) Avisos.schedule(context)
    }

    companion object {
        fun updateAll(ctx: Context) {
            val app = ctx.applicationContext
            val manager = AppWidgetManager.getInstance(app) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(app, CarroWidget::class.java))
            if (ids.isEmpty()) return
            val e = Conta.lastState(app)
            val (linha1, linha2) = Formato.widget(e, System.currentTimeMillis())
            val tom = e?.let { Formato.resumo(it).tom } ?: Formato.Tom.NEUTRO
            val v = RemoteViews(app.packageName, R.layout.widget_carro)
            v.setTextViewText(R.id.wResumo, linha1)
            v.setTextViewText(R.id.wEnergia, linha2)
            v.setTextColor(R.id.wResumo, app.getColor(if (tom == Formato.Tom.ATENCAO) R.color.ambar else if (tom == Formato.Tom.OK) R.color.verde else R.color.text))
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            v.setOnClickPendingIntent(R.id.wRoot, PendingIntent.getActivity(app, 1, Intent(app, MainActivity::class.java), flags))
            try { manager.updateAppWidget(ids, v) } catch (x: Exception) { }
        }

        /** Se já pediu a permissão de avisos (Android 13 ou mais novo). */
        fun needsPermission(): Boolean = Build.VERSION.SDK_INT >= 33
    }
}
