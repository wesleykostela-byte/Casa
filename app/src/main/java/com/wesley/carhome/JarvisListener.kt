package com.wesley.carhome

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import java.util.Locale

/**
 * Lê as notificações do WhatsApp e, quando a mensagem vem do contato do Jarvis,
 * fala o texto em voz alta. O texto NÃO é enviado ao Claude nem a nenhum servidor:
 * ele sai da notificação direto para a voz do carro.
 * Notificações de outros contatos e de outros apps são ignoradas.
 */
class JarvisListener : NotificationListenerService() {

    private var voice: Voice? = null
    private var waiting: String? = null
    private var lastKey = ""
    private val main = Handler(Looper.getMainLooper())

    /** A voz só é carregada quando chega a primeira resposta (não pesa na memória ao ligar o carro). */
    private fun voice(): Voice = voice ?: Voice(this, onState = { ready, _ ->
        if (ready) { waiting?.let { speak(it) }; waiting = null }
    }).also { voice = it }

    override fun onDestroy() {
        voice?.shutdown()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName !in WhatsAppSender.WHATSAPP_PACKAGES) return
        val cfg = Config(this)
        // o WhatsApp que manda notificação é o que está com a conta conectada (normal ou Business)
        if (cfg.whatsappSeen != sbn.packageName) {
            cfg.whatsappSeen = sbn.packageName
            Registro.i("whatsapp", "WhatsApp em uso agora: ${WhatsAppSender.label(sbn.packageName)}")
        }
        if (!cfg.readJarvis) return
        val name = cfg.jarvisName
        if (name.isBlank()) return

        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()

        // Casa pelo nome do contato OU pelo número (o WhatsApp põe o número na etiqueta da notificação).
        val digits = cfg.jarvisNumber.takeLast(8)
        val ids = listOf(sbn.tag, sbn.key, n.shortcutId, title).joinToString(" ") { it.orEmpty() }.filter { it.isDigit() || it == ' ' }
        val byName = title.contains(name, ignoreCase = true)
        val byNumber = digits.length == 8 && ids.contains(digits)
        if (!byName && !byNumber) {
            cfg.lastJarvisEvent = stamp() + " notificação de \"" + title.take(30) + "\" ignorada (não é o contato do Jarvis)"
            return
        }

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

        val spoken = if (message.length > MAX_SPOKEN)
            message.take(MAX_SPOKEN) + ". A mensagem é longa; o restante está no WhatsApp."
        else message
        val line = SPOKEN_PREFIX + spoken

        // Com a janelinha de voz numa conversa, quem fala é ela (o microfone não pega a própria voz);
        // com a tela principal aberta, é a tela; senão, fala o próprio serviço.
        if (OverlayService.deliverExternal(line)) {
            cfg.lastJarvisEvent = stamp() + " resposta de \"" + title.take(30) + "\" entregue à janelinha de voz"
            Registro.i("whatsapp", "resposta do Jarvis do trabalho (${spoken.length} letras) entregue à janelinha de voz")
            return
        }
        val screen = onReply
        if (screen != null) {
            cfg.lastJarvisEvent = stamp() + " resposta de \"" + title.take(30) + "\" entregue à tela do app para falar"
            Registro.i("whatsapp", "resposta do Jarvis do trabalho (${spoken.length} letras) entregue à tela do app")
            main.post { screen.invoke(message, line) }
        } else {
            val v = voice()
            cfg.lastJarvisEvent = stamp() + " resposta de \"" + title.take(30) + "\" falada pelo serviço (${v.info})"
            Registro.i("whatsapp", "resposta do Jarvis do trabalho (${spoken.length} letras) falada pelo serviço")
            if (v.ready) speak(line) else waiting = line
        }
    }

    private fun stamp(): String =
        java.text.SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")).format(java.util.Date())

    private fun speak(text: String) {
        voice?.speak(text, "jarvis", flush = false)
    }

    companion object {
        private const val MAX_SPOKEN = 900
        /** O carro também se chama Jarvis: a voz deixa claro de quem é a mensagem. */
        const val SPOKEN_PREFIX = "Mensagem do Jarvis do trabalho: "

        /** A tela principal usa isto para mostrar e falar a resposta: (texto completo, frase a falar). */
        @Volatile var onReply: ((String, String) -> Unit)? = null

        fun isEnabled(ctx: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    }
}
