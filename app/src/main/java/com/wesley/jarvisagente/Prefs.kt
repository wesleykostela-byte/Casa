package com.wesley.jarvisagente

import android.content.Context

/** Configurações guardadas só no aparelho (armazenamento privado do app). */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("jarvis_agente", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.filterNot { it.isWhitespace() }).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.trim().ifEmpty { DEFAULT_MODEL }).apply()

    var speak: Boolean
        get() = sp.getBoolean("speak", true)
        set(v) = sp.edit().putBoolean("speak", v).apply()

    /** Pedir confirmação por voz antes de enviar mensagens, postar, comprar, apagar. */
    var confirmSensitive: Boolean
        get() = sp.getBoolean("confirm_sensitive", true)
        set(v) = sp.edit().putBoolean("confirm_sensitive", v).apply()

    var maxSteps: Int
        get() = sp.getInt("max_steps", 20)
        set(v) = sp.edit().putInt("max_steps", v.coerceIn(3, 50)).apply()

    companion object {
        const val DEFAULT_MODEL = "claude-sonnet-5-5"
    }
}
