package com.wesley.carhome

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.widget.TextView
import androidx.core.content.pm.PackageInfoCompat
import com.wesley.carhome.fakecar.FakeCar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import org.robolectric.annotation.Config as RoboConfig

/**
 * v127: o portão obedecendo na hora (o sinal de luz logo ao ligar, sem GPS; a leitura que falha; a voz sem o Claude) e o modo
 * voz dizendo "Ouvindo" só com o microfone aberto. As coordenadas, as chaves e o módulo aqui são de mentira.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V127Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** Um módulo de portão de mentira na Tuya (HTTP na própria máquina): cada MUDANÇA do gate1 é um pulso, como no da Garen. */
    private class Tuya : java.io.Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${server.localPort}"
        @Volatile var gate1 = true
        @Volatile var pulses = 0
        /** Quantas leituras do estado ainda vão falhar. */
        @Volatile var failReads = 0
        /** A Tuya recusa tudo (menos o token) com este código e esta mensagem. */
        @Volatile var refuse: Pair<Int, String>? = null

        init {
            Thread({
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (e: Exception) { break }
                    try { s.use { answer(it) } } catch (e: Exception) { }
                }
            }, "tuya-teste").apply { isDaemon = true }.start()
        }

        private fun ok(result: String) = "{\"success\":true,\"t\":${System.currentTimeMillis()},\"result\":$result}"
        private fun no(code: Int, msg: String) = "{\"success\":false,\"code\":$code,\"msg\":\"$msg\"}"

        private fun answer(s: Socket) {
            s.soTimeout = 5_000
            val inp = s.getInputStream()
            fun line(): String {
                val sb = StringBuilder()
                while (true) {
                    val c = inp.read()
                    if (c < 0 || c == '\n'.code) break
                    if (c != '\r'.code) sb.append(c.toChar())
                }
                return sb.toString()
            }
            val path = line().split(' ').getOrElse(1) { "" }.substringBefore('?')
            var size = 0
            while (true) {
                val h = line()
                if (h.isEmpty()) break
                if (h.startsWith("content-length:", ignoreCase = true)) size = h.substringAfter(':').trim().toInt()
            }
            val body = ByteArray(size).also { b -> var n = 0; while (n < size) { val r = inp.read(b, n, size - n); if (r < 0) break; n += r } }
            val no = refuse
            val text = when {
                path.startsWith("/v1.0/token") -> ok("{\"access_token\":\"token-de-mentira\",\"expire_time\":7200}")
                no != null -> no(no.first, no.second)
                path.endsWith("/functions") -> ok("{\"functions\":[]}")
                path.endsWith("/model") -> ok(JSONObject().put("model", MODEL).toString())
                path.endsWith("/shadow/properties") ->
                    if (failReads > 0) { failReads--; no(500, "system error") }
                    else ok("{\"properties\":[{\"code\":\"gate1\",\"value\":$gate1,\"time\":1},{\"code\":\"gate1_fca\",\"value\":true,\"time\":1},{\"code\":\"gate1_fcf\",\"value\":false,\"time\":1}]}")
                path.endsWith("/issue") -> {
                    val v = JSONObject(JSONObject(String(body)).getString("properties")).getBoolean("gate1")
                    if (v != gate1) { gate1 = v; pulses++ }
                    ok("{}")
                }
                else -> ok("{\"category\":\"ckmkzq\",\"online\":true,\"name\":\"portao de mentira\"}")
            }.toByteArray()
            s.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${text.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(text)
                flush()
            }
        }

        override fun close() = server.close()

        private companion object {
            val MODEL = JSONObject().put(
                "services",
                JSONArray().put(
                    JSONObject().put(
                        "properties",
                        JSONArray().apply {
                            for ((code, access) in listOf("gate1" to "rw", "gate1_fca" to "ro", "gate1_fcf" to "ro")) {
                                put(JSONObject().put("code", code).put("abilityId", 1).put("accessMode", access).put("typeSpec", JSONObject().put("type", "bool")))
                            }
                        },
                    ),
                ),
            ).toString()
        }
    }

    private val lat = 1.5
    private val lon = 2.5

    /** O portão configurado na [t], com a casa salva, e nenhum comando recente (de outro teste). */
    private fun gateReady(t: Tuya): Config {
        val cfg = Config(app)
        cfg.tuyaBaseUrl = t.url
        cfg.tuyaClientId = "id-${t.url.substringAfterLast(':')}"
        cfg.tuyaSecret = "segredo-de-mentira"
        cfg.gateDeviceId = "portao-de-mentira"
        cfg.setHome(lat, lon)
        Brain.reload(app)
        forgetCommand()
        return cfg
    }

    private fun forgetCommand() {
        Brain::class.java.getDeclaredField("lastCommandAt").apply { isAccessible = true }.setLong(null, 0L)
        GateFlash::class.java.getDeclaredField("doneAt").apply { isAccessible = true }.setLong(null, 0L)
    }

    /** O carro de mentira respondendo pela porta do ajudante, como na central. */
    private fun withCar(block: () -> Unit) {
        FakeCar.reset()
        CarLink.forgetReadings()
        val token = Config(app).carToken()
        val version = PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", CarLink.PORT), 8)
        }
        val ht = HandlerThread("carro-teste-127").apply { start() }
        Thread { CarHelper.serve(server, token, version, CarBus(CarContext(app), "com.wesley.carhome.fakecar."), Handler(ht.looper), exitOnQuit = false) }
            .apply { isDaemon = true; start() }
        try {
            block()
        } finally {
            server.close()
            ht.quitSafely()
            CarLink.forgetReadings()
        }
    }

    /**
     * O que a v121 prometeu e não fazia: o carro dormiu em casa (a posição guardada é de 8 horas atrás), acabou de ligar e o GPS
     * ainda não veio: os dois sinais acionam o portão. Já andando, ou com o hodômetro dizendo que o carro saiu dali, não.
     */
    @Test
    fun sinalDeLuzAoLigarSemGps() = Tuya().use { t ->
        withCar {
            val cfg = gateReady(t)
            CarLink.request(app, "ler")
            val odo = CarLink.full!!.odometer!!
            fun saved(km: Int) { cfg.savedFix = CarLocation.formatSaved(CarLocation.Saved(lat, lon, 5f, System.currentTimeMillis() - 8 * 3_600_000L, km)) }

            saved(odo)
            CarLink.forgetReadings()   // o app acabou de abrir: nada lido ainda
            assertTrue(GateFlash.handle(app))
            assertEquals(1, t.pulses)

            // já a 40 km/h na rua, ainda sem GPS: um sinal para outro motorista não mexe no portão
            forgetCommand()
            FakeCar.speed = 40.0
            CarLink.forgetReadings()
            assertFalse(GateFlash.handle(app))
            assertEquals(1, t.pulses)

            // o hodômetro andou 5 km desde a posição guardada: o carro não está em casa
            FakeCar.speed = 0.0
            saved(odo - 5)
            CarLink.forgetReadings()
            assertFalse(GateFlash.handle(app))
            assertEquals(1, t.pulses)

            // parado em casa de novo: o botão da tela também não espera o GPS
            saved(odo)
            assertEquals("Abrindo o portão.", Brain.doGate(close = false, origin = "tela"))
            assertEquals(2, t.pulses)
        }
    }

    /** A idade só não importa para a posição guardada que o hodômetro confirmou. */
    @Test
    fun posicaoGuardadaValePeloHodometro() {
        val night = 8 * 3_600_000L
        assertTrue(GateFlash.near(true, 20f, night, parked = true))
        assertFalse(GateFlash.near(true, 20f, night))
        assertFalse(GateFlash.near(true, 250f, night, parked = true))   // longe continua longe
        assertFalse(GateFlash.near(false, 20f, night, parked = true))
        assertTrue(CarLocation.slow(0.0))
        assertTrue(CarLocation.slow(CarLocation.SLOW_KMH))
        assertFalse(CarLocation.slow(16.0))
        assertFalse(CarLocation.slow(null))
    }

    /**
     * O valor atual do botão diz qual valor é um pulso. Com a leitura falhando, o app mandava "ligado" às cegas: se já estava
     * ligado, o portão não mexia e o Jarvis dizia "Portão acionado". Agora lê de novo e, se não der, diz que não deu.
     * (Um módulo para cada caso: depois de um comando, o app continua lendo o portão e gastaria as falhas do caso seguinte.)
     */
    @Test
    fun leituraFalhandoNaoMandaAsCegas() {
        fun remote(failReads: Int): Pair<String, Int> = Tuya().use { t ->
            val cfg = gateReady(t)
            cfg.gateRemoteUntil = System.currentTimeMillis() + 4 * 60_000L   // liberado de longe: aqui não há GPS
            cfg.gateRemoteLeft = 2
            t.gate1 = true
            t.failReads = failReads
            Brain.doGateRemote() to t.pulses
        }
        assertEquals("Portão acionado." to 1, remote(failReads = 1))
        assertEquals("Não consegui acionar o portão agora." to 0, remote(failReads = 2))
    }

    /** O plano grátis da Tuya vencido é dito pelo nome, e não "sem permissão". */
    @Test
    fun planoDaTuyaVencido() = Tuya().use { t ->
        val msg = "No permissions. Your subscription to cloud development plan has expired."
        assertTrue(Brain.planExpired(TuyaClient.TuyaException(28841002, "Tuya: $msg (código 28841002)")))
        assertFalse(Brain.planExpired(TuyaClient.TuyaException(1106, "Tuya: permission deny (código 1106)")))
        assertFalse(Brain.planExpired(TuyaClient.TuyaException(1010, "Tuya: token is expired (código 1010)")))
        val cfg = gateReady(t)
        cfg.gateRemoteUntil = System.currentTimeMillis() + 4 * 60_000L
        cfg.gateRemoteLeft = 2
        t.refuse = 28841002 to msg
        assertTrue(Brain.doGateRemote().startsWith("O plano grátis da Tuya venceu"))
        assertTrue(Brain.doGate(close = false).startsWith("O plano grátis da Tuya venceu"))
        assertTrue(Brain.gateInfo().note.orEmpty().startsWith("O plano grátis da Tuya venceu"))
        assertEquals(0, t.pulses)
    }

    /** "Abre o portão", a frase inteira, vai direto; o que tem mais coisa, nega ou pergunta segue para o Claude. */
    @Test
    fun ordemDoPortaoSemOClaude() {
        for (f in listOf("abre o portão", "Jarvis, abre o portão por favor", "abra o portão da garagem", "pode abrir o portão", "abre aí o portão pra mim")) {
            assertEquals(f, false, Brain.gateOrder(f))
        }
        for (f in listOf("fecha o portão", "Fechar portão.", "Jarvis, pode fechar o portão agora?", "portão, fecha")) {
            assertEquals(f, true, Brain.gateOrder(f))
        }
        for (
            f in listOf(
                "não abre o portão", "abre o portão não", "o portão fechou?", "abriu o portão", "abre o portão e a janela", "abre e fecha o portão",
                "abre o portão do vizinho", "abre o portão amanhã", "quer que eu abra o portão", "abre a janela", "abre", "portão", "",
                // as palavras do próprio Jarvis, que o microfone pode pegar
                "abrindo o portão", "fechando o portão",
            )
        ) assertNull(f, Brain.gateOrder(f))
    }

    /** Sem crédito ou com o Claude fora do ar (aqui, sem chave nenhuma), a voz ainda abre o portão. */
    @Test
    fun vozAbreOPortaoSemOClaude() = Tuya().use { t ->
        val cfg = gateReady(t)
        cfg.gateRemoteUntil = System.currentTimeMillis() + 4 * 60_000L
        cfg.gateRemoteLeft = 2
        assertNull(Brain.claude)
        val a = Brain.answer("Abre o portão")
        assertEquals("Abrindo o portão.", a.text)
        assertTrue(a.acted)
        assertEquals(1, t.pulses)
        // quem desistiu antes de o comando sair não aciona nada
        assertEquals("Tudo bem, parei.", Brain.answer("Abre o portão", stop = { true }).text)
        assertEquals(1, t.pulses)
    }

    /** O ajudante do carro reaberto recomeça a conta dos sinais: responde na hora, sem esperar os 25 s com o número antigo. */
    @Test
    fun ajudanteReabertoNaoPerdeOsSinais() {
        var got: Pair<Long, Boolean>? = null
        val th = Thread { got = FlashDetector { null }.await(25_000L, 5L) }.apply { isDaemon = true; start() }
        th.join(5_000L)
        assertEquals(0L to true, got)
    }

    /** O pedido ao Claude vai com o esforço baixo, e o que o app resolveu sozinho entra na conversa. */
    @Test
    fun pedidoAoClaude() {
        val c = ClaudeClient("chave", "claude-haiku-5-5")
        val prompt = ClaudeClient.Prompt("regras", "agora")
        assertEquals("low", c.requestBody(prompt, JSONArray(), webSearch = false).getJSONObject("output_config").getString("effort"))
        assertTrue(ClaudeClient.refusedEffort("API 400: This model does not support the effort parameter."))
        assertFalse(ClaudeClient.refusedEffort("API 400: Your credit balance is too low"))
        assertFalse(ClaudeClient.refusedEffort("API 529: Overloaded"))

        c.note("abre o portão", "abrir_portao", "Abrindo o portão.")
        // o próximo pedido leva a nota para o histórico (este desiste antes de sair para a internet)
        assertEquals("Canceled", try { c.chat("agora fecha", JSONArray(), prompt, webSearch = false, stop = { true }) { _, _ -> "" } } catch (e: java.io.IOException) { e.message })
        val m = c.requestBody(prompt, JSONArray(), webSearch = false).getJSONArray("messages")
        assertEquals(2, m.length())
        assertEquals("abre o portão", m.getJSONObject(0).getString("content"))
        assertEquals("assistant", m.getJSONObject(1).getString("role"))
        assertEquals("[ações executadas: abrir_portao: Abrindo o portão.] Abrindo o portão.", m.getJSONObject(1).getString("content"))
    }

    /** O pedido para repetir toca gravado, na hora. */
    @Test
    fun pedidoParaRepetirGravado() {
        for (error in listOf(SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
            val prompt = OverlayService.retryPrompt(error, 0)!!
            for (part in LocalTts.split(prompt)) assertTrue(part, part in LocalTts.FIXED)
        }
        assertTrue(GateFlash.SAY_JUST_DONE in LocalTts.FIXED)
        assertFalse(Config(app).beepOnMic)   // o bipe do microfone vem desligado
        assertTrue(Bipe.micSamples().size < Bipe.samples().size)
    }

    // ---------- o microfone (só no Android da central) ----------

    private fun field(o: Any, name: String): Any? = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)

    private fun recognizerInstalled() {
        val comp = ComponentName("com.reconhecedor.teste", "com.reconhecedor.teste.Servico")
        shadowOf(app.packageManager).addServiceIfNotPresent(comp)
        shadowOf(app.packageManager).addIntentFilterForService(comp, IntentFilter(RecognitionService.SERVICE_INTERFACE))
        assertTrue(SpeechRecognizer.isRecognitionAvailable(app))
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun heard(text: String) = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text)) }

    /** A janelinha só diz "Ouvindo" depois que o microfone abre; não entendeu, pede para repetir e ouve de novo. */
    @Test
    @RoboConfig(sdk = [29])
    fun janelinhaDizOuvindoSoComOMicrofoneAberto() {
        recognizerInstalled()
        ShadowSettings.setCanDrawOverlays(true)
        Config(app).liveMode = false
        val c = Robolectric.buildService(OverlayService::class.java, Intent(app, OverlayService::class.java)).create()
        val s = c.startCommand(0, 1).get()
        fun title() = (field(s, "title") as TextView).text.toString()
        fun body() = (field(s, "body") as TextView).text.toString()
        val mic = field(s, "listener") as RecognitionListener
        try {
            assertEquals("Abrindo o microfone…", title())
            mic.onReadyForSpeech(null)
            assertEquals("Ouvindo", title())

            mic.onError(SpeechRecognizer.ERROR_NO_MATCH)
            assertEquals("Não entendi. Pode repetir?", body())
            pass(1_000L)   // sem a voz neste aparelho, ouve de novo depois de um tempo
            assertEquals("Abrindo o microfone…", title())
            // o aparelho que não avisa que abriu: a primeira medida da voz já diz
            mic.onRmsChanged(3f)
            assertEquals("Ouvindo", title())

            mic.onError(SpeechRecognizer.ERROR_NO_MATCH)
            pass(1_000L)
            assertEquals("Abrindo o microfone…", title())
            // e sem aviso nenhum, depois de 4 s diz assim mesmo
            pass(4_100L)
            assertEquals("Ouvindo", title())
        } finally {
            c.destroy()
        }
    }

    /** A tela principal ouve como a janelinha: o estado do microfone, o que apareceu no meio e o pedido para repetir. */
    @Test
    @RoboConfig(sdk = [29], qualifiers = "w1280dp-h604dp-land-mdpi")
    fun telaPrincipalOuveComoAJanelinha() {
        recognizerInstalled()
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = c.get()
        val listen = MainActivity::class.java.getDeclaredMethod("listen", Boolean::class.java, Boolean::class.java).apply { isAccessible = true }
        fun hint() = MainActivity::class.java.getDeclaredMethod("orbHint").apply { isAccessible = true }.invoke(a) as String
        fun listening() = field(a, "listening") as Boolean
        val mic = field(a, "recognitionListener") as RecognitionListener
        try {
            listen.invoke(a, false, false)
            assertTrue(listening())
            assertTrue(hint(), hint().startsWith("Abrindo o microfone…"))
            mic.onReadyForSpeech(null)
            assertTrue(hint(), hint().startsWith("Ouvindo…"))

            // não entendeu: pede para repetir, até 2 vezes, e ouve de novo
            for (k in 1..2) {
                mic.onError(SpeechRecognizer.ERROR_NO_MATCH)
                assertFalse(listening())
                assertEquals("Não entendi. Pode repetir?", field(a, "answer"))
                pass(1_000L)
                assertTrue("vez $k", listening())
            }
            mic.onError(SpeechRecognizer.ERROR_NO_MATCH)
            pass(1_000L)
            assertFalse(listening())
            assertEquals("Não entendi. Toque no círculo para tentar de novo.", field(a, "answer"))

            // o Google não fechou a frase, mas já tinha mostrado o que ouviu: vale isso
            listen.invoke(a, false, false)
            mic.onPartialResults(heard("que horas são"))
            val before = field(a, "turn") as Int
            mic.onError(SpeechRecognizer.ERROR_NO_MATCH)
            assertEquals("Você disse: que horas são", field(a, "said"))
            assertEquals(before + 1, field(a, "turn"))   // virou pedido (e não outro "pode repetir?")
        } finally {
            c.pause().stop().destroy()
        }
    }
}
