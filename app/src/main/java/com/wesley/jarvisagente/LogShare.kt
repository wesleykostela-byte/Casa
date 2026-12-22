package com.wesley.jarvisagente

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Manda o log para outro app: pelo botão do app ou por voz ("compartilha o log", "manda o log pro Claude", "copia o log").
 * Só abre a tela de compartilhar: quem envia é sempre o usuário, no app que ele escolheu.
 */
object LogShare {

    /** [pkg] = direto para esse app (null, ou se ele não recebe arquivo: o Android pergunta para onde). false = nem isso abriu. */
    fun send(ctx: Context, pkg: String? = null): Boolean {
        val i = try {
            java.io.File(ctx.cacheDir, LogProvider.SHARE_FILE).writeText(JLog.export(ctx, 200_000))
            val uri = Uri.parse("content://${ctx.packageName}.log/${LogProvider.NAME}")
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Log Jarvis Agente")
                // Android 18 deixa de conceder o acesso implicitamente: flag + ClipData explícitos.
                clipData = ClipData.newRawUri("Log Jarvis", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            JLog.e("LOG", "Falha ao preparar o arquivo do log", e)
            Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, JLog.export(ctx, 60_000)) }
        }
        if (pkg != null && open(ctx, Intent(i).setPackage(pkg))) return true
        return open(ctx, Intent.createChooser(i, "Enviar log"))
    }

    fun copy(ctx: Context) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Log Jarvis", JLog.export(ctx)))
    }

    private fun open(ctx: Context, i: Intent): Boolean = try {
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    } catch (e: Exception) {
        JLog.i("LOG", "Não abriu para compartilhar${i.`package`?.let { " em $it" } ?: ""}: ${e.javaClass.simpleName}")
        false
    }
}
