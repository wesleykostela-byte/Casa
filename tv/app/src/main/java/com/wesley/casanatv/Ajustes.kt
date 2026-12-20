package com.wesley.casanatv

import android.content.Context
import android.content.SharedPreferences
import com.wesley.nuvem.Firebase

/**
 * A configuração da TV. Fica só no Fire TV (nunca no GitHub nem no registro): é preenchida pelo celular, na página que a
 * tela Configurar abre na rede de casa.
 */
class Ajustes(ctx: Context) {
    val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("tv", Context.MODE_PRIVATE)

    init {
        // v2: a imagem leve (stream 1) passa a ser o padrão: foi a que abriu no VLC; a alta fica no ≡ da tela da câmera
        if (!p.contains("cam_v2")) p.edit().putString("cam_qualidade", "leve").putBoolean("cam_v2", true).apply()
    }

    private fun s(k: String, d: String = ""): String = p.getString(k, d) ?: d
    private fun put(k: String, v: String) {
        p.edit().putString(k, v).apply()
    }

    // ---------- carro (Firebase, o mesmo do Jarvis Celular) ----------
    var fbUrl: String get() = s("fb_url"); set(v) = put("fb_url", v)
    var fbKey: String get() = s("fb_key"); set(v) = put("fb_key", v)
    var fbEmail: String get() = s("fb_email"); set(v) = put("fb_email", v)

    /** Só o refresh token e o usuário ficam guardados; a senha do Firebase nunca. */
    val tokens = object : Firebase.Tokens {
        override var refreshToken: String
            get() = s("fb_refresh")
            set(v) = put("fb_refresh", v)
        override var uid: String
            get() = s("fb_uid")
            set(v) = put("fb_uid", v)
    }

    // ---------- portão (Tuya, o mesmo projeto do carro) ----------
    var tuyaUrl: String get() = s("tuya_url", REGIOES[0].second); set(v) = put("tuya_url", v)
    var tuyaId: String get() = s("tuya_id"); set(v) = put("tuya_id", v)
    var tuyaSecret: String get() = s("tuya_secret"); set(v) = put("tuya_secret", v)
    var portaoId: String get() = s("portao_id"); set(v) = put("portao_id", v)
    var portaoCodigo: String get() = s("portao_codigo", "switch_1"); set(v) = put("portao_codigo", v)
    /** auto, pulso, abre_fecha ou alternar (igual ao carro). */
    var portaoModo: String get() = s("portao_modo", "auto"); set(v) = put("portao_modo", v)
    /**
     * Como ler os fins de curso do módulo da Garen: auto, normal, invertido ou desligado. O auto vale como "invertido",
     * a leitura que o carro tirou do registro deste portão (gate1_fca ligado = fechado; o de aberto nunca avisa).
     */
    var portaoSensor: String get() = s("portao_sensor", "auto"); set(v) = put("portao_sensor", v)

    // ---------- câmera da garagem (iCSee, RTSP na rede de casa) ----------
    var camIp: String get() = s("cam_ip", "192.168.1.2"); set(v) = put("cam_ip", v)
    var camLogin: String get() = s("cam_login"); set(v) = put("cam_login", v)
    var camSenha: String get() = s("cam_senha"); set(v) = put("cam_senha", v)
    /** v3: o motor da câmera: vlc ou exo (o ExoPlayer do Android). */
    var camMotor: String get() = s("cam_motor", "vlc"); set(v) = put("cam_motor", v)
    /** leve (stream 1, o padrão) ou alta (stream 0). */
    var camQualidade: String get() = s("cam_qualidade", "leve"); set(v) = put("cam_qualidade", v)

    /** O endereço que abriu no VLC: rtsp://IP:554/user=LOGIN_password=SENHA&channel=0&stream=N.sdp */
    fun camUrl(): String? {
        if (!cameraPronta) return null
        val stream = if (camQualidade == "leve") 1 else 0
        return "rtsp://$camIp:554/user=${camLogin}_password=$camSenha&channel=0&stream=$stream.sdp"
    }

    val portaoPronto: Boolean get() = tuyaId.isNotBlank() && tuyaSecret.isNotBlank() && portaoId.isNotBlank()
    val cameraPronta: Boolean get() = camIp.isNotBlank() && camLogin.isNotBlank()
    val carroPronto: Boolean get() = fbUrl.isNotBlank() && fbKey.isNotBlank() && tokens.refreshToken.isNotBlank()
    val algoPronto: Boolean get() = portaoPronto || cameraPronta || carroPronto

    /** O que a Tuya guarda entre uma abertura e outra (o token e o jeito de falar com o módulo). */
    val guardaTuya = object : Tuya.Keep {
        override fun get(key: String): String? = p.getString("tuya_keep_$key", null)
        override fun put(key: String, value: String?) {
            if (value == null) p.edit().remove("tuya_keep_$key").apply() else p.edit().putString("tuya_keep_$key", value).apply()
        }
    }

    // ---------- o que o portão fez pela TV (as "últimas ações") ----------
    fun historico(): List<Pair<Long, String>> =
        s("historico").lines().filter { it.contains('|') }.mapNotNull { l ->
            val t = l.substringBefore('|').toLongOrNull() ?: return@mapNotNull null
            t to l.substringAfter('|')
        }

    fun anotar(texto: String) {
        val novas = listOf(System.currentTimeMillis() to texto) + historico()
        put("historico", novas.take(5).joinToString("\n") { "${it.first}|${it.second.replace('\n', ' ')}" })
    }

    companion object {
        val REGIOES = listOf(
            "Américas Oeste (padrão p/ Brasil)" to "https://openapi.tuyaus.com",
            "Américas Leste" to "https://openapi-ueaz.tuyaus.com",
            "Europa Central" to "https://openapi.tuyaeu.com",
            "Europa Oeste" to "https://openapi-weaz.tuyaeu.com",
            "China" to "https://openapi.tuyacn.com",
            "Índia" to "https://openapi.tuyain.com",
        )

        /** Igual ao carro: só um dos data centers da Tuya (a assinatura dos pedidos vai para ele). */
        fun regiao(v: String): String {
            val t = v.trim().trimEnd('/').lowercase()
            REGIOES.firstOrNull { it.second == t }?.let { return it.second }
            return when {
                t.contains("east") || t.contains("leste") || t.contains("ueaz") -> REGIOES[1].second
                t.contains("west") && t.contains("europ") || t.contains("weaz") -> REGIOES[3].second
                t.contains("europ") || t == "eu" -> REGIOES[2].second
                t.contains("china") || t == "cn" -> REGIOES[4].second
                t.contains("india") || t.contains("índia") || t == "in" -> REGIOES[5].second
                else -> REGIOES[0].second
            }
        }
    }
}
