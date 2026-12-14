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
        // v91: sem o texto junto (o nome do arquivo já diz o que é). O Wesley recebe dois arquivos a cada registro, e o
        // app aperta enviar uma vez só (registro de 14/12): o texto junto com o arquivo é o suspeito.
        Registro.i("whatsapp", "arquivo para enviar: ${file.name} ($caption)")
        return open(app, cfg) { pkg ->
            Intent(Intent.ACTION_SEND)
                .setPackage(pkg)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                // o WhatsApp aceita o destino já escolhido assim (pula a lista de contatos)
                .putExtra("jid", "$number@s.whatsapp.net")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Manda um texto (o resumo do diagnóstico, o resumo da semana). [what] = o que é, para as mensagens ("o resumo").
     * [returnToApp] = depois de enviar, volta para a tela do Jarvis (false: só fecha o WhatsApp e volta para onde você
     * estava, por exemplo o Waze; v85, para o resumo da semana não puxar o Jarvis por cima do mapa).
     */
    fun sendText(ctx: Context, text: String, what: String = "o registro", returnToApp: Boolean = true): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val number = cfg.logNumber
        if (number.length < 10) return "Coloque o seu número em Configurações > Registro e diagnóstico."
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(text.take(60_000)))
        return open(app, cfg, what, returnToApp) { pkg -> Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
    }

    /**
     * Até quando o envio anterior ainda pode estar a caminho (um segundo toque não manda outro arquivo). v85: pelo relógio
     * desde que a central ligou (o horário do carro pode pular uma hora).
     */
    @Volatile private var busyUntil = 0L

    /** Um envio ainda está a caminho? (quem chama não deve nem montar outro arquivo: isso apagaria o que está indo) */
    fun busy(): Boolean = android.os.SystemClock.elapsedRealtime() < busyUntil && !WhatsAppSender.armedDone()

    const val BUSY_TEXT = "Ainda estou mandando o anterior: o WhatsApp está abrindo. Não precisa tocar de novo; eu aperto enviar quando o botão aparecer."

    /** v85: o envio não saiu (não abriu o WhatsApp): nada fica armado nem "a caminho". */
    private fun giveUp() {
        busyUntil = 0L
        WhatsAppSender.disarm()
    }

    private fun open(
        app: Context,
        cfg: Config,
        what: String = "o registro",
        returnToApp: Boolean = true,
        intentFor: (String) -> Intent,
    ): String {
        // registro de 11/12: o WhatsApp demorou, o botão foi tocado de novo e saíram dois arquivos (um só depois do outro)
        if (busy()) {
            Registro.i("whatsapp", "pedido de envio repetido enquanto o anterior ainda estava a caminho: ignorado")
            return BUSY_TEXT
        }
        val auto = WhatsAppSender.isEnabled(app) && WhatsAppSender.ensureRunning(app)
        WhatsAppSender.returnToApp = returnToApp
        val to = who(cfg)
        for (pkg in order(cfg)) {
            try {
                // arquivo no WhatsApp Business da central pode levar mais de um minuto para ficar pronto
                busyUntil = android.os.SystemClock.elapsedRealtime() + 120_000L
                if (auto) WhatsAppSender.arm(120_000)
                app.startActivity(intentFor(pkg))
                Registro.i("whatsapp", "${what.substringAfter(' ')} aberto no ${WhatsAppSender.label(pkg)} para $to")
                if (!auto) {
                    busyUntil = 0L
                    return "Abri o WhatsApp com $what para $to. O envio automático está parado agora: toque em enviar."
                }
                return if (WhatsAppSender.awaitSent(25_000)) {
                    busyUntil = 0L
                    "${what.substringAfter(' ').replaceFirstChar { it.uppercase() }} enviado para $to pelo WhatsApp."
                } else if (WhatsAppSender.armedDone()) {
                    // v85: desistiu (a tela saiu do WhatsApp antes de o Enviar aparecer)
                    busyUntil = 0L
                    "Não consegui enviar $what: o WhatsApp saiu da tela antes de o botão de enviar aparecer. Peça de novo."
                } else {
                    "O WhatsApp está demorando. ${what.replaceFirstChar { it.uppercase() }} já está lá e eu aperto enviar assim que o botão aparecer (até 2 minutos). Não precisa tocar de novo."
                }
            } catch (e: ActivityNotFoundException) {
                // não está instalado: tenta o outro
            } catch (e: Exception) {
                giveUp()
                return "Não consegui abrir o WhatsApp: ${e.message}"
            }
        }
        giveUp()
        return "O WhatsApp não está instalado na multimídia."
    }
}
