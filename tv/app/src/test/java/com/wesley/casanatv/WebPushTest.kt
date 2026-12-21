package com.wesley.casanatv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * v6: o aviso cifrado faz a volta completa (o "navegador" daqui decifra) e o vetor vai para um arquivo que, no GitHub, a
 * biblioteca de referência em Python (http_ece) decifra e confere a assinatura VAPID (tv/conferir_webpush.py).
 */
class WebPushTest {
    private fun hmac(k: ByteArray, vararg p: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(k, "HmacSHA256"))
        p.forEach { m.update(it) }
        return m.doFinal()
    }

    /** O lado do navegador (RFC 8291), escrito de novo aqui para a volta completa. */
    private fun decifrar(corpo: ByteArray, uaPrivada: java.security.PrivateKey, uaPublica: ByteArray, auth: ByteArray): ByteArray {
        val sal = corpo.copyOfRange(0, 16)
        val rs = ((corpo[16].toInt() and 0xFF) shl 24) or ((corpo[17].toInt() and 0xFF) shl 16) or
            ((corpo[18].toInt() and 0xFF) shl 8) or (corpo[19].toInt() and 0xFF)
        assertEquals(4096, rs)
        val idTam = corpo[20].toInt() and 0xFF
        assertEquals(65, idTam)
        val asPublica = corpo.copyOfRange(21, 21 + idTam)
        val cifrado = corpo.copyOfRange(21 + idTam, corpo.size)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(uaPrivada)
        ka.doPhase(WebPush.chavePublica(asPublica), true)
        val ecdh = ka.generateSecret()
        val prkChave = hmac(auth, ecdh)
        val ikm = hmac(prkChave, "WebPush: info".toByteArray() + byteArrayOf(0) + uaPublica + asPublica, byteArrayOf(1))
        val prk = hmac(sal, ikm)
        val cek = hmac(prk, "Content-Encoding: aes128gcm".toByteArray(), byteArrayOf(0, 1)).copyOf(16)
        val nonce = hmac(prk, "Content-Encoding: nonce".toByteArray(), byteArrayOf(0, 1)).copyOf(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(cek, "AES"), GCMParameterSpec(128, nonce))
        val claro = c.doFinal(cifrado)
        var fim = claro.size - 1
        while (fim >= 0 && claro[fim].toInt() == 0) fim--
        assertEquals(2, claro[fim].toInt())
        return claro.copyOf(fim)
    }

    @Test
    fun voltaCompletaEVetorParaOPython() {
        val (pub, priv) = WebPush.gerarChaves()
        val chaves = WebPush.carregar(pub, priv)
        assertEquals(65, WebPush.deB64(pub).size)

        // o "navegador"
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"))
        val ua = g.generateKeyPair()
        val uaPublica = WebPush.ponto(ua.public as ECPublicKey)
        val auth = ByteArray(16) { (it * 7 + 3).toByte() }

        val texto = """{"titulo":"Entregador com pacote","texto":"Hoje 14:12 · Garagem","id":"1766329920000"}"""
        val corpo = WebPush.cifrar(texto.toByteArray(), WebPush.b64(uaPublica), WebPush.b64(auth))
        assertEquals(texto, String(decifrar(corpo, ua.private, uaPublica, auth)))
        assertTrue(corpo.size < 4096)

        val endpoint = "https://fcm.googleapis.com/fcm/send/abc123:XYZ"
        val publico = WebPush.origem(endpoint)
        assertEquals("https://fcm.googleapis.com", publico)
        val jwt = WebPush.jwt(publico, "https://wesleykostela-byte.github.io/casa/", 1_900_000_000L, chaves)
        val partes = jwt.split('.')
        assertEquals(3, partes.size)
        assertEquals(64, WebPush.deB64(partes[2]).size)
        assertTrue(String(WebPush.deB64(partes[1])).contains("\"aud\":\"https://fcm.googleapis.com\""))
        assertEquals("vapid t=$jwt, k=$pub", WebPush.autorizacao(jwt, chaves))

        // as chaves guardadas voltam iguais
        val denovo = WebPush.carregar(pub, priv)
        assertArrayEquals(chaves.privada.encoded, denovo.privada.encoded)
        assertTrue(KeyFactory.getInstance("EC") != null)

        val uaD = (ua.private as ECPrivateKey).s.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        val arquivo = File(System.getProperty("webpush.vetor") ?: "build/webpush-vetor.json")
        arquivo.parentFile?.mkdirs()
        arquivo.writeText(
            """{"texto":${"\"" + texto.replace("\\", "\\\\").replace("\"", "\\\"") + "\""},""" +
                """"corpo":"${WebPush.b64(corpo)}","ua_privada":"${WebPush.b64(uaD)}","ua_publica":"${WebPush.b64(uaPublica)}",""" +
                """"auth":"${WebPush.b64(auth)}","jwt":"$jwt","vapid_publica":"$pub","aud":"$publico"}""",
        )
    }

    @Test
    fun assinaturaDerViraBruta() {
        // r com zero de sinal (33 bytes) e s curto (31 bytes)
        val r = ByteArray(33).also { it[0] = 0; it[1] = 0x80.toByte(); it[32] = 1 }
        val s = ByteArray(31) { 5 }
        val der = byteArrayOf(0x30, (2 + r.size + 2 + s.size).toByte(), 0x02, r.size.toByte()) + r + byteArrayOf(0x02, s.size.toByte()) + s
        val bruta = WebPush.derParaBruta(der)
        assertEquals(64, bruta.size)
        assertEquals(0x80.toByte(), bruta[0])
        assertEquals(1.toByte(), bruta[31])
        assertEquals(0.toByte(), bruta[32])
        assertEquals(5.toByte(), bruta[33])
        assertEquals(5.toByte(), bruta[63])
    }

    @Test
    fun base64AceitaOsDoisAlfabetos() {
        val b = byteArrayOf(-5, -17, 63, 0, 1)
        assertArrayEquals(b, WebPush.deB64(WebPush.b64(b)))
        assertArrayEquals(b, WebPush.deB64(Base64.getEncoder().encodeToString(b)))
    }
}
