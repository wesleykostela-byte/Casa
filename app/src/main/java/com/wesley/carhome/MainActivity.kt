package com.wesley.carhome

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var cfg: Config
    private var tuya: TuyaClient? = null
    private var claude: ClaudeClient? = null
    private var lights: List<Light> = emptyList()

    private lateinit var voice: Voice
    private var voiceWarned = false

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var resumed = false
    private var firstOpen = true
    private var listenRequested = false

    private var gateArmed = false
    private val handler = Handler(Looper.getMainLooper())
    private val disarmGate = Runnable { setGateArmed(false) }

    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var statusView: TextView
    private lateinit var input: EditText
    private lateinit var lightsContainer: LinearLayout
    private lateinit var btnGate: Button
    private lateinit var btnMic: Button

    /** Reserva: janela de voz do Google, para centrais sem o reconhecedor embutido. */
    private val speechDialog =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val text = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                if (!text.isNullOrBlank()) ask(text)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        cfg = Config(this)

        logView = findViewById(R.id.log)
        logScroll = findViewById(R.id.logScroll)
        statusView = findViewById(R.id.status)
        input = findViewById(R.id.input)
        lightsContainer = findViewById(R.id.lightsContainer)
        btnGate = findViewById(R.id.btnGate)
        btnMic = findViewById(R.id.btnMic)

        voice = Voice(
            this,
            onDone = { id -> if (id == UTT_REOPEN) reopenMicIfWanted() },
            onState = { ready, info -> if (!ready) warnNoVoice(info) },
        )

        if (intent?.getBooleanExtra(EXTRA_LISTEN, false) == true) listenRequested = true
        btnGate.setOnClickListener { onGateClick() }
        btnMic.setOnClickListener { if (listening) stopListening() else listen() }
        findViewById<Button>(R.id.btnAllOn).setOnClickListener {
            runAction("Ligando todas") { doAllLights(true) }
        }
        findViewById<Button>(R.id.btnAllOff).setOnClickListener {
            runAction("Desligando todas") { doAllLights(false) }
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            claude?.reset()
            logView.text = ""
            statusView.text = "Conversa apagada."
        }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendTyped() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
        }

        // quando o Jarvis responde: mostra na tela e para de ouvir enquanto o carro fala
        JarvisListener.onReply = { text, line ->
            if (listening) stopListening()
            appendLog("Jarvis: $text")
            statusView.text = "Resposta do Jarvis."
            if (!voice.speak(line, UTT_PLAIN, flush = false)) warnNoVoice(voice.info)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_LISTEN, false)) {
            listenRequested = true
            if (resumed) startRequestedListen()
        }
    }

    private fun startRequestedListen() {
        listenRequested = false
        voice.stop()
        handler.postDelayed({ if (resumed && !listening) listen() }, 350)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        loadConfig()
        if (listenRequested) { firstOpen = false; startRequestedListen() }
        if (firstOpen) {
            firstOpen = false
            if (cfg.listenOnOpen && claude != null) handler.postDelayed({ if (resumed) listen() }, 900)
        }
    }

    override fun onPause() {
        resumed = false
        if (listening) stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        JarvisListener.onReply = null
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        voice.shutdown()
        super.onDestroy()
    }

    // ---------- configuração ----------

    private fun loadConfig() {
        lights = cfg.lights()
        tuya = if (cfg.tuyaClientId.isNotBlank() && cfg.tuyaSecret.isNotBlank())
            TuyaClient(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret) else null

        val key = cfg.anthropicKey
        claude = if (key.isBlank()) null
        else claude?.takeIf { it.sameConfig(key, cfg.model) } ?: ClaudeClient(key, cfg.model)

        buildLightButtons()
        statusView.text = when {
            tuya == null && claude == null -> "Toque em Configurações para colocar as chaves."
            claude == null -> "Chave da API do Claude não configurada."
            tuya == null -> "Tuya não configurada: portão e luzes indisponíveis."
            else -> "Pronto."
        }
    }

    private fun buildLightButtons() {
        lightsContainer.removeAllViews()
        if (lights.isEmpty()) {
            lightsContainer.addView(TextView(this).apply {
                text = "Nenhuma luz cadastrada."
                textSize = 18f
            })
            return
        }
        for (light in lights) {
            val b = Button(this).apply {
                text = light.name
                textSize = 22f
                isAllCaps = false
                minHeight = dp(80)
                minimumHeight = dp(80)
                setOnClickListener { runAction(light.name) { doToggleLight(light) } }
            }
            lightsContainer.addView(
                b,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6) }
            )
        }
    }

    // ---------- portão pelo botão (toque duplo de segurança) ----------

    private fun onGateClick() {
        if (!gateArmed) {
            setGateArmed(true)
            handler.postDelayed(disarmGate, 3000)
            return
        }
        handler.removeCallbacks(disarmGate)
        setGateArmed(false)
        runAction("Abrindo o portão") { doOpenGate() }
    }

    private fun setGateArmed(armed: Boolean) {
        gateArmed = armed
        btnGate.text = if (armed) "Toque de novo para abrir" else "Abrir portão"
    }

    // ---------- ações (rodam em segundo plano) ----------

    private fun doOpenGate(): String {
        val t = tuya ?: return "Tuya não configurada."
        if (cfg.gateDeviceId.isBlank()) return "O ID do portão não está configurado."
        t.pulse(cfg.gateDeviceId, cfg.gateCode)
        return "Comando para abrir o portão enviado."
    }

    private fun doSetLight(light: Light, on: Boolean): String {
        val t = tuya ?: return "Tuya não configurada."
        t.sendCommand(light.deviceId, light.code, on)
        return "${light.name} ${if (on) "ligada" else "desligada"}."
    }

    private fun doToggleLight(light: Light): String {
        val t = tuya ?: return "Tuya não configurada."
        val current = t.getSwitch(light.deviceId, light.code)
        return doSetLight(light, !current)
    }

    private fun doAllLights(on: Boolean): String {
        if (lights.isEmpty()) return "Nenhuma luz cadastrada."
        return lights.joinToString(" ") {
            try { doSetLight(it, on) } catch (e: Exception) { "${it.name}: erro (${e.message})." }
        }
    }

    /**
     * Abre o Waze ou o Maps já com o destino.
     * No Waze, um lugar com nome ou endereço é convertido em coordenadas, para a navegação
     * começar sem toque na tela. Pedidos genéricos ("posto mais próximo") vão pela busca do Waze.
     */
    private fun doNavigate(destination: String, app: String?, nearby: Boolean): String {
        if (destination.isBlank()) return "Faltou o destino."
        val first = if ((app ?: cfg.navApp).lowercase().contains("maps")) "maps" else "waze"
        val order = if (first == "waze") listOf("waze", "maps") else listOf("maps", "waze")
        for (which in order) {
            val message: String
            val intent: Intent
            if (which == "waze") {
                val place = if (nearby) null else Geo.lookup(destination)
                val uri = if (place != null) {
                    message = "Navegação iniciada no Waze para ${place.name}."
                    "waze://?ll=${place.lat},${place.lon}&navigate=yes"
                } else {
                    message = "Abri o Waze com a busca por $destination. Falta tocar no resultado para confirmar."
                    "waze://?q=" + Uri.encode(destination) + "&navigate=yes"
                }
                intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.waze")
            } else {
                message = "Rota para $destination aberta no Google Maps."
                intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(destination)))
                    .setPackage("com.google.android.apps.maps")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(intent)
                return message
            } catch (e: ActivityNotFoundException) {
                // tenta o outro app
            }
        }
        return "Nem o Waze nem o Google Maps estão instalados na multimídia."
    }

    /** Manda a mensagem para o Jarvis pelo WhatsApp da multimídia. */
    private fun doSendJarvis(message: String): String {
        if (message.isBlank()) return "Faltou a mensagem para o Jarvis."
        val number = cfg.jarvisNumber
        if (number.isBlank()) return "O número do WhatsApp do Jarvis não está configurado."

        val auto = WhatsAppSender.isEnabled(this)
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(message))
        var opened = false
        for (pkg in WhatsAppSender.WHATSAPP_PACKAGES) {
            try {
                if (auto) WhatsAppSender.arm()
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                opened = true
                break
            } catch (e: ActivityNotFoundException) {
                // tenta o WhatsApp Business
            }
        }
        if (!opened) return "O WhatsApp não está instalado na multimídia."
        if (!auto) return "Deixei a mensagem escrita no WhatsApp, mas o envio automático não está ativado. Toque em enviar."
        return if (WhatsAppSender.awaitSent(12_000))
            "Mensagem enviada ao Jarvis. A resposta dele será lida em voz alta quando chegar."
        else
            "Abri o WhatsApp com a mensagem, mas não consegui apertar o enviar."
    }

    private fun runAction(label: String, block: () -> String) {
        statusView.text = "$label..."
        lifecycleScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                "Erro: ${e.message}"
            }
            statusView.text = msg
        }
    }

    // ---------- ouvir ----------

    private fun listen() {
        voice.stop()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            listenWithDialog()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(recognitionListener)
            recognizer = it
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        try {
            rec.startListening(intent)
            setListening(true)
        } catch (e: Exception) {
            setListening(false)
            statusView.text = "Não consegui ligar o microfone: ${e.message}"
        }
    }

    private fun stopListening() {
        recognizer?.cancel()
        setListening(false)
    }

    private fun setListening(on: Boolean) {
        listening = on
        btnMic.text = if (on) "Ouvindo... (toque para parar)" else "🎤  Falar"
        if (on) statusView.text = "Pode falar."
    }

    private fun listenWithDialog() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Pode falar")
        }
        try {
            speechDialog.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Esta central não tem reconhecimento de voz. Instale o app Google ou use o teclado.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen()
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            setListening(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (text.isNullOrBlank()) statusView.text = "Não entendi. Toque no microfone para tentar de novo."
            else ask(text)
        }

        override fun onError(error: Int) {
            setListening(false)
            statusView.text = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    "Não ouvi nada. Toque no microfone quando quiser falar."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "Sem internet para o reconhecimento de voz."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta a permissão do microfone."
                else -> "O microfone parou (código $error)."
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    // ---------- entender e responder ----------

    private fun sendTyped() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        ask(text)
    }

    private fun ask(text: String) {
        appendLog("Você: $text")

        // "Jarvis, ..." vai direto para o WhatsApp, sem passar pelo Claude
        val jarvis = JARVIS_PREFIX.find(text)
        if (jarvis != null) {
            val message = text.substring(jarvis.range.last + 1).trim()
            statusView.text = "Enviando ao Jarvis..."
            lifecycleScope.launch {
                val result = try {
                    withContext(Dispatchers.IO) { doSendJarvis(message) }
                } catch (e: Exception) {
                    "Erro: ${e.message}"
                }
                appendLog(result)
                statusView.text = "Pronto."
                speak(result, reopenMic = false)
            }
            return
        }

        val c = claude
        if (c == null) {
            val msg = "Configure a chave da API do Claude em Configurações."
            appendLog(msg)
            speak(msg, reopenMic = false)
            return
        }
        btnMic.isEnabled = false
        statusView.text = "Pensando..."
        val tools = buildTools()
        val system = systemPrompt()
        val webSearch = cfg.webSearch
        lifecycleScope.launch {
            var leftApp = false
            val reply = try {
                withContext(Dispatchers.IO) {
                    c.chat(text, tools, system, webSearch) { name, args ->
                        if (name == "navegar" || name == "enviar_ao_jarvis") leftApp = true
                        execTool(name, args)
                    }
                }
            } catch (e: Exception) {
                "Desculpe, deu um erro: ${e.message}"
            }
            appendLog("Claude: $reply")
            statusView.text = "Pronto."
            btnMic.isEnabled = true
            speak(reply, reopenMic = !leftApp)
        }
    }

    private fun execTool(name: String, args: JSONObject): String {
        return try {
            when (name) {
                "abrir_portao" -> doOpenGate()
                "controlar_luz" -> {
                    val nome = args.optString("nome")
                    val ligar = args.optBoolean("ligar")
                    if (nome.equals("todas", ignoreCase = true)) {
                        doAllLights(ligar)
                    } else {
                        val light = lights.firstOrNull { it.name.equals(nome, ignoreCase = true) }
                        if (light == null) "Luz '$nome' não encontrada. Luzes cadastradas: ${lights.joinToString { it.name }}."
                        else doSetLight(light, ligar)
                    }
                }
                "navegar" -> doNavigate(args.optString("destino"), args.optString("app").ifBlank { null }, args.optBoolean("perto_de_mim", false))
                "enviar_ao_jarvis" -> doSendJarvis(args.optString("mensagem"))
                else -> "Ferramenta desconhecida: $name"
            }
        } catch (e: Exception) {
            "Erro: ${e.message}"
        }
    }

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "input_schema", JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required))
            )

    private fun buildTools(): JSONArray {
        val names = JSONArray()
        lights.forEach { names.put(it.name) }
        names.put("todas")

        return JSONArray()
            .put(tool(
                "abrir_portao",
                "Aciona o portão da garagem de casa (abre; se já estiver aberto, pode fechar).",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "controlar_luz",
                "Liga ou desliga uma luz da casa, ou todas de uma vez.",
                JSONObject()
                    .put("nome", JSONObject().put("type", "string").put("enum", names)
                        .put("description", "Nome da luz, ou 'todas'"))
                    .put("ligar", JSONObject().put("type", "boolean")
                        .put("description", "true para ligar, false para desligar")),
                listOf("nome", "ligar")
            ))
            .put(tool(
                "navegar",
                "Abre o aplicativo de navegação da multimídia com a rota até um destino.",
                JSONObject()
                    .put("destino", JSONObject().put("type", "string")
                        .put("description", "Endereço ou nome do lugar, o mais completo possível: inclua a cidade e o estado sempre que o usuário disser ou der para saber pela conversa"))
                    .put("perto_de_mim", JSONObject().put("type", "boolean")
                        .put("description", "true quando o pedido é genérico e depende de onde o carro está (ex.: posto de gasolina mais próximo, uma farmácia); false para um lugar com nome ou um endereço"))
                    .put("app", JSONObject().put("type", "string").put("enum", JSONArray().put("maps").put("waze"))
                        .put("description", "Só preencha se o usuário pedir um app específico")),
                listOf("destino")
            ))
            .put(tool(
                "enviar_ao_jarvis",
                "Envia uma mensagem de WhatsApp para o Jarvis, o assistente de trabalho do usuário. " +
                    "A resposta do Jarvis chega depois e o carro a lê sozinho; você não a recebe.",
                JSONObject()
                    .put("mensagem", JSONObject().put("type", "string")
                        .put("description", "O pedido para o Jarvis, com as palavras do usuário")),
                listOf("mensagem")
            ))
    }

    private fun systemPrompt(): String {
        val names = if (lights.isEmpty()) "nenhuma" else lights.joinToString { it.name }
        val now = java.text.SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy, HH:mm", Locale("pt", "BR")).format(java.util.Date())
        val zone = java.util.TimeZone.getDefault().id
        val search = if (cfg.webSearch && claude?.webSearchRefused != true)
            "Você pode pesquisar na internet quando a pergunta depender de informação atual (notícias, clima, preços, horários, resultados); pesquise sem pedir permissão. " +
                "Depois de pesquisar, responda com frases suas, completas e claras, em até quatro frases, citando o lugar e a data a que a informação se refere; não cole trechos soltos das páginas nem leia endereços de sites. " +
                "No histórico, respostas suas que começam com ${ClaudeClient.SEARCH_MARK} vieram de uma pesquisa real que você fez: trate-as como pesquisadas e nunca diga que não foram. Nunca escreva essa marca nas suas respostas."
        else
            "Você não tem pesquisa na internet nesta sessão."
        return """
            Você é o assistente de voz na central multimídia do carro do usuário (um BYD King) e fala português do Brasil.
            O usuário está dirigindo e não toca na tela: responda em no máximo duas frases curtas, sem markdown, listas ou emojis, porque a resposta será lida em voz alta.
            Com as ferramentas você pode: abrir o portão de casa, ligar ou desligar luzes, abrir a rota no navegador e mandar mensagem ao Jarvis.
            Só acione o portão quando o usuário pedir isso claramente.
            Quando o usuário pedir algo de trabalho ou disser para perguntar ou avisar o Jarvis, use enviar_ao_jarvis com as palavras dele. Não invente a resposta do Jarvis: diga apenas que a mensagem foi enviada.
            Depois de usar uma ferramenta, confirme em poucas palavras o que aconteceu; se der erro, diga isso de forma simples.
            No histórico, trechos que começam com ${ClaudeClient.ACTIONS_MARK} são um registro interno das ferramentas que você já usou e do resultado; nunca escreva esse registro nas suas respostas.
            Você ainda não controla vidros nem ar-condicionado do carro; se pedirem, diga que isso ainda não está disponível.
            Agora são $now (relógio da central, fuso $zone). Use isso para responder data e hora.
            $search
            Luzes cadastradas: $names.
        """.trimIndent()
    }

    // ---------- falar ----------

    /** Fala a resposta; no modo conversa, volta a ouvir quando terminar de falar. */
    private fun speak(text: String, reopenMic: Boolean) {
        val spoke = voice.speak(text, if (reopenMic) UTT_REOPEN else UTT_PLAIN, flush = true)
        if (!spoke) {
            warnNoVoice(voice.info)
            if (reopenMic) reopenMicIfWanted()
        }
    }

    /** Avisa uma vez, na tela, que a central não tem voz e o que fazer. */
    private fun warnNoVoice(info: String) {
        if (voiceWarned || voice.ready) return
        voiceWarned = true
        appendLog("⚠ Sem voz: $info As respostas ficam só na tela. Veja Configurações > Voz.")
    }

    private fun reopenMicIfWanted() {
        if (cfg.conversationMode && resumed && !listening) listen()
    }

    private fun appendLog(line: String) {
        logView.append(line + "\n\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val EXTRA_LISTEN = "ouvir"
        private const val REQ_MIC = 7
        private const val UTT_REOPEN = "resposta_reabrir"
        private const val UTT_PLAIN = "resposta"

        /** "Jarvis, ..." no começo da frase (com as variações que o reconhecimento costuma escrever). */
        private val JARVIS_PREFIX = Regex("^\\s*(ei |ok |olá |oi )?(j[aá]rvis|j[aá]rvi|jarves|djarvis)\\b[\\s,.:;!?-]*", RegexOption.IGNORE_CASE)
    }
}
