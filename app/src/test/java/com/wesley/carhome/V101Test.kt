package com.wesley.carhome

import android.app.Application
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/** v101: o Jarvis da central mandando o estado do carro para o app do celular (pelo Firebase do Wesley). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [34], application = Application::class)
class V101Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun leitura() = CarState(JSONObject(
        """{"ok":true,"energia":3,"marcha":"D","velocidade":52.4,"bateria":42.6,"tanque":75,"autonomia_eletrica":25,
           "hodometro":41956,"fora":31,"janelas":[30,0,0,0],"portas":[0,0,0,0,0,1],"travas":[1,0,0,0],
           "pneus":[241,241,234,179],"pneus_estado":[0,0,0,2],"ar_ligado":true,"ar_temp":22}""",
    ))

    @Test
    fun oEstadoParaOCelular() {
        val e = Celular.build(app, listOf(leitura()), offAt = null)
        assertEquals(true, e.ligado)
        assertEquals("D", e.marcha)
        assertEquals(52, e.velocidade)
        assertEquals(43, e.bateria)
        assertEquals(75, e.tanque)
        assertEquals(25, e.autonomiaEletrica)
        assertEquals(41956, e.hodometro)
        assertEquals(listOf(35, 35, 34, 26), e.pneusPsi)
        assertEquals(listOf(false, false, false, true), e.pneusAlerta)
        assertEquals(listOf(0), e.janelasAbertas)
        assertEquals(listOf(0), e.destravadas)
        assertTrue(e.portaMalasAberto)
        assertEquals(true, e.arLigado)
        // o formato que o celular lê é o mesmo
        val back = EstadoCarro.fromJson(JSONObject(e.toJson().toString()))
        assertEquals(e.pneusPsi, back.pneusPsi)
        assertEquals(e.travas, back.travas)

        // desligou: vai com a hora
        val off = Celular.build(app, listOf(leitura()), offAt = 1_234L)
        assertEquals(false, off.ligado)
        assertEquals(1_234L, off.desligadoEm)
    }

    @Test
    fun semLoginNaoManda() {
        val cfg = Config(app)
        cfg.fbUrl = "https://jarvis-teste-default-rtdb.firebaseio.com"
        cfg.fbKey = "chave-de-teste"
        assertFalse(Celular.configured(cfg))
        cfg.fbRefresh = "r"
        cfg.fbUid = "u"
        assertTrue(Celular.configured(cfg))
        Celular.disconnect(app)
        assertFalse(Celular.configured(cfg))
    }

    @Test
    fun osSegredosDoFirebaseNaoVaoParaORegistro() {
        val t = Registro.redact(
            "PUT https://x.firebaseio.com/carros/u/estado.json?auth=eyJhbGciOiJSUzI1NiIsImtpZCI6 " +
                "refreshToken: AMf-vBx1234567890abc chave AIzaSyD1234567890abcdefghijklmnop",
        )
        assertFalse(t, t.contains("eyJhbGci"))
        assertFalse(t, t.contains("AMf-vBx1234567890abc"))
        assertFalse(t, t.contains("AIzaSyD1234567890"))
    }

    @Test
    fun osErrosDoFirebaseEmPortugues() {
        assertEquals("e-mail ou senha errados", Firebase.motivo(400, """{"error":{"message":"INVALID_LOGIN_CREDENTIALS"}}"""))
        assertEquals("a chave de API está errada", Firebase.motivo(400, """{"error":{"message":"API key not valid. Please pass a valid API key."}}"""))
        assertEquals("o banco recusou: confira as regras do banco", Firebase.motivo(401, """{"error":"Permission denied"}"""))
        assertTrue(Firebase.urlOk("jarvis-carro-default-rtdb.firebaseio.com/"))
        assertTrue(Firebase.urlOk("https://jarvis-carro-default-rtdb.us-central1.firebasedatabase.app"))
        assertFalse(Firebase.urlOk("https://exemplo.com"))
        assertEquals("https://x-default-rtdb.firebaseio.com", Firebase.normalizeUrl(" x-default-rtdb.firebaseio.com/ "))
    }
}
