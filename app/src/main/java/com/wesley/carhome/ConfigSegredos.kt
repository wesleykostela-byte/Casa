package com.wesley.carhome

/*
 * v112 (auditoria COD-12): as chaves, as contas e as senhas do app, num lugar só. As propriedades continuam sendo lidas como sempre (cfg.x), mas ficam
 * separadas do Config.kt por assunto: quem procura o que é segredo acha tudo aqui (nada disto vai para o registro, para o GitHub ou para o texto exportado).
 */

var Config.anthropicKey: String
    get() = s("anthropic_key")
    set(v) = put("anthropic_key", v)

var Config.tuyaClientId: String
    get() = s("tuya_client_id")
    set(v) = put("tuya_client_id", v)

var Config.tuyaSecret: String
    get() = s("tuya_secret")
    set(v) = put("tuya_secret", v)

/** v122: o login e a senha da câmera da garagem (digitados em Configurações; nunca vão para o registro nem para o GitHub). */
var Config.cameraLogin: String
    get() = s("camera_login")
    set(v) = put("camera_login", v.trim())
var Config.cameraPassword: String
    get() = s("camera_senha")
    set(v) = put("camera_senha", v)
/** v95: a chave do TomTom (o trânsito no mapa da aba Estrada). Fica só no aparelho; nunca vai para o registro. */
var Config.tomtomKey: String
    get() = s("tomtom_key")
    set(v) = put("tomtom_key", v)

/**
 * PIN para liberar o portão de longe. Fica guardado só como resumo (hash com sal), nunca o número:
 * nem o registro nem a cópia das configurações mostram o PIN.
 */
fun Config.hasGatePin(): Boolean = s("gate_pin_hash").isNotBlank()

fun Config.setGatePin(pin: String) {
    val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    put("gate_pin_salt", salt)
    put("gate_pin_hash", pinKdf(salt, pin, PIN_ITER))
    gatePinFails = 0
    noteGateAreaChange("o PIN")
}

fun Config.checkGatePin(pin: String): Boolean {
    val salt = s("gate_pin_salt")
    val stored = s("gate_pin_hash")
    if (stored.isBlank()) return false
    val p = pin.trim()
    if (stored.startsWith("pbkdf2:")) {
        val iter = stored.split(':').getOrNull(1)?.toIntOrNull() ?: return false
        return java.security.MessageDigest.isEqual(pinKdf(salt, p, iter).toByteArray(), stored.toByteArray())
    }
    // o formato antigo (até a v117, um SHA-256 só): confere e, se acertou, já guarda no novo
    val ok = pinHash(salt, p) == stored
    if (ok) put("gate_pin_hash", pinKdf(salt, p, PIN_ITER))
    return ok
}

/**
 * v118 (auditoria SEG-03, que ficou pela metade): o PIN guardado com PBKDF2 (120 mil voltas), não com um SHA-256 só. Com o
 * arquivo das configurações na mão, testar todos os PINs de 6 números passa de segundos para horas.
 */
private const val PIN_ITER = 120_000

private fun pinKdf(salt: String, pin: String, iter: Int): String {
    val spec = javax.crypto.spec.PBEKeySpec(pin.toCharArray(), salt.toByteArray(), iter, 256)
    val key = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    return "pbkdf2:$iter:" + key.joinToString("") { "%02x".format(it) }
}

private fun Config.pinHash(salt: String, pin: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest((salt + ":" + pin).toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * Senha do ajudante do carro: gerada no primeiro uso e só vale dentro da central (o ajudante só
 * escuta em 127.0.0.1). Impede que outro app da central mande comandos ao carro por ele.
 */
fun Config.carToken(): String {
    val t = s("car_token")
    if (t.length >= 32) return t
    val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    val fresh = bytes.joinToString("") { "%02x".format(it) }
    put("car_token", fresh)
    return fresh
}

/**
 * O Firebase do Wesley, para o app do celular: o endereço do banco, a chave de API da Web e o e-mail. A senha nunca é
 * guardada: entra uma vez e fica só o refresh token ([fbRefresh]) e o usuário ([fbUid]). Nada disso vai para o registro.
 */
var Config.fbUrl: String
    get() = s("fb_url")
    set(v) = put("fb_url", v)

var Config.fbKey: String
    get() = s("fb_key")
    set(v) = put("fb_key", v)

var Config.fbEmail: String
    get() = s("fb_email")
    set(v) = put("fb_email", v)

var Config.fbRefresh: String
    get() = s("fb_refresh")
    set(v) = putNow("fb_refresh", v)

var Config.fbUid: String
    get() = s("fb_uid")
    set(v) = putNow("fb_uid", v)
