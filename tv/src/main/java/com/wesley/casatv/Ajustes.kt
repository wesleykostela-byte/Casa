package com.wesley.casatv

import android.content.Context

/** v124: o endereço da câmera na rede de casa (o padrão é o da câmera da garagem; dá para trocar na tela). */
class Ajustes(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("casa_tv", Context.MODE_PRIVATE)

    var camera: String
        get() = p.getString(KEY_CAMERA, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_CAMERA
        set(v) {
            p.edit().putString(KEY_CAMERA, v.trim()).apply()
        }

    /** A câmera como (host, porta); um valor estragado volta ao padrão. */
    val alvo: Pair<String, Int>
        get() = Ponte.parseTarget(camera) ?: Ponte.parseTarget(DEFAULT_CAMERA)!!

    companion object {
        const val DEFAULT_CAMERA = "192.168.1.2:554"
        private const val KEY_CAMERA = "camera"
    }
}
