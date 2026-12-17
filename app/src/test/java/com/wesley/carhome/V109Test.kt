package com.wesley.carhome

import android.app.Application
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.pm.PackageInfoCompat
import com.wesley.carhome.fakecar.FakeCar
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.robolectric.annotation.Config as RoboConfig

/** v109 (auditoria): a mudança no portão vai para o celular (SEG-03) e as leituras seguem durante um comando (EST-02). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V109Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val fake = "com.wesley.carhome.fakecar."

    @Before
    fun setUp() {
        FakeCar.reset()
    }

    @Test
    fun mudancaNoPortaoFicaAnotadaEJunta() {
        assertEquals("a casa e o raio", Config.joinWhat(listOf("a casa", "o raio")))
        assertEquals("a casa, o raio e o PIN", Config.joinWhat(listOf("a casa", "o raio", "o PIN")))
        val cfg = Config(app)
        cfg.noteGateAreaChange("a casa", now = 1_000_000L)
        cfg.noteGateAreaChange("o raio", now = 1_030_000L)
        assertEquals("a casa e o raio", cfg.gateAreaChangedText)
        assertEquals(1_030_000L, cfg.gateAreaChangedAt)
        // a mesma mudança de novo, junto: não repete
        cfg.noteGateAreaChange("o raio", now = 1_040_000L)
        assertEquals("a casa e o raio", cfg.gateAreaChangedText)
        // bem depois: só a nova
        cfg.noteGateAreaChange("o PIN", now = 2_000_000L)
        assertEquals("o PIN", cfg.gateAreaChangedText)
    }

    @Test
    fun casaRaioEPinAnotamSoQuandoMudam() {
        val cfg = Config(app)
        cfg.setHome(1.5, 2.5)
        assertEquals("a casa", cfg.gateAreaChangedText)
        val at = cfg.gateAreaChangedAt
        assertTrue(at > 0L)
        // salvar o mesmo raio (o padrão) não conta como mudança
        cfg.homeRadius = cfg.homeRadius
        assertEquals("a casa", cfg.gateAreaChangedText)
        cfg.homeRadius = 300
        assertEquals("a casa e o raio", cfg.gateAreaChangedText)
        cfg.setGatePin("4321")
        assertEquals("a casa, o raio e o PIN", cfg.gateAreaChangedText)
        // vai junto no estado para o celular
        val e = Celular.build(app, emptyList(), offAt = null)
        assertEquals("a casa, o raio e o PIN", e.portaoMudou)
        assertEquals(cfg.gateAreaChangedAt, e.portaoMudouEm)
        // o texto não leva a casa nem o PIN
        assertFalse(e.toJson().toString().contains("4321"))
    }

    /** EST-02: com o ar demorando a confirmar (uns 4 s), o painel continua respondendo na hora. */
    @Test
    fun painelRespondeDuranteUmComandoDemorado() {
        FakeCar.acStuck = true
        val token = Config(app).carToken()
        val version = PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", CarLink.PORT), 8)
        }
        val ht = HandlerThread("carro-teste-109").apply { start() }
        Thread { CarHelper.serve(server, token, version, CarBus(CarContext(app), fake), Handler(ht.looper), exitOnQuit = false) }
            .apply { isDaemon = true; start() }
        fun ask(line: String): String = Socket("127.0.0.1", CarLink.PORT).use { s ->
            s.soTimeout = 15_000
            s.getOutputStream().write("$token $line\n".toByteArray())
            s.getOutputStream().flush()
            BufferedReader(InputStreamReader(s.getInputStream())).readLine()
        }
        try {
            var command: String? = null
            val t = Thread { command = ask("ar liga") }.apply { start() }
            Thread.sleep(400)
            // o comando está esperando o carro confirmar; o painel responde mesmo assim
            val t0 = System.currentTimeMillis()
            val panel = ask("painel")
            val took = System.currentTimeMillis() - t0
            assertTrue(panel, JSONObject(panel).getBoolean("ok"))
            assertTrue("o painel levou $took ms", took < 1_500L)
            t.join(15_000)
            // o comando terminou e respondeu (o ar não confirmou)
            assertFalse(command.orEmpty(), JSONObject(command!!).getBoolean("ok"))
        } finally {
            server.close()
            ht.quitSafely()
        }
    }

    /** EST-02: o comando roda fora da linha do carro, mas cada chamada ao carro passa por ela. */
    @Test
    fun comandoForaDaLinhaDoCarro() {
        val ht = HandlerThread("carro-teste-109b").apply { start() }
        try {
            val bus = CarBus(CarContext(app), fake)
            bus.carThread = Handler(ht.looper)
            val r = bus.handle(listOf("janelas", "0", "abrir"))
            assertTrue(r.toString(), r.getBoolean("ok"))
            assertEquals(100, FakeCar.windows[0])
        } finally {
            ht.quitSafely()
        }
    }
}
