package com.wesley.jarvisagente

import android.content.Context

/**
 * Configurações guardadas só no aparelho (armazenamento privado do app).
 * [A6b] As chaves de API ficam cifradas (SecretBox: AES/GCM com chave-mestra no Android Keystore). Quem já tinha a chave
 * salva em texto puro é migrado sozinho na primeira leitura; nada muda para o usuário. Se o arquivo for copiado para
 * outro aparelho (Smart Switch), a chave não abre lá e o app pede para digitar de novo.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("jarvis_agente", Context.MODE_PRIVATE)

    /** Lê um segredo. Decifra uma vez por processo (fica em memória) para não custar tempo a cada chamada da API. */
    private fun secret(name: String): String {
        cache[name]?.let { return it }
        synchronized(cache) {
            cache[name]?.let { return it }
            val enc = sp.getString(name + ENC, null)
            if (enc != null) {
                if (System.currentTimeMillis() < (retryAt[name] ?: 0L)) return ""
                return try {
                    SecretBox.open(enc).also { cache[name] = it; JLog.knownSecret(it) }
                } catch (e: Exception) {
                    // Chave-mestra indisponível (outro aparelho, Keystore zerado) ou falha passageira: não apaga nada,
                    // age como "sem chave" e tenta de novo em 30 s; se o usuário digitar de novo, regrava.
                    retryAt[name] = System.currentTimeMillis() + 30_000
                    JLog.e("PREFS", "Não consegui abrir a chave guardada ($name): ${e.javaClass.simpleName}. Digite-a de novo no app.")
                    ""
                }
            }
            val legacy = sp.getString(name, "") ?: ""
            if (legacy.isNotEmpty()) putSecret(name, legacy)     // migração transparente do texto puro
            else cache[name] = ""
            return legacy
        }
    }

    private fun putSecret(name: String, value: String) {
        val v = value.filterNot { it.isWhitespace() }
        synchronized(cache) {
            val ed = sp.edit()
            if (v.isEmpty()) ed.remove(name).remove(name + ENC)
            else try {
                ed.putString(name + ENC, SecretBox.seal(v)).remove(name)
            } catch (e: Exception) {
                // Keystore indisponível neste aparelho: guarda como antes (armazenamento privado) e avisa no log.
                JLog.e("PREFS", "Keystore indisponível (${e.javaClass.simpleName}); chave guardada sem cifra.")
                ed.putString(name, v).remove(name + ENC)
            }
            ed.apply()
            cache[name] = v
            retryAt.remove(name)
            JLog.knownSecret(v)
        }
    }

    var apiKey: String
        get() = secret("api_key")
        set(v) = putSecret("api_key", v)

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
        get() = secret("gemini_key")
        set(v) = putSecret("gemini_key", v)

    var geminiModel: String
        get() = sp.getString("gemini_model", DEFAULT_GEMINI) ?: DEFAULT_GEMINI
        set(v) = sp.edit().putString("gemini_model", v.trim().ifEmpty { DEFAULT_GEMINI }).apply()

    var openaiKey: String
        get() = secret("openai_key")
        set(v) = putSecret("openai_key", v)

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

    /** Começar a agir enquanto o usuário ainda fala (abre o app citado e já chama o Claude com a frase parada). */
    var earlyStart: Boolean
        get() = sp.getBoolean("early_start", true)
        set(v) = sp.edit().putBoolean("early_start", v).apply()

    // ---------- [A6b] privacidade ----------

    /** Não ler (nem mandar para a nuvem) e não agir em apps de banco, carteira, autenticador e cofre de senhas. */
    var protectApps: Boolean
        get() = sp.getBoolean("protect_apps", true)
        set(v) = sp.edit().putBoolean("protect_apps", v).apply()

    /** Modo Gemini: respostas do Claude que seriam faladas (tiradas da tela) saem pela voz do aparelho e NÃO voltam ao Google. */
    var privateAnswers: Boolean
        get() = sp.getBoolean("private_answers", true)
        set(v) = sp.edit().putBoolean("private_answers", v).apply()

    companion object {
        private const val ENC = "_enc"
        /** Chaves já decifradas neste processo (vale para todas as instâncias de Prefs). */
        private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val retryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

        const val DEFAULT_MODEL = "claude-sonnet-5-5"
        const val DEFAULT_FAST = "claude-haiku-5-5"
        const val DEFAULT_GEMINI = "gemini-3.8-live"
        const val DEFAULT_OPENAI = "gpt-realtime-2.1"
    }
}
