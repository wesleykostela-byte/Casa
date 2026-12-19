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

    /** Modelo rápido da triagem (vazio = desligado). */
    var fastModel: String
        get() = sp.getString("fast_model", DEFAULT_FAST) ?: DEFAULT_FAST
        set(v) = sp.edit().putString("fast_model", v.trim()).apply()

    /** classico | gemini | openai */
    var voiceMode: String
        get() = sp.getString("voice_mode", "classico") ?: "classico"
        set(v) = sp.edit().putString("voice_mode", v).apply()

    var geminiKey: String
        get() = sp.getString("gemini_key", "") ?: ""
        set(v) = sp.edit().putString("gemini_key", v.filterNot { it.isWhitespace() }).apply()

    var geminiModel: String
        get() = sp.getString("gemini_model", DEFAULT_GEMINI) ?: DEFAULT_GEMINI
        set(v) = sp.edit().putString("gemini_model", v.trim().ifEmpty { DEFAULT_GEMINI }).apply()

    var openaiKey: String
        get() = sp.getString("openai_key", "") ?: ""
        set(v) = sp.edit().putString("openai_key", v.filterNot { it.isWhitespace() }).apply()

    var openaiModel: String
        get() = sp.getString("openai_model", DEFAULT_OPENAI) ?: DEFAULT_OPENAI
        set(v) = sp.edit().putString("openai_model", v.trim().ifEmpty { DEFAULT_OPENAI }).apply()

    /** Esforço do modelo (output_config.effort): low = mais rápido; medium/high = pensa mais. Vazio = padrão do modelo. */
    var effort: String
        get() = sp.getString("effort", "low") ?: "low"
        set(v) = sp.edit().putString("effort", v.trim().lowercase()).apply()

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

    /** Atalhos do usuário: frase-gatilho (normalizada) → comando(s). Guardado como JSON. */
    var macros: Map<String, String>
        get() = try {
            val o = org.json.JSONObject(sp.getString("macros", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (_: Exception) { emptyMap() }
        set(v) = sp.edit().putString("macros", org.json.JSONObject(v).toString()).apply()

    /** Apelidos: apelido normalizado → "contato|Nome" ou "app|Nome do app". */
    var aliases: Map<String, String>
        get() = try {
            val o = org.json.JSONObject(sp.getString("aliases", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (_: Exception) { emptyMap() }
        set(v) = sp.edit().putString("aliases", org.json.JSONObject(v).toString()).apply()

    /** Palavra "Jarvis" antes do comando: nunca | auto (só com música tocando) | sempre. */
    var wakeMode: String
        get() = sp.getString("wake_mode", "nunca") ?: "nunca"
        set(v) = sp.edit().putString("wake_mode", v).apply()

    /** Sons curtos de confirmação (feito / esperando confirmação). */
    var sounds: Boolean
        get() = sp.getBoolean("sounds", false)
        set(v) = sp.edit().putBoolean("sounds", v).apply()

    companion object {
        const val DEFAULT_MODEL = "claude-sonnet-5-5"
        const val DEFAULT_FAST = "claude-haiku-5-5"
        const val DEFAULT_GEMINI = "gemini-3.8-live"
        const val DEFAULT_OPENAI = "gpt-realtime-2.1"
    }
}
