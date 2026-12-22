package com.wesley.casanatv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.wesley.nuvem.PortaoFio
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * v5: também a ponte da câmera (vinda do app "Casa na TV", que sai): o carro chega na porta 8554 do Fire Stick pelo
 * Tailscale e a ponte repassa para a câmera; e o Tailscale ligado sozinho (confere de minuto em minuto).
 *
 * v4: o vigia da madrugada. Teste para saber se o Fire Stick aguenta ficar acordado a noite toda (base para ele vigiar a
 * câmera e mandar as fotos de movimento para a nuvem). Fica em primeiro plano, segura o processador e o Wi-Fi acordados
 * e, de minuto em minuto, anota um sinal e se a câmera respondeu. Um buraco de mais de 2,5 min entre dois sinais é uma
 * "pausa" (o Fire Stick dormiu ou o app foi fechado). O resultado aparece na tela Configurar.
 */
class Vigia : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private lateinit var aj: Ajustes
    private var ponte: Ponte? = null
    private var doCarro: PortaoDoCarro? = null
    /** v6: as câmeras no site (o Claude, o banco, os avisos) e o vigia da câmera. */
    private var cameras: Cameras? = null
    private var olho: Olho? = null

    private val tique = object : Runnable {
        override fun run() {
            pulso()
            // a ponte de pé (se a porta estava ocupada pelo app antigo, tenta de novo até ele sair)
            if (ponte?.running != true) ligarPonte()
            try {
                Tailscale.garantir(this@Vigia, "o Tailscale não estava conectado")
            } catch (e: Exception) { }
            garantirOlho()
            Direto.ligar(this@Vigia)
            ligarPortaoDoCarro()
            cameras?.minuto()
            main.postDelayed(this, PERIODO_MS)
        }
    }

    private fun ligarPonte() {
        try {
            ponte?.start()
            Estado.ligada = ponte?.running == true
        } catch (e: Exception) {
            Estado.ligada = false
            val m = e.message.orEmpty()
            Estado.evento(
                if (m.contains("in use", true) || m.contains("EADDRINUSE")) "a porta ${Ponte.DEFAULT_PORT} está ocupada (o app Casa na TV antigo ainda está instalado?)"
                else "não consegui abrir a porta ${Ponte.DEFAULT_PORT}: $m",
            )
        }
    }

    /** v17: o portão atendendo o carro pelo Tailscale (se a porta estava ocupada, tenta de novo no próximo minuto). */
    private fun ligarPortaoDoCarro() {
        val c = doCarro ?: return
        val estava = c.ligado
        try {
            c.ligar()
        } catch (e: Exception) {
            if (Estado.portaoDoCarro != "erro") Estado.evento("não consegui abrir a porta ${PortaoFio.PORTA} para o portão do carro: ${e.message}")
            Estado.portaoDoCarro = "erro"
            return
        }
        if (!estava) Estado.evento("o portão atende o carro na porta ${PortaoFio.PORTA}")
        Estado.portaoDoCarro = "esperando"
    }

    override fun onCreate() {
        super.onCreate()
        aj = Ajustes(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CANAL, "Vigia da câmera", NotificationManager.IMPORTANCE_MIN))
        val aviso = Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.icone)
            .setContentTitle("Casa")
            .setContentText("Vigia da câmera e ponte ligados")
            .setOngoing(true)
            .build()
        startForeground(NOTIFICACAO, aviso)
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "casa:vigia")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        @Suppress("DEPRECATION")
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "casa:vigia")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
        Diario.comecou(aj)
        val app = applicationContext
        ponte = Ponte(
            Ponte.DEFAULT_PORT,
            target = { Ajustes(app).camIp to 554 },
            events = { Estado.evento(it) },
            onActive = { n -> Estado.conexoes = n },
        )
        ligarPonte()
        // v15: o portão direto pela rede de casa
        Direto.ligar(app)
        // v17: e o carro chega nele pelo Tailscale
        doCarro = PortaoDoCarro(Ajustes(app), { SystemClock.elapsedRealtime() })
        ligarPortaoDoCarro()
        cameras = Cameras(app).also { c -> olho = Olho(app, c) }
        main.post(tique)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v6: a página de configuração mudou algo (a chave do Claude, ligar ou desligar o vigia): aplica na hora
        garantirOlho()
        return START_STICKY
    }

    /** v6: o vigia da câmera ligado só com a câmera e o Firebase configurados (e se o Wesley não desligou). */
    private fun garantirOlho() {
        val c = cameras ?: return
        val o = olho ?: return
        if (aj.olhoPronto) {
            c.ligar()
            o.ligar()
        } else {
            o.desligar()
            Visao.estado = when {
                !aj.olhoLigado -> "desligado na configuração"
                !aj.cameraPronta -> "falta configurar a câmera"
                else -> "falta entrar no Firebase"
            }
            if (aj.carroPronto) c.ligar()
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(tique)
        olho?.desligar()
        olho = null
        cameras?.desligar()
        cameras = null
        doCarro?.desligar()
        doCarro = null
        Direto.desligar()
        ponte?.stop()
        ponte = null
        Estado.ligada = false
        try { wake?.release() } catch (e: Exception) { }
        try { wifi?.release() } catch (e: Exception) { }
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun pulso() {
        if (io.isShutdown) return
        io.execute {
            val cam = if (!aj.cameraPronta) null else try {
                Socket().use { it.connect(InetSocketAddress(aj.camIp, 554), 2500) }
                true
            } catch (e: Exception) {
                false
            }
            Diario.pulso(aj, cam)
        }
    }

    companion object {
        const val PERIODO_MS = 60_000L
        private const val CANAL = "vigia"
        private const val NOTIFICACAO = 7

        fun ligar(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, Vigia::class.java))
            } catch (e: Exception) { }
        }
    }
}

/** Liga o vigia e a ponte quando o Fire Stick liga e depois de atualizar o app; e pede o Tailscale conectado. */
class AoLigar : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val porque = if (intent.action == Intent.ACTION_BOOT_COMPLETED) "o aparelho ligou" else "app atualizado"
        Estado.evento("ligando o vigia e a ponte ($porque)")
        Vigia.ligar(context)
        try {
            Tailscale.garantir(context, porque)
        } catch (e: Exception) { }
    }
}

/** O diário do vigia (fica no Fire TV). */
object Diario {
    /** Mais que isso sem sinal = uma pausa (o sinal é de minuto em minuto). */
    private const val PAUSA_MS = 150_000L

    fun comecou(aj: Ajustes) {
        val agora = System.currentTimeMillis()
        val e = aj.p.edit()
        if (aj.p.getLong("vigia_desde", 0L) == 0L) e.putLong("vigia_desde", agora)
        e.putLong("vigia_inicios", aj.p.getLong("vigia_inicios", 0L) + 1).apply()
    }

    @Synchronized
    fun pulso(aj: Ajustes, cameraRespondeu: Boolean?) {
        val agora = System.currentTimeMillis()
        val ultimo = aj.p.getLong("vigia_ultimo", 0L)
        val e = aj.p.edit()
        if (ultimo > 0L && agora - ultimo > PAUSA_MS) {
            val pausas = (aj.p.getString("vigia_pausas", "").orEmpty().lines().filter { it.contains('|') } + "$ultimo|$agora").takeLast(30)
            e.putString("vigia_pausas", pausas.joinToString("\n"))
        }
        e.putLong("vigia_ultimo", agora)
        e.putLong("vigia_pulsos", aj.p.getLong("vigia_pulsos", 0L) + 1)
        if (cameraRespondeu == false) e.putLong("vigia_cam_falhas", aj.p.getLong("vigia_cam_falhas", 0L) + 1)
        e.apply()
    }

    /** v6: quantas pausas desde [desde] (para o site mostrar "sem pausas"). */
    fun pausasDesde(aj: Ajustes, desde: Long): Int =
        aj.p.getString("vigia_pausas", "").orEmpty().lines().count { l -> (l.substringAfter('|', "").toLongOrNull() ?: 0L) >= desde }

    fun zerar(aj: Ajustes) {
        aj.p.edit().remove("vigia_desde").remove("vigia_ultimo").remove("vigia_pulsos").remove("vigia_pausas")
            .remove("vigia_cam_falhas").remove("vigia_inicios").apply()
        comecou(aj)
    }

    /** O resumo para a tela: desde quando, o último sinal, as pausas e as falhas da câmera. */
    fun resumo(aj: Ajustes): List<String> {
        val desde = aj.p.getLong("vigia_desde", 0L)
        if (desde == 0L) return listOf("Vigia: ainda não começou")
        val h = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))
        val hh = SimpleDateFormat("HH:mm", Locale("pt", "BR"))
        val ultimo = aj.p.getLong("vigia_ultimo", 0L)
        val pulsos = aj.p.getLong("vigia_pulsos", 0L)
        val falhas = aj.p.getLong("vigia_cam_falhas", 0L)
        val pausas = aj.p.getString("vigia_pausas", "").orEmpty().lines().filter { it.contains('|') }.mapNotNull {
            val a = it.substringBefore('|').toLongOrNull()
            val b = it.substringAfter('|').toLongOrNull()
            if (a == null || b == null) null else a to b
        }
        val out = ArrayList<String>()
        val ha = (System.currentTimeMillis() - ultimo) / 60_000L
        out += "Vigia ligado desde ${h.format(Date(desde))} · $pulsos sinais · último " +
            (if (ultimo == 0L) "nenhum" else if (ha < 2) "agora" else "há $ha min")
        out += if (pausas.isEmpty()) "Sem pausas: o Fire Stick ficou acordado o tempo todo"
        else "Pausas (${pausas.size}): " + pausas.takeLast(4).joinToString(", ") { (a, b) -> "${hh.format(Date(a))}–${hh.format(Date(b))}" }
        if (aj.cameraPronta) out += if (falhas == 0L) "A câmera respondeu em todos os sinais" else "A câmera não respondeu $falhas vez(es)"
        return out
    }
}
