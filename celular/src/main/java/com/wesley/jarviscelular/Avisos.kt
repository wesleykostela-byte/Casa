package com.wesley.jarviscelular

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
    /** v106: sem notícias do carro "ligado" há tanto tempo, o desligar provavelmente se perdeu. */
    const val SEM_NOTICIA_MS = 10 * 60_000L
    /** v106: o aviso de "ficou aberto" usa um número só, para sair quando o carro fechar ou ligar. */
    private const val ID_ABERTO = 1_001
    /** v106: as chaves avisadas ficam guardadas por 3 dias. */
    private const val KEEP_KEYS_MS = 3 * 24 * 60 * 60_000L

    /** v109: a mudança no portão do carro é avisada até 2 dias depois (as chaves avisadas ficam 3 dias: não repete). */
    internal const val PORTAO_AVISO_MS = 2 * 24 * 60 * 60_000L
    private val lock = Any()

    class Aviso(val key: String, val titulo: String, val texto: String)

    /** Janela, porta-malas e capô abertos na leitura (o que vale com o carro desligado). */
    private fun abertos(e: EstadoCarro): ArrayList<String> {
        val itens = ArrayList<String>()
        val open = e.janelasAbertas
        if (open.isNotEmpty()) itens += if (open.size == 1) "a janela ${EstadoCarro.JANELA[open[0]]} aberta" else "${open.size} janelas abertas"
        if (e.portaMalasAberto) itens += "o porta-malas aberto"
        if (e.capoAberto) itens += "o capô aberto"
        return itens
    }

    /** O que avisar agora (as chaves já avisadas ficam de fora). */
    internal fun check(e: EstadoCarro, now: Long, avisados: Set<String>): List<Aviso> {
        val out = ArrayList<Aviso>()
        // v109 (auditoria SEG-03): a casa, o raio ou o PIN do portão mudou no carro: o dono fica sabendo (se não foi ele, confere)
        val mudouEm = e.portaoMudouEm
        if (mudouEm != null && mudouEm > 0L && now - mudouEm in 0 until PORTAO_AVISO_MS) {
            val h = SimpleDateFormat("dd/MM 'às' HH:mm", Locale("pt", "BR")).format(Date(mudouEm))
            out += Aviso(
                "portao-${mudouEm - e.acertoMs}",
                "Mudança nas Configurações do carro",
                "No Jarvis do carro, mudaram ${e.portaoMudou ?: "a área do portão"} ($h). Se não foi você, confira as Configurações no carro.",
            )
        }
        // v117 (segunda auditoria, SEG2-03/04): PIN do portão errado várias vezes, posição falsa no carro
        val segEm = e.segurancaEm
        if (segEm != null && segEm > 0L && now - segEm in 0 until PORTAO_AVISO_MS && !e.seguranca.isNullOrBlank()) {
            val h = SimpleDateFormat("dd/MM 'às' HH:mm", Locale("pt", "BR")).format(Date(segEm))
            out += Aviso("seg-${segEm - e.acertoMs}", "Segurança do carro", "No Jarvis do carro, ${e.seguranca} ($h). Se não foi você, confira o carro.")
        }
        // v117 (segunda auditoria, CEL2-02): as mudanças no portão e os avisos de segurança valem por 2 dias, mesmo com a
        // leitura velha (o celular que só olha o carro 6 horas depois ainda avisa); o resto, só com a leitura de até 6 horas
        if (now - e.em > OLD_MS) return out.filter { it.key !in avisados }
        if (e.ligado == false) {
            val off = e.desligadoEm ?: e.em
            val itens = abertos(e)
            if (Formato.depoisDeDesligar(e) && e.destravadas.isNotEmpty()) itens += "as portas destravadas"
            if (itens.isNotEmpty()) {
                val h = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date(off))
                val quando = if (e.desligadoAprox == true) "Desligado antes das $h" else "Desligado às $h"
                // v116 (auditoria CEL2-01): a chave pela hora como veio do carro (o acerto do relógio muda a cada estado)
                out += Aviso("aberto-${off - e.acertoMs}-${itens.size}", "O King ficou aberto", "$quando com " + junta(itens) + ".")
            }
        } else if (e.ligado == true && now - e.em >= SEM_NOTICIA_MS) {
            // v106 (auditoria CEL-03): a última leitura é "ligado" e não veio mais nada há 10 minutos: o aviso do desligar
            // pode ter se perdido (a BYD fecha o app logo depois). Se nessa leitura havia algo aberto, avisa uma vez, com cuidado
            val itens = abertos(e)
            if (itens.isNotEmpty()) {
                val h = SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date(e.em))
                out += Aviso(
                    "semnoticia-${e.em - e.acertoMs}",
                    "O King pode ter ficado aberto",
                    "Sem notícias do carro desde $h. Na última leitura, com o carro ligado, estava com " + junta(itens) + ".",
                )
            }
        }
        val pneus = e.pneusAlerta.indices.filter { e.pneusAlerta[it] }
        if (pneus.isNotEmpty()) {
            // v106 (auditoria CEL-08): o dia da leitura, não o de hoje (a mesma leitura não avisa de novo depois da meia-noite)
            val dia = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(e.em - e.acertoMs))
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
                description = "Janela aberta, porta-malas aberto, pneu baixo, mudança no portão"
            })
        }
    }

    /**
     * As chaves já avisadas, com a hora (v106, auditoria CEL-11: antes um conjunto sem ordem, que podia esquecer uma
     * chave recente e avisar de novo).
     */
    internal fun loadKeys(raw: String?, now: Long): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        try {
            val o = org.json.JSONObject(raw ?: return out)
            for (k in o.keys()) {
                val at = o.optLong(k)
                if (now - at in 0 until KEEP_KEYS_MS) out[k] = at
            }
        } catch (x: Exception) {
        }
        return out
    }

    /** O aviso de "ficou aberto" ainda vale? Com o carro ligado ou tudo fechado numa leitura nova, ele sai da barra. */
    internal fun stillOpen(e: EstadoCarro): Boolean = e.ligado == false && (abertos(e).isNotEmpty() || (Formato.depoisDeDesligar(e) && e.destravadas.isNotEmpty()))

    /** Mostra os avisos novos e guarda as chaves (para não repetir). Um por vez (a tela, o job e o widget chamam). */
    fun notify(ctx: Context, e: EstadoCarro, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        val prefs = Conta.prefs(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return@synchronized
        // v106 (auditoria CEL-15): o carro ligou ou fechou: o aviso antigo de "ficou aberto" sai da barra
        if (!stillOpen(e) && !(e.ligado == true && now - e.em >= SEM_NOTICIA_MS)) {
            try { nm.cancel(ID_ABERTO) } catch (x: Exception) { }
        }
        val keys = loadKeys(prefs.getString("avisados_em", null), now)
        val novos = check(e, now, keys.keys)
        if (novos.isEmpty()) return@synchronized
        channel(ctx)
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        for (a in novos) {
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_aviso)
                .setContentTitle(a.titulo)
                .setContentText(a.texto)
                .setStyle(Notification.BigTextStyle().bigText(a.texto))
                .setContentIntent(open)
                .setAutoCancel(true)
            val id = if (a.key.startsWith("aberto-") || a.key.startsWith("semnoticia-")) ID_ABERTO else a.key.hashCode()
            // v116 (auditoria CEL2-01): o "ficou aberto" que só troca o texto do que já está na barra não toca de novo
            if (id == ID_ABERTO) n.setOnlyAlertOnce(true)
            try { nm.notify(id, n.build()) } catch (x: SecurityException) { }
            keys[a.key] = now
        }
        val o = org.json.JSONObject()
        for ((k, at) in keys) o.put(k, at)
        prefs.edit().putString("avisados_em", o.toString()).remove("avisados").apply()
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
