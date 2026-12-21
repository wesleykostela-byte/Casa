package com.wesley.casanatv

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A atualização do app pela própria TV: olha a release "casa-na-tv" do GitHub, baixa o APK novo e abre o instalador do
 * Fire TV (na primeira vez ele pede para liberar a instalação pelo app Casa).
 */
object Atualizador {
    const val TAG_RELEASE = "casa-na-tv"
    const val LINK_APK = "https://github.com/wesleykostela-byte/Casa/releases/download/$TAG_RELEASE/CasaNaTV.apk"
    private const val API = "https://api.github.com/repos/wesleykostela-byte/Casa/releases/tags/$TAG_RELEASE"

    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    /** A versão publicada (o número do nome da release "Casa na TV vN"); null = não deu para saber. */
    fun versaoPublicada(): Int? {
        val req = Request.Builder().url(API).header("Accept", "application/vnd.github+json").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val nome = JSONObject(r.body?.string().orEmpty()).optString("name")
            return Regex("v(\\d+)").find(nome)?.groupValues?.get(1)?.toIntOrNull()
        }
    }

    /** Baixa o APK novo (fora da thread da tela). */
    fun baixar(ctx: Context): File {
        val pasta = File(ctx.cacheDir, "atualizacao").apply { mkdirs() }
        val destino = File(pasta, "CasaNaTV.apk")
        val req = Request.Builder().url(LINK_APK).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("o GitHub respondeu ${r.code}")
            val corpo = r.body ?: throw IOException("download vazio")
            destino.outputStream().use { out -> corpo.byteStream().copyTo(out) }
        }
        if (destino.length() < 1_000_000L) throw IOException("o arquivo baixado veio incompleto")
        return destino
    }

    /** Abre o instalador do Fire TV com o APK baixado. */
    fun instalar(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "com.wesley.casanatv.arquivos", apk)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}
