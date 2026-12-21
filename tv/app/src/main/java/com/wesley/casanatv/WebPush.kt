package com.wesley.casanatv

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * v6: os avisos no celular pelo navegador (Web Push), sem servidor nenhum: o Fire Stick cifra a mensagem (RFC 8291,
 * aes128gcm) e assina o pedido (VAPID, RFC 8292) com uma chave que só ele tem; o Google (ou a Mozilla) só entrega.
 * Sem nada do Android aqui: os testes rodam no computador, e no GitHub a biblioteca de referência em Python decifra o
 * resultado para conferir.
 */
object WebPush {
    /** As chaves do Fire Stick: a pública vai para o site (para o celular se inscrever), a privada nunca sai da TV. */
    class Chaves(val publica: String, val privada: PrivateKey)

    private val aleatorio = SecureRandom()

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun deB64(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s.trim().replace('+', '-').replace('/', '_').trimEnd('='))

    private fun gerador(): KeyPairGenerator =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), aleatorio) }

    @Volatile private var curva: ECParameterSpec? = null

    private fun parametros(): ECParameterSpec =
        curva ?: (gerador().generateKeyPair().public as ECPublicKey).params.also { curva = it }

    /** Um par novo: (pública em base64url, privada PKCS#8 em base64). */
    fun gerarChaves(): Pair<String, String> {
        val kp = gerador().generateKeyPair()
        return b64(ponto(kp.public as ECPublicKey)) to Base64.getEncoder().encodeToString(kp.private.encoded)
    }

    fun carregar(publica: String, privadaPkcs8: String): Chaves {
        val k = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(privadaPkcs8)))
        return Chaves(publica, k)
    }

    /** A chave pública como o navegador entende: o ponto "não comprimido" (65 bytes: 04 || X || Y). */
    fun ponto(k: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        fixo(k.w.affineX, out, 1)
        fixo(k.w.affineY, out, 33)
        return out
    }

    /** Escreve [v] com 32 bytes exatos (completa com zeros à esquerda; tira o zero de sinal do Java). */
    private fun fixo(v: BigInteger, out: ByteArray, pos: Int) {
        val b = v.toByteArray()
        val s = if (b.size > 32) b.copyOfRange(b.size - 32, b.size) else b
        System.arraycopy(s, 0, out, pos + 32 - s.size, s.size)
    }

    fun chavePublica(ponto: ByteArray): PublicKey {
        require(ponto.size == 65 && ponto[0].toInt() == 4) { "a chave do navegador não é um ponto P-256" }
        val x = BigInteger(1, ponto.copyOfRange(1, 33))
        val y = BigInteger(1, ponto.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), parametros()))
    }

    private fun hmac(chave: ByteArray, vararg partes: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(chave, "HmacSHA256"))
        for (p in partes) m.update(p)
        return m.doFinal()
    }

    /**
     * A mensagem cifrada para uma inscrição (RFC 8291 com o formato aes128gcm da RFC 8188, um registro só).
     * [p256dh] e [auth] vêm da inscrição do navegador (base64url). [sal] e [efemera] só mudam nos testes.
     */
    fun cifrar(
        texto: ByteArray,
        p256dh: String,
        auth: String,
        sal: ByteArray = ByteArray(16).also { aleatorio.nextBytes(it) },
        efemera: KeyPair = gerador().generateKeyPair(),
    ): ByteArray {
        val uaPublica = deB64(p256dh)
        val segredo = deB64(auth)
        val asPublica = ponto(efemera.public as ECPublicKey)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(efemera.private)
        ka.doPhase(chavePublica(uaPublica), true)
        val ecdh = ka.generateSecret()

        val prkChave = hmac(segredo, ecdh)
        val info = "WebPush: info".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) + uaPublica + asPublica
        val ikm = hmac(prkChave, info, byteArrayOf(1))
        val prk = hmac(sal, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm".toByteArray(Charsets.US_ASCII), byteArrayOf(0, 1)).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce".toByteArray(Charsets.US_ASCII), byteArrayOf(0, 1)).copyOf(12)

        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        // o 0x02 marca o último (e único) registro
        val cifrado = c.doFinal(texto + byteArrayOf(2))

        val out = ByteArrayOutputStream(86 + cifrado.size)
        out.write(sal)
        out.write(byteArrayOf(0, 0, 0x10, 0)) // tamanho do registro: 4096
        out.write(asPublica.size)
        out.write(asPublica)
        out.write(cifrado)
        return out.toByteArray()
    }

    /** O "público" do token VAPID: o começo do endereço da inscrição (https://fcm.googleapis.com). */
    fun origem(endpoint: String): String {
        val u = URI(endpoint)
        val porta = if (u.port == -1 || u.port == 443) "" else ":${u.port}"
        return "${u.scheme}://${u.host}$porta"
    }

    /** O token VAPID (JWT ES256) que vai no cabeçalho Authorization. [expira] em segundos desde 1970. */
    fun jwt(publico: String, assunto: String, expira: Long, chaves: Chaves): String {
        val cab = b64("""{"typ":"JWT","alg":"ES256"}""".toByteArray())
        val corpo = b64("""{"aud":"${json(publico)}","exp":$expira,"sub":"${json(assunto)}"}""".toByteArray())
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(chaves.privada)
        s.update("$cab.$corpo".toByteArray(Charsets.US_ASCII))
        return "$cab.$corpo." + b64(derParaBruta(s.sign()))
    }

    fun autorizacao(jwt: String, chaves: Chaves): String = "vapid t=$jwt, k=${chaves.publica}"

    private fun json(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    /** A assinatura ECDSA do Java (DER) no formato do JWT: R e S com 32 bytes cada. */
    fun derParaBruta(der: ByteArray): ByteArray {
        var i = 0
        require(der[i++].toInt() == 0x30) { "assinatura inesperada" }
        val tam = der[i++].toInt() and 0xFF
        if (tam and 0x80 != 0) i += tam and 0x7F
        require(der[i++].toInt() == 0x02) { "assinatura inesperada" }
        val lr = der[i++].toInt() and 0xFF
        val r = der.copyOfRange(i, i + lr)
        i += lr
        require(der[i++].toInt() == 0x02) { "assinatura inesperada" }
        val ls = der[i++].toInt() and 0xFF
        val s = der.copyOfRange(i, i + ls)
        val out = ByteArray(64)
        fixo(BigInteger(1, r), out, 0)
        fixo(BigInteger(1, s), out, 32)
        return out
    }
}
