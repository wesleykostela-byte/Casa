package com.wesley.carhome

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

/**
 * Lê as notificações do WhatsApp e, quando a mensagem vem do contato do Jarvis,
 * fala o texto em voz alta. O texto NÃO é enviado ao Claude nem a nenhum servidor:
 * ele sai da notificação direto para a voz do carro.
 * Notificações de outros contatos e de outros apps são ignoradas.
 */
class JarvisListener : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var waiting: String? = null
    private var lastKey = ""
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val r = tts?.setLanguage(Locale("pt", "BR"))
            ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            waiting?.let { speak(it) }
            waiting = null
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName !in WhatsAppSender.WHATSAPP_PACKAGES) return
        val cfg = Config(this)
        if (!cfg.readJarvis) return
        val name = cfg.jarvisName
        if (name.isBlank()) return

        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        if (!title.contains(name, ignoreCase = true)) return

        var text: String? = null
        var time = sbn.postTime
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null && messages.isNotEmpty()) {
            val last = messages.last() as? Bundle
            text = last?.getCharSequence("text")?.toString()
            time = last?.getLong("time") ?: time
        }
        if (text.isNullOrBlank()) text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val message: String = text?.takeIf { it.isNotBlank() } ?: return

        val key = "$time|$message"
        if (key == lastKey) return
        lastKey = key

        main.post { onReply?.invoke(message) }

        val spoken = if (message.length > MAX_SPOKEN)
            message.take(MAX_SPOKEN) + ". A mensagem é longa; o restante está no WhatsApp."
        else message
        val line = "Jarvis: $spoken"
        if (ttsReady) speak(line) else waiting = line
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "jarvis")
    }

    companion object {
        private const val MAX_SPOKEN = 900

        /** A tela principal usa isto para mostrar a resposta e parar de ouvir enquanto o carro fala. */
        @Volatile var onReply: ((String) -> Unit)? = null

        fun isEnabled(ctx: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    }
}
