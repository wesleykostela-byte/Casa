package com.wesley.carhome

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Manda o registro e o diagnóstico pelo WhatsApp da central direto para o número escolhido em
 * Configurações ("Registro e diagnóstico"), sem a tela de compartilhar: abre a conversa já com o
 * arquivo (ou o texto) e o serviço de acessibilidade aperta Enviar, como no recado ao Jarvis do
 * trabalho. Sem número configurado, quem chama usa o compartilhar de sempre.
 * Bloqueia até ~25 s: chame fora da thread da tela. O número não vai para o registro.
 */
object LogShare {

    /** Há um número para receber o registro? */
    fun configured(ctx: Context): Boolean = Config(ctx.applicationContext).logNumber.length >= 10

    private fun who(cfg: Config) = cfg.logName.ifBlank { "o seu WhatsApp" }

    private fun order(cfg: Config): List<String> = when (cfg.whatsappApp) {
        "business" -> listOf(WhatsAppSender.BUSINESS)
        "normal" -> listOf("com.whatsapp")
        else -> (listOf(cfg.whatsappSeen).filter { it in WhatsAppSender.WHATSAPP_PACKAGES } +
            listOf(WhatsAppSender.BUSINESS, "com.whatsapp")).distinct()
    }

    /** Manda um arquivo (o registro, o relatório do diagnóstico). */
    fun sendFile(ctx: Context, file: File, caption: String): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val number = cfg.logNumber
        if (number.length < 10) return "Coloque o seu número em Configurações > Registro e diagnóstico."
        val uri = try {
            FileProvider.getUriForFile(app, "com.wesley.carhome.files", file)
        } catch (e: Exception) {
            return "Não consegui preparar o arquivo: ${e.message}"
        }
        return open(app, cfg) { pkg ->
            Intent(Intent.ACTION_SEND)
                .setPackage(pkg)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_TEXT, caption)
                // o WhatsApp aceita o destino já escolhido assim (pula a lista de contatos)
                .putExtra("jid", "$number@s.whatsapp.net")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Manda um texto (o resumo do diagnóstico). */
    fun sendText(ctx: Context, text: String): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val number = cfg.logNumber
        if (number.length < 10) return "Coloque o seu número em Configurações > Registro e diagnóstico."
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(text.take(60_000)))
        return open(app, cfg) { pkg -> Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    }

    private fun open(app: Context, cfg: Config, intentFor: (String) -> Intent): String {
        val auto = WhatsAppSender.isEnabled(app) && WhatsAppSender.ensureRunning(app)
        WhatsAppSender.returnToApp = true
        val to = who(cfg)
        for (pkg in order(cfg)) {
            try {
                if (auto) WhatsAppSender.arm(60_000)
                app.startActivity(intentFor(pkg))
                Registro.i("whatsapp", "registro aberto no ${WhatsAppSender.label(pkg)} para $to")
                if (!auto) return "Abri o WhatsApp com o registro para $to. O envio automático está parado agora: toque em enviar."
                return if (WhatsAppSender.awaitSent(25_000)) {
                    "Registro enviado para $to pelo WhatsApp."
                } else {
                    "O WhatsApp está demorando. O registro já está lá e eu aperto enviar assim que o botão aparecer."
                }
            } catch (e: ActivityNotFoundException) {
                // não está instalado: tenta o outro
            } catch (e: Exception) {
                return "Não consegui abrir o WhatsApp: ${e.message}"
            }
        }
        return "O WhatsApp não está instalado na multimídia."
    }
}
