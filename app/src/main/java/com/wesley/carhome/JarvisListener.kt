package com.wesley.carhome

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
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

    /** Última mensagem do Jarvis do trabalho, para a faixa da tela principal (fica só no aparelho). */
    class WorkMessage(val text: String, val at: Long)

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

    override fun onListenerConnected() {
        super.onListenerConnected()
        // depois de reiniciar o carro ou o app: pega o "Responder" da conversa do Jarvis que já está na tela
        try {
            val cfg = Config(this)
            for (sbn in activeNotifications.orEmpty()) {
                if (sbn.packageName in WhatsAppSender.WHATSAPP_PACKAGES && isJarvisChat(sbn, cfg)) captureReply(sbn)
            }
        } catch (e: Exception) { }
    }

    /** A notificação é da conversa com o Jarvis do trabalho (pelo número ou pelo nome exato do contato)? */
    private fun isJarvisChat(sbn: StatusBarNotification, cfg: Config): Boolean {
        val n = sbn.notification ?: return false
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        return matchesJarvis(title, listOf(sbn.tag, sbn.key, n.shortcutId), cfg.jarvisName, cfg.jarvisNumber)
    }

    /** Guarda o botão "Responder" da conversa do Jarvis, para mandar recados sem abrir o WhatsApp. */
    private fun captureReply(sbn: StatusBarNotification) {
        val action = sbn.notification?.actions?.firstOrNull { a -> a.remoteInputs?.isNotEmpty() == true } ?: return
        val first = replyAction == null
        replyAction = action
        replyPackage = sbn.packageName
        if (first) Registro.i("whatsapp", "achei o Responder da conversa do Jarvis na notificação (${WhatsAppSender.label(sbn.packageName)})")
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

        // Casa pelo número (o WhatsApp põe o número na etiqueta da notificação) OU pelo nome exato do contato. v85: antes
        // valia qualquer conversa com "Jarvis" no nome (um grupo "Jarvis ..." era lido em voz alta e o Responder dele
        // passava a receber os recados). O nome de outras conversas também não fica mais guardado.
        // v106 (auditoria SEG-07): conversa de grupo nunca é o Jarvis do trabalho (um grupo com o mesmo nome dele, criado por
        // qualquer pessoa, passava a receber os recados e era lido em voz alta)
        val group = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) || extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) != null
        if (!matchesJarvis(title, listOf(sbn.tag, sbn.key, n.shortcutId), name, cfg.jarvisNumber, group)) {
            // v85: uma conversa com o nome do Jarvis no título, mas sem o número dele: fica anotado (sem o título), para
            // dar para ver se as respostas do Jarvis do trabalho pararam de ser lidas por causa disso
            if (title.contains(name, ignoreCase = true)) {
                // v120 (registro de 17/12, 17:05: a resposta do Jarvis não foi lida): diz que tipo de identificação a
                // notificação trouxe (sem os números), para saber se o WhatsApp deixou de mandar o telefone
                val kind = idKind(listOf(sbn.tag, sbn.key, n.shortcutId))
                cfg.lastJarvisEvent = stamp() + " conversa com \"$name\" no nome, mas sem o número do Jarvis ($kind): ignorada"
                Registro.w("whatsapp", "notificação de uma conversa com \"$name\" no nome, mas sem o número do Jarvis do trabalho ($kind): ignorada (se for ele, confira o número em Configurações)")
            } else {
                cfg.lastJarvisEvent = stamp() + " notificação de outra conversa ignorada (não é o contato do Jarvis)"
            }
            return
        }
        captureReply(sbn)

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
        // o recado que o próprio carro acabou de mandar pela notificação aparece na conversa: não é resposta
        if (message.trim() == lastSentText.trim() && System.currentTimeMillis() - lastSentAt < 5 * 60_000L) return

        val key = "$time|$message"
        if (key == lastKey) return
        lastKey = key
        saveLast(this, message, if (time > 0) time else System.currentTimeMillis())

        val spoken = if (message.length > MAX_SPOKEN)
            message.take(MAX_SPOKEN) + ". A mensagem é longa; o restante está no WhatsApp."
        else message
        val line = SPOKEN_PREFIX + spoken

        // Com a janelinha de voz numa conversa, quem fala é ela (o microfone não pega a própria voz);
        // com a tela principal aberta, é a tela; senão, fala o próprio serviço.
        if (OverlayService.deliverExternal(line)) {
            cfg.lastJarvisEvent = stamp() + " resposta do Jarvis do trabalho entregue à janelinha de voz"
            Registro.i("whatsapp", "resposta do Jarvis do trabalho (${spoken.length} letras) entregue à janelinha de voz")
            return
        }
        val screen = onReply
        if (screen != null) {
            cfg.lastJarvisEvent = stamp() + " resposta do Jarvis do trabalho entregue à tela do app para falar"
            Registro.i("whatsapp", "resposta do Jarvis do trabalho (${spoken.length} letras) entregue à tela do app")
            main.post { screen.invoke(message, line) }
        } else {
            val v = voice()
            cfg.lastJarvisEvent = stamp() + " resposta do Jarvis do trabalho falada pelo serviço (${v.info})"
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

        /** "Jarvis (3 mensagens)": o WhatsApp põe a contagem depois do nome quando há várias. */
        private val COUNT_SUFFIX = Regex("\\s*\\(\\d+[^)]*\\)\\s*$")

        /**
         * A notificação é da conversa do Jarvis do trabalho (v85)? Pelo número ([number], os últimos 8 dígitos nas
         * etiquetas [ids] ou no título); só sem o número preenchido, pelo título igual ao nome configurado ([name]), sem a
         * contagem de mensagens.
         * "Jarvis Equipe" ou um grupo "Jarvis: Fulano" não são mais o Jarvis.
         */
        /**
         * v120: que identificação a notificação trouxe, sem os números: o telefone de outra conversa, só um identificador
         * sem telefone (o "@lid" novo do WhatsApp) ou nada.
         */
        internal fun idKind(ids: List<String?>): String {
            val all = ids.filterNotNull().joinToString(" ")
            return when {
                Regex("\\d{8,}@s\\.whatsapp\\.net").containsMatchIn(all) -> "com o telefone de outra conversa"
                all.contains("@lid") -> "só com um identificador sem telefone, o @lid do WhatsApp"
                else -> "sem identificação da conversa"
            }
        }

        internal fun matchesJarvis(title: String, ids: List<String?>, name: String, number: String, group: Boolean = false): Boolean {
            if (group) return false
            val digits = number.filter { it.isDigit() }.takeLast(8)
            if (digits.length == 8) {
                val all = (ids + title).joinToString(" ") { it.orEmpty() }.filter { it.isDigit() || it == ' ' }
                // v107 (auditoria SEG-07): com o número preenchido, só vale pelo número. Antes, uma conversa de outro número
                // com o mesmo nome do Jarvis também valia (quem quisesse receber os recados do trabalho só precisava do nome)
                return all.contains(digits)
            }
            val wanted = name.trim()
            if (wanted.isEmpty()) return false
            val shown = title.replace(COUNT_SUFFIX, "").trim()
            return shown.equals(wanted, ignoreCase = true)
        }

        /** A tela principal usa isto para mostrar e falar a resposta: (texto completo, frase a falar). */
        @Volatile var onReply: ((String, String) -> Unit)? = null

        @Volatile private var replyAction: Notification.Action? = null
        @Volatile private var replyPackage = ""
        @Volatile private var lastSentText = ""
        @Volatile private var lastSentAt = 0L

        /**
         * Manda o recado pelo "Responder" da notificação do Jarvis, sem abrir o WhatsApp.
         * Devolve false se não houver uma notificação dessa conversa (aí quem chamou abre o WhatsApp).
         */
        fun replyViaNotification(ctx: Context, text: String, preferredPackages: List<String>): Boolean {
            val action = replyAction ?: return false
            if (replyPackage !in preferredPackages) return false
            val inputs = action.remoteInputs ?: return false
            if (inputs.isEmpty()) return false
            return try {
                val results = Bundle()
                for (ri in inputs) results.putCharSequence(ri.resultKey, text)
                val intent = Intent()
                RemoteInput.addResultsToIntent(inputs, intent, results)
                lastSentText = text
                lastSentAt = System.currentTimeMillis()
                action.actionIntent.send(ctx, 0, intent)
                Registro.i("whatsapp", "recado mandado pelo Responder da notificação (${WhatsAppSender.label(replyPackage)}), sem abrir o WhatsApp")
                true
            } catch (e: PendingIntent.CanceledException) {
                // o WhatsApp invalidou esse botão (conversa lida, app reiniciado): esquece e abre o WhatsApp
                replyAction = null
                Registro.w("whatsapp", "o Responder da notificação expirou; vou abrir o WhatsApp")
                false
            } catch (e: Exception) {
                Registro.e("whatsapp", "falhou responder pela notificação", e)
                false
            }
        }

        fun isEnabled(ctx: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

        private const val PREFS = "jarvis_trabalho"

        fun saveLast(ctx: Context, text: String, at: Long) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("texto", text).putLong("hora", at).apply()
        }

        fun last(ctx: Context): WorkMessage? {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val t = p.getString("texto", null)?.takeIf { it.isNotBlank() } ?: return null
            return WorkMessage(t, p.getLong("hora", 0L))
        }
    }
}
