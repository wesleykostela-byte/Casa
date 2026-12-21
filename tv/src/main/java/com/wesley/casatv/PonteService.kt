package com.wesley.casatv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.io.IOException

/**
 * v124: o serviço que mantém a ponte da câmera ligada (com o aviso fixo que o Android pede para isso). Liga quando o app
 * abre, quando o Fire Stick liga e depois de atualizar; se o sistema fechar, ele volta sozinho.
 *
 * Enquanto há vídeo passando, segura o Wi-Fi e o processador acordados (com a TV desligada o Fire Stick fica em espera);
 * sem conexão, solta.
 */
class PonteService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var ponte: Ponte? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        emPrimeiroPlano()
        val app = applicationContext
        ponte = Ponte(
            Ponte.DEFAULT_PORT,
            target = { Ajustes(app).alvo },
            events = { Estado.evento(it) },
            onActive = { n -> main.post { segurar(n) } },
        )
        ligar()
        // v125: o Tailscale de pé: confere já e de minuto em minuto (se o endereço 100.x sumir, pede para conectar)
        main.post(vigiaTailscale)
    }

    /** v125: o Tailscale caiu (o endereço 100.x sumiu do aparelho)? Pede para conectar, no máximo uma vez por minuto. */
    private val vigiaTailscale = object : Runnable {
        override fun run() {
            try {
                Tailscale.garantir(this@PonteService, "o Tailscale não estava conectado")
            } catch (e: Exception) { }
            main.postDelayed(this, VIGIA_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ponte?.running != true) ligar()
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(vigiaTailscale)
        ponte?.stop()
        ponte = null
        Estado.ligada = false
        segurar(0)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ligar() {
        try {
            ponte?.start()
            Estado.ligada = ponte?.running == true
        } catch (e: IOException) {
            Estado.ligada = false
            Estado.evento("não consegui abrir a porta ${Ponte.DEFAULT_PORT}: ${e.message}")
        }
    }

    /** Com vídeo passando, o Wi-Fi e o processador ficam acordados; sem, soltos. */
    private fun segurar(conexoes: Int) {
        Estado.conexoes = conexoes
        if (conexoes > 0) {
            if (wake?.isHeld != true) {
                wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "casatv:ponte")
                    .apply { acquire(SEGURAR_MS) }
            }
            if (wifi?.isHeld != true) {
                @Suppress("DEPRECATION")
                wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "casatv:ponte")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } else {
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            wifi?.let { if (it.isHeld) it.release() }
            wifi = null
        }
    }

    private fun emPrimeiroPlano() {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CANAL, "Ponte da câmera", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val aviso = Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_ponte)
            .setContentTitle("Casa na TV")
            .setContentText("Ponte da câmera ligada")
            .setOngoing(true)
            .setContentIntent(abrir)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(AVISO, aviso, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(AVISO, aviso)
        }
    }

    companion object {
        private const val CANAL = "ponte"
        private const val AVISO = 1
        /** O máximo que o processador fica preso de uma vez (renovado a cada conexão nova). */
        private const val SEGURAR_MS = 4 * 60 * 60 * 1000L
        /** De quanto em quanto tempo o Tailscale é conferido. */
        private const val VIGIA_MS = 60_000L

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, PonteService::class.java))
            } catch (e: Exception) {
                Estado.evento("não consegui ligar a ponte: ${e.message}")
            }
        }
    }
}
