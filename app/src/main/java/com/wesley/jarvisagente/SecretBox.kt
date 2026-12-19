package com.wesley.jarvisagente

import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [A6b] Cofre das chaves de API: AES-256/GCM com a chave-mestra no Android Keystore (hardware do aparelho).
 * A chave-mestra não sai do aparelho: se o arquivo de preferências for copiado (transferência entre aparelhos,
 * Smart Switch, cópia do armazenamento), o valor guardado não abre em outro lugar.
 * Sem AndroidX: só javax.crypto + android.security.keystore. Custo: ~1-3 ms por abertura (o Prefs guarda em memória).
 */
object SecretBox {
    private const val ALIAS = "jarvis_agente_segredos_v1"
    const val PREFIX = "ks1:"

    /** Trocável em teste fora do Android (chave AES comum). */
    @Volatile var keyProvider: () -> SecretKey = { androidKey() }

    private fun androidKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // Sem setUserAuthenticationRequired/setUnlockedDeviceRequired: o agente precisa da chave com a tela bloqueada.
            .build()
        return KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    fun isSealed(stored: String?): Boolean = stored != null && stored.startsWith(PREFIX)

    /** Devolve "ks1:" + base64( tamanhoIV | IV | texto cifrado + etiqueta GCM ). O IV é sorteado a cada gravação. */
    fun seal(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = c.iv
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + ct.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        return PREFIX + Base64.getEncoder().encodeToString(out)
    }

    /** Lança exceção se o valor foi adulterado ou se a chave-mestra não existe mais (aparelho novo, Keystore zerado). */
    fun open(sealed: String): String {
        require(isSealed(sealed)) { "formato desconhecido" }
        val raw = Base64.getDecoder().decode(sealed.substring(PREFIX.length))
        require(raw.isNotEmpty()) { "valor vazio" }
        val ivLen = raw[0].toInt()
        require(ivLen in 12..16 && raw.size > 1 + ivLen + 16) { "valor truncado" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(128, raw, 1, ivLen))
        return String(c.doFinal(raw, 1 + ivLen, raw.size - 1 - ivLen), Charsets.UTF_8)
    }
}
