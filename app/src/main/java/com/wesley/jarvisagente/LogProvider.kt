package com.wesley.jarvisagente

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Entrega o arquivo de log para o app escolhido no "Compartilhar" (WhatsApp, e-mail, Drive...).
 * Não exportado: só quem recebe a permissão temporária do Intent de compartilhar consegue ler.
 * [A6b] Só um endereço (…/jarvis-log.txt), só leitura; o texto já sai limpo pelo JLog.export.
 */
class LogProvider : ContentProvider() {
    private fun file(): File = File(context!!.cacheDir, SHARE_FILE)

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri.lastPathSegment != NAME) throw FileNotFoundException("Arquivo desconhecido")
        if (mode.any { it == 'w' || it == 'a' || it == 't' }) throw SecurityException("Log só pode ser lido")
        val f = file()
        if (!f.exists()) throw FileNotFoundException("Log não disponível")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = if (uri.lastPathSegment == NAME) "text/plain" else null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        if (uri.lastPathSegment != NAME) return null
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any>(NAME, file().length()))
        return c
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        /** Nome que o app de destino vê (o MainActivity monta content://<pacote>.log/jarvis-log.txt). */
        const val NAME = "jarvis-log.txt"
        /** Cópia temporária em cacheDir escrita pelo MainActivity.shareLog e apagada no próximo JLog.init. */
        const val SHARE_FILE = "jarvis-log-envio.txt"
    }
}
