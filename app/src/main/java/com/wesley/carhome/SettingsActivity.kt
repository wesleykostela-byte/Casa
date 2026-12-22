package com.wesley.carhome

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private companion object { const val UTT_TEST = "teste" }

    private lateinit var cfg: Config
    private lateinit var etKey: EditText
    private lateinit var etModel: EditText
    private lateinit var spRegion: Spinner
    private lateinit var etClientId: EditText
    private lateinit var etSecret: EditText
    /** v95: a chave do TomTom (o trânsito no mapa da aba Estrada). */
    private lateinit var etTomtom: EditText
    private lateinit var etGateId: EditText
    private lateinit var etGateCode: EditText
    private lateinit var etHome: EditText
    private lateinit var cbGateArrival: CheckBox
    private lateinit var cbGateLeave: CheckBox
    private lateinit var cbGateFlash: CheckBox
    private lateinit var cbGateAskReverse: CheckBox
    private lateinit var cbGateAskDrive: CheckBox
    private lateinit var cbGateFlashYes: CheckBox
    private lateinit var cbFlashOpens: CheckBox
    private lateinit var etGateArrive: EditText
    private lateinit var cbCarEnabled: CheckBox
    private lateinit var etGatePin: EditText
    private lateinit var cbCarWarnOff: CheckBox
    private lateinit var cbAccCapture: CheckBox
    private lateinit var cbWarnFuel: CheckBox
    private lateinit var cbWarnTyres: CheckBox
    private lateinit var cbBeep: CheckBox
    private lateinit var cbBeepMic: CheckBox
    private lateinit var cbLogPrivate: CheckBox
    private lateinit var cbCarBubble: CheckBox
    private lateinit var btnAutoApp: Button
    private lateinit var etHomeRadius: EditText
    private lateinit var etLights: EditText
    private lateinit var spNav: Spinner
    private lateinit var etJarvisNumber: EditText
    private lateinit var etJarvisName: EditText
    private lateinit var etLogNumber: EditText
    private lateinit var etFuelPrice: EditText
    private lateinit var etTyreMin: EditText
    private lateinit var etKwhPrice: EditText
    private lateinit var etSedanKmL: EditText
    private lateinit var cbWarnRoute: CheckBox
    private lateinit var cbIntro: CheckBox
    private lateinit var etFbUrl: EditText
    private lateinit var etFbKey: EditText
    // v122: a câmera da garagem
    private lateinit var etCameraIp: EditText
    private lateinit var etCameraLogin: EditText
    private lateinit var etCameraPassword: EditText
    private lateinit var etCameraBridge: EditText
    private lateinit var cbTailscaleAuto: CheckBox
    private lateinit var cbCameraOnGate: CheckBox
    private lateinit var cbGateHouse: CheckBox
    private lateinit var tvGateHouse: TextView
    private lateinit var etFbEmail: EditText
    private lateinit var etFbPassword: EditText
    private lateinit var tvFbStatus: TextView
    private lateinit var etLogName: EditText
    private lateinit var cbReadJarvis: CheckBox
    private lateinit var cbConversation: CheckBox
    private lateinit var cbListenOnOpen: CheckBox
    private lateinit var cbWebSearch: CheckBox
    private lateinit var cbWheel: CheckBox
    private lateinit var cbBargeIn: CheckBox
    private lateinit var cbLive: CheckBox
    private lateinit var spSensitivity: Spinner
    private lateinit var etWakeKeys: EditText
    private lateinit var tvJarvisStatus: TextView
    private lateinit var tvResult: TextView
    private var voice: Voice? = null

    // v78: resumo da semana, manutenção e saída de casa
    private lateinit var cbWeekly: CheckBox
    private lateinit var cbMaintWarn: CheckBox
    private lateinit var etReviewKm: EditText
    private lateinit var etReviewDate: EditText
    private lateinit var etOilKm: EditText
    private lateinit var etOilDate: EditText
    private lateinit var etOilEvery: EditText
    private lateinit var etRotationKm: EditText
    private lateinit var etRotationEvery: EditText
    private lateinit var cbDepart: CheckBox
    private lateinit var etDepartFrom: EditText
    private lateinit var etDepartTo: EditText
    private lateinit var cbDepartWeekdays: CheckBox
    private lateinit var cbDepartJarvis: CheckBox
    private lateinit var etDepartJarvisText: EditText
    private lateinit var cbDepartRoute: CheckBox
    private lateinit var etWork: EditText
    /** O que o campo do trabalho mostrava (só procura no mapa se mudou). */
    private var workShownText = ""

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                // v116 (auditoria SEG2-01): com PIN, a casa e o raio do portão só mudam com o PIN digitado, como no colar
                cfg.gatePinOk = !gatePinNeeded()
                val n = cfg.importText(text)
                fillFields()
                Registro.i("configurações", "arquivo importado: $n campos" + if (cfg.gateAreaSkipped.isEmpty()) "" else " (sem a área do portão)")
                tvResult.text = "Importados $n campos do arquivo." + gateAreaNote()
            } catch (e: Exception) {
                tvResult.text = "Não consegui ler o arquivo: ${e.message}"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        cfg = Config(this)

        etKey = findViewById(R.id.etKey)
        etModel = findViewById(R.id.etModel)
        spRegion = findViewById(R.id.spRegion)
        etClientId = findViewById(R.id.etClientId)
        etSecret = findViewById(R.id.etSecret)
        etTomtom = findViewById(R.id.etTomtom)
        etGateId = findViewById(R.id.etGateId)
        etGateCode = findViewById(R.id.etGateCode)
        etHome = findViewById(R.id.etHome)
        cbGateArrival = findViewById(R.id.cbGateArrival)
        cbGateLeave = findViewById(R.id.cbGateLeave)
        cbGateFlash = findViewById(R.id.cbGateFlash)
        cbGateAskReverse = findViewById(R.id.cbGateAskReverse)
        cbGateAskDrive = findViewById(R.id.cbGateAskDrive)
        cbGateFlashYes = findViewById(R.id.cbGateFlashYes)
        cbFlashOpens = findViewById(R.id.cbFlashOpens)
        etGateArrive = findViewById(R.id.etGateArrive)
        findViewById<TextView>(R.id.tvVersion).text = versionLine()
        cbCarEnabled = findViewById(R.id.cbCarEnabled)
        etGatePin = findViewById(R.id.etGatePin)
        cbCarWarnOff = findViewById(R.id.cbCarWarnOff)
        cbAccCapture = findViewById(R.id.cbAccCapture)
        cbWarnFuel = findViewById(R.id.cbWarnFuel)
        cbWarnTyres = findViewById(R.id.cbWarnTyres)
        cbBeep = findViewById(R.id.cbBeep)
        cbBeepMic = findViewById(R.id.cbBeepMic)
        cbLogPrivate = findViewById(R.id.cbLogPrivate)
        cbCarBubble = findViewById(R.id.cbCarBubble)
        btnAutoApp = findViewById(R.id.btnAutoApp)
        btnAutoApp.setOnClickListener { pickAutoApp() }
        findViewById<Button>(R.id.btnAutoAppTest).setOnClickListener {
            if (cfg.autoApp.isBlank()) {
                Toast.makeText(this, "Escolha o app primeiro.", Toast.LENGTH_SHORT).show()
            } else {
                AutoApp.launch(applicationContext, cfg.autoApp, cfg.autoAppName.ifBlank { cfg.autoApp }, test = true)
            }
        }
        showAutoApp()
        etHomeRadius = findViewById(R.id.etHomeRadius)
        etLights = findViewById(R.id.etLights)
        spNav = findViewById(R.id.spNav)
        etJarvisNumber = findViewById(R.id.etJarvisNumber)
        etJarvisName = findViewById(R.id.etJarvisName)
        etLogNumber = findViewById(R.id.etLogNumber)
        etFuelPrice = findViewById(R.id.etFuelPrice)
        etTyreMin = findViewById(R.id.etTyreMin)
        etKwhPrice = findViewById(R.id.etKwhPrice)
        etSedanKmL = findViewById(R.id.etSedanKmL)
        cbWarnRoute = findViewById(R.id.cbWarnRoute)
        cbIntro = findViewById(R.id.cbIntro)
        // v101: o app do celular (Firebase)
        etFbUrl = findViewById(R.id.etFbUrl)
        etFbKey = findViewById(R.id.etFbKey)
        etCameraIp = findViewById(R.id.etCameraIp)
        etCameraLogin = findViewById(R.id.etCameraLogin)
        etCameraPassword = findViewById(R.id.etCameraPassword)
        etCameraBridge = findViewById(R.id.etCameraBridge)
        cbTailscaleAuto = findViewById(R.id.cbTailscaleAuto)
        cbCameraOnGate = findViewById(R.id.cbCameraOnGate)
        cbGateHouse = findViewById(R.id.cbGateHouse)
        tvGateHouse = findViewById(R.id.tvGateHouse)
        findViewById<Button>(R.id.btnCameraTest).setOnClickListener {
            saveCamera()
            CameraJanela.open(this, "configurações")
        }
        etFbEmail = findViewById(R.id.etFbEmail)
        etFbPassword = findViewById(R.id.etFbPassword)
        tvFbStatus = findViewById(R.id.tvFbStatus)
        // v117 (segunda auditoria, CEL2-02): com o carro conectado, trocar a conexão ou desconectar pede o PIN do portão (sem
        // o celular, o dono não fica sabendo das mudanças no portão)
        findViewById<Button>(R.id.btnFbConnect).setOnClickListener {
            if (Celular.configured(cfg)) withGatePin("a conexão com o celular", onDenied = {}) { connectPhone() } else connectPhone()
        }
        findViewById<Button>(R.id.btnFbDisconnect).setOnClickListener {
            withGatePin("a conexão com o celular", onDenied = {}) {
                tvFbStatus.text = "Desconectando (avisando o celular)..."
                val app = applicationContext
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { Celular.disconnectNotifying(app) }
                    showFbStatus()
                }
            }
        }
        // v100: a abertura do Mark 100 na hora, para ver sem ligar o carro
        findViewById<Button>(R.id.btnTestIntro).setOnClickListener {
            if (!android.provider.Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Falta liberar a janela por cima dos apps (Liberar pelo ADB da central).", Toast.LENGTH_LONG).show()
            } else {
                Abertura.show(this, test = true)
            }
        }
        etLogName = findViewById(R.id.etLogName)
        cbReadJarvis = findViewById(R.id.cbReadJarvis)
        cbConversation = findViewById(R.id.cbConversation)
        cbListenOnOpen = findViewById(R.id.cbListenOnOpen)
        cbWebSearch = findViewById(R.id.cbWebSearch)
        cbWheel = findViewById(R.id.cbWheel)
        cbBargeIn = findViewById(R.id.cbBargeIn)
        cbLive = findViewById(R.id.cbLive)
        spSensitivity = findViewById(R.id.spSensitivity)
        spSensitivity.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, VoiceGate.LEVELS.map { it.second })
        etWakeKeys = findViewById(R.id.etWakeKeys)
        tvJarvisStatus = findViewById(R.id.tvJarvisStatus)
        tvResult = findViewById(R.id.tvResult)
        cbWeekly = findViewById(R.id.cbWeekly)
        cbMaintWarn = findViewById(R.id.cbMaintWarn)
        etReviewKm = findViewById(R.id.etReviewKm)
        etReviewDate = findViewById(R.id.etReviewDate)
        etOilKm = findViewById(R.id.etOilKm)
        etOilDate = findViewById(R.id.etOilDate)
        etOilEvery = findViewById(R.id.etOilEvery)
        etRotationKm = findViewById(R.id.etRotationKm)
        etRotationEvery = findViewById(R.id.etRotationEvery)
        cbDepart = findViewById(R.id.cbDepart)
        etDepartFrom = findViewById(R.id.etDepartFrom)
        etDepartTo = findViewById(R.id.etDepartTo)
        cbDepartWeekdays = findViewById(R.id.cbDepartWeekdays)
        cbDepartJarvis = findViewById(R.id.cbDepartJarvis)
        etDepartJarvisText = findViewById(R.id.etDepartJarvisText)
        cbDepartRoute = findViewById(R.id.cbDepartRoute)
        etWork = findViewById(R.id.etWork)

        spRegion.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Config.REGIONS.map { it.first }
        )
        spNav.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, Config.NAV_APPS.map { it.first }
        )
        fillFields()

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            save()
            Toast.makeText(this, "Salvo.", Toast.LENGTH_SHORT).show()
            finish()
        }
        findViewById<Button>(R.id.btnTest).setOnClickListener { testTuya() }
        findViewById<Button>(R.id.btnImport).setOnClickListener {
            try {
                importLauncher.launch(arrayOf("text/*", "application/octet-stream"))
            } catch (e: Exception) {
                tvResult.text = "Esta central não tem seletor de arquivos. Preencha os campos à mão."
            }
        }
        findViewById<Button>(R.id.btnPaste).setOnClickListener {
            val box = findViewById<EditText>(R.id.etPaste)
            cfg.gatePinOk = !gatePinNeeded()
            val keys = cfg.importFields(box.text.toString())
            if (keys.isNotEmpty()) {
                box.setText("")
                fillFields()
                clearClipboard()
            }
            Registro.i("configurações", "texto colado: ${if (keys.isEmpty()) "nenhum campo" else keys.joinToString(", ")}")
            tvResult.text = (if (keys.isNotEmpty()) "Importados ${keys.size} campos: ${keys.joinToString(", ")}. Apague a mensagem com as chaves no WhatsApp."
            else "Não achei nenhum campo no texto colado (o formato é chave=valor, por exemplo tuya_secret=...).") + gateAreaNote()
        }
        findViewById<Button>(R.id.btnAdbGrant).setOnClickListener { grantByAdb() }
        findViewById<Button>(R.id.btnAutoStart).setOnClickListener { fixAutoStart() }
        findViewById<Button>(R.id.btnWeeklyNow).setOnClickListener { sendWeekly() }
        findViewById<Button>(R.id.btnLimitMap).setOnClickListener {
            cfg.limitRegionWanted = true
            MapaLimites.maybeDownloadRegion(this, force = true)
            showLimitMap(30)
        }
        findViewById<Button>(R.id.btnWorkHere).setOnClickListener { saveWorkHere() }
        findViewById<Button>(R.id.btnDepartTest).setOnClickListener {
            save()
            tvResult.text = SaidaDeCasa.test(this)
        }
        findViewById<Button>(R.id.btnWheelReport).setOnClickListener { sendLog() }
        findViewById<Button>(R.id.btnViewLog).setOnClickListener { viewLog() }
        findViewById<Button>(R.id.btnCalibrate).setOnClickListener { calibrate() }
        findViewById<Button>(R.id.btnReadGateTuya).setOnClickListener {
            save()
            if (cfg.tuyaClientId.isBlank() || cfg.tuyaSecret.isBlank() || cfg.gateDeviceId.isBlank()) {
                tvResult.text = "Preencha o Access ID, o Access Secret e o Device ID do portão."
                return@setOnClickListener
            }
            tvResult.text = "Lendo o portão na Tuya..."
            val client = TuyaClient(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret)
            Brain.reload(applicationContext)
            lifecycleScope.launch {
                val out = withContext(Dispatchers.IO) {
                    try { client.describe(cfg.gateDeviceId) } catch (e: Throwable) { "Falhou: ${e.message}" }
                } + "\n\nNo app: comando ${cfg.gateCode}, modo ${cfg.gateMode}" +
                    (if (cfg.gateOpenValue.isNotBlank() || cfg.gateCloseValue.isNotBlank())
                        ", abrir = ${cfg.gateOpenValue.ifBlank { "-" }}, fechar = ${cfg.gateCloseValue.ifBlank { "-" }}" else "") +
                    "\nLeitura dos sensores: ${Brain.sensorDescription()}" +
                    "\nCasa: " + (if (cfg.home() != null) "salva (abre e fecha a até ${cfg.homeRadius} m)" else "não salva (o portão fica travado até ela ser salva)")
                Brain.tuya?.forget(cfg.gateDeviceId)
                Registro.i("configurações", "Ler o portão na Tuya:\n$out")
                tvResult.text = out
                try {
                    androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Portão na Tuya")
                        .setMessage(out)
                        .setPositiveButton("OK", null)
                        .show()
                } catch (e: Exception) { }
            }
        }
        findViewById<Button>(R.id.btnTestLocation).setOnClickListener {
            tvResult.text = "Lendo a localização do carro (até uns 15 segundos)..."
            lifecycleScope.launch {
                val here = withContext(Dispatchers.IO) { try { CarLocation.get(applicationContext) } catch (e: Throwable) { null } }
                tvResult.text = if (here != null) "Localização OK: ${cfg.lastLocation}" else "Sem localização: ${cfg.lastLocation}"
            }
        }
        findViewById<Button>(R.id.btnGateIsClosed).setOnClickListener { teachGate(true) }
        findViewById<Button>(R.id.btnGateIsOpen).setOnClickListener { teachGate(false) }
        findViewById<Button>(R.id.btnHomeHere).setOnClickListener { saveHomeHere() }
        findViewById<Button>(R.id.btnCarReport).setOnClickListener { carReport() }
        val tvVoice = findViewById<TextView>(R.id.tvVoice)
        val cbEmbedded = findViewById<CheckBox>(R.id.cbEmbedded)
        cbEmbedded.isChecked = cfg.embeddedVoice
        cbEmbedded.setOnCheckedChangeListener { _, checked ->
            cfg.embeddedVoice = checked
            voice?.shutdown()
            voice = newVoice(tvVoice)
        }
        voice = newVoice(tvVoice)
        // som da voz: vale na hora (o "Testar voz" já usa o que estiver marcado)
        val tvGain = findViewById<TextView>(R.id.tvVoiceGain)
        val sbGain = findViewById<android.widget.SeekBar>(R.id.sbVoiceGain)
        fun showGain(pct: Int) { tvGain.text = "Volume da voz: $pct% (acima do volume do carro; 100% = sem aumento)" }
        sbGain.progress = (cfg.voiceGainPct - 100) / 10
        showGain(cfg.voiceGainPct)
        sbGain.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 100 + progress * 10
                showGain(pct)
                if (fromUser) cfg.voiceGainPct = pct
            }
            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {
                Registro.i("configurações", "volume da voz: ${cfg.voiceGainPct}%")
            }
        })
        val rgChannel = findViewById<android.widget.RadioGroup>(R.id.rgVoiceChannel)
        rgChannel.check(
            when (cfg.voiceChannel) {
                "midia" -> R.id.rbChannelMedia
                "assistente" -> R.id.rbChannelAssistant
                else -> R.id.rbChannelNav
            },
        )
        rgChannel.setOnCheckedChangeListener { _, id ->
            cfg.voiceChannel = when (id) {
                R.id.rbChannelMedia -> "midia"
                R.id.rbChannelAssistant -> "assistente"
                else -> "navegacao"
            }
            Registro.i("configurações", "voz sai como: ${cfg.voiceChannel}")
        }
        val rgGateStyle = findViewById<android.widget.RadioGroup>(R.id.rgGateStyle)
        rgGateStyle.check(if (cfg.gateStyle == "basculante") R.id.rbGateTilt else R.id.rbGateSlide)
        rgGateStyle.setOnCheckedChangeListener { _, id ->
            cfg.gateStyle = if (id == R.id.rbGateTilt) "basculante" else "correr"
            Registro.i("configurações", "tipo do portão: ${cfg.gateStyle}")
        }
        val rgMusic = findViewById<android.widget.RadioGroup>(R.id.rgMusic)
        rgMusic.check(if (cfg.musicWhileSpeaking == "pausar") R.id.rbMusicPause else R.id.rbMusicDuck)
        rgMusic.setOnCheckedChangeListener { _, id ->
            cfg.musicWhileSpeaking = if (id == R.id.rbMusicPause) "pausar" else "baixar"
            Registro.i("configurações", "música enquanto o Jarvis fala: ${cfg.musicWhileSpeaking}")
        }

        findViewById<Button>(R.id.btnVoiceTest).setOnClickListener {
            testRunning = true
            tvVoice.text = "Testando a voz... na primeira vez pode levar até 40 segundos. Aguarde a janela com o resultado."
            voice?.speak("Olá! A voz do Jarvis está funcionando. Assim está bom de ouvir?", UTT_TEST, flush = true)
            tvVoice.postDelayed({ if (testRunning) showVoiceResult("O teste não terminou em 60 segundos.") }, 60_000)
        }
    }

    private var testRunning = false

    private fun newVoice(tvVoice: TextView): Voice = Voice(
        this,
        onDone = { id -> if (id == UTT_TEST && testRunning) showVoiceResult("O teste terminou.") },
        onState = { _, info -> tvVoice.text = info },
    )

    /** Mostra, numa janela, tudo o que ajuda a entender por que a voz saiu ou não saiu. */
    private fun showVoiceResult(head: String) {
        testRunning = false
        val am = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
        val vol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val muted = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC)
        val text = head + "\n\n" +
            "Voz: " + (voice?.status() ?: "sem voz") + "\n" +
            "Volume de mídia: $vol de $max" + (if (muted) " (NO MUDO)" else "") + "\n" +
            "Som da voz: ${when (cfg.voiceChannel) { "midia" -> "mídia"; "assistente" -> "assistente"; else -> "navegação" }}, " +
            "volume ${cfg.voiceGainPct}%, música ${if (cfg.musicWhileSpeaking == "pausar") "pausa" else "baixa"} enquanto fala\n\n" +
            "Se você não ouviu a frase: tire o som do mudo, aumente o volume de mídia e teste de novo. " +
            "Se mesmo assim não sair, mande uma foto desta janela."
        findViewById<TextView>(R.id.tvVoice).text = text
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Resultado do teste de voz")
                .setMessage(text)
                .setPositiveButton("OK", null)
                .show()
        } catch (e: Exception) { }
    }

    private val refresher = object : Runnable {
        override fun run() {
            updateJarvisStatus()
            tvJarvisStatus.postDelayed(this, 1000)
        }
    }

    /** v128: como está o portão pela TV de casa, enquanto a tela está aberta. */
    private val showGateHouse = object : Runnable {
        override fun run() {
            tvGateHouse.text = PortaoCasa.text(cfg)
            tvGateHouse.postDelayed(this, 2_000L)
        }
    }

    override fun onResume() {
        super.onResume()
        tvGateHouse.removeCallbacks(showGateHouse)
        showGateHouse.run()
        KeepAlive.screenVisible = true
        // atualiza a cada segundo: assim a "última tecla vista" muda na hora em que você aperta o volante
        tvJarvisStatus.removeCallbacks(refresher)
        refresher.run()
    }

    /** "Escolher o app (agora: Radarbot)". */
    private fun showAutoApp() {
        btnAutoApp.text = "Escolher o app (agora: " + (cfg.autoAppName.ifBlank { cfg.autoApp }.ifBlank { "nenhum" }) + ")"
    }

    /** Lista os apps com ícone; o primeiro item tira o app escolhido. */
    private fun pickAutoApp() {
        val apps = try { AutoApp.launchable(this) } catch (e: Exception) { emptyList() }
        val names = listOf("Nenhum") + apps.map { it.first }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("App que abre quando o carro começa a andar")
            .setItems(names.toTypedArray()) { _, which ->
                if (which == 0) {
                    cfg.autoApp = ""
                    cfg.autoAppName = ""
                } else {
                    val (name, pkg) = apps[which - 1]
                    cfg.autoApp = pkg
                    cfg.autoAppName = name
                    Registro.i("configurações", "app que abre com o carro: $name")
                }
                showAutoApp()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onPause() {
        tvGateHouse.removeCallbacks(showGateHouse)
        tvJarvisStatus.removeCallbacks(refresher)
        KeepAlive.screenVisible = false
        // salva sozinho ao sair da tela (antes, sem tocar em Salvar, o que foi digitado se perdia)
        try { save() } catch (e: Exception) { }
        super.onPause()
    }

    /** Mede o ruído do carro e a sua voz e ajusta a sensibilidade do filtro de voz. */
    private fun calibrate() {
        save()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 9)
            tvResult.text = "Libere o microfone e toque de novo em Calibrar."
            return
        }
        tvResult.text = "Calibrando..."
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                try {
                    VoiceGate(applicationContext).calibrate(3, 4) { msg -> runOnUiThread { tvResult.text = msg } }
                } catch (e: Throwable) { "Falhou: ${e.message}" }
            }
            fillFields()
            tvResult.text = out
            try {
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Calibração do filtro de voz")
                    .setMessage(out)
                    .setPositiveButton("OK", null)
                    .show()
            } catch (e: Exception) { }
        }
    }

    /** Você olha o portão parado e diz como ele está: o app guarda como ler os sensores. */
    private fun teachGate(closed: Boolean) {
        save()
        tvResult.text = "Lendo os sensores do portão..."
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                try { Brain.reload(applicationContext); Brain.teachGate(closed) } catch (e: Throwable) {
                    Registro.e("configurações", "ensinar o portão falhou", e)
                    "Falhou: ${e.message}"
                }
            }
            Registro.i("configurações", "O portão está ${if (closed) "fechado" else "aberto"} agora: $out")
            tvResult.text = out
            try {
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Sensores do portão")
                    .setMessage(out)
                    .setPositiveButton("OK", null)
                    .show()
            } catch (e: Exception) { }
        }
    }

    /**
     * Montando o registro ou lendo o diagnóstico: os botões ficam parados até terminar (v73). Em 13/12 saíram dois
     * registros: montar leva até 1 minuto e, nesse tempo, um segundo toque começava outro.
     */
    private var reportBusy = false

    private fun setReportBusy(busy: Boolean, text: String? = null) {
        reportBusy = busy
        for (id in listOf(R.id.btnWheelReport, R.id.btnCarReport, R.id.btnViewLog)) {
            findViewById<Button>(id)?.let { it.isEnabled = !busy; it.alpha = if (busy) 0.5f else 1f }
        }
        text?.let {
            tvResult.text = it
            // o texto de resultado pode estar fora da tela (no fim de Configurações): um aviso rápido também
            try { Toast.makeText(this, it, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
        }
    }

    /**
     * Lê o que a central tem do carro (versão, assistente de voz da BYD, serviços), sem acionar nada. Não manda nada:
     * fica guardado e vai junto no próximo "Enviar registro para o Claude" (v73: um envio só, sem o "Enviar" da janela).
     */
    private fun carReport() {
        if (reportBusy) return
        saveLogContact()
        setReportBusy(true, "Lendo a central para o diagnóstico (até 1 minuto)...")
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                try { LocalAdb.carReport(applicationContext) } catch (e: Throwable) { "Falhou: ${e.message}" }
            }
            Registro.saveCarReport(applicationContext, out)
            setReportBusy(false)
            tvResult.text = "Diagnóstico pronto e guardado. Ele vai junto no próximo \"Enviar registro para o Claude\"."
            try {
                val tv = TextView(this@SettingsActivity).apply {
                    text = out
                    setTextIsSelectable(true)
                    setPadding(40, 24, 40, 24)
                    textSize = 13f
                }
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Diagnóstico pronto: vai junto no próximo registro")
                    .setView(android.widget.ScrollView(this@SettingsActivity).apply { addView(tv) })
                    .setPositiveButton("OK", null)
                    .show()
            } catch (e: Exception) { }
        }
    }

    /** Salva a posição atual do carro como a casa (para a trava de distância do portão). */
    private fun saveHomeHere() {
        save()
        tvResult.text = "Pegando a posição do carro (até 10 segundos)..."
        lifecycleScope.launch {
            val fix = withContext(Dispatchers.IO) {
                try { CarLocation.fix(applicationContext, 10_000, freshMs = 20_000) } catch (e: Throwable) { null }
            }
            if (fix == null) {
                tvResult.text = "Não consegui a posição do carro (${cfg.lastLocation}). Confira em \"Testar a localização do carro\"."
                return@launch
            }
            // v106: com o PIN do portão cadastrado, mudar a casa pede o PIN
            withGatePin("a casa", onDenied = { tvResult.text = "A casa não mudou (falta o PIN do portão)." }) {
                cfg.setHome(fix.lat, fix.lon)
                etHome.setText(cfg.homeText)
                val acc = Math.round(fix.accuracy)
                Registro.i("configurações", "casa salva pela posição do carro (precisão $acc m, ${fix.provider}, de ${fix.ageMs / 1000} s atrás)")
                val sb = StringBuilder("Casa salva: ${cfg.homeText}")
                if (acc > 0) sb.append(" (precisão de uns $acc m)")
                sb.append(".\nO portão só vai abrir e fechar com o carro a até ${cfg.homeRadius} m daqui.")
                if (acc > 100) sb.append("\nA precisão está fraca. Se puder, espere o GPS firmar e toque de novo.")
                if (fix.ageMs > 120_000) sb.append("\nEssa posição é de ${fix.ageMs / 60_000} minutos atrás. Se o carro andou desde então, toque de novo.")
                tvResult.text = sb.toString()
            }
        }
    }

    private var autoStartBusy = false

    /**
     * Desliga agora a chave do Jarvis em "Desativar inicialização automática" da BYD (v74; veja [InicioAutomatico]): abre a
     * tela da BYD, toca só na chave do Jarvis se ela estiver ligada e volta para cá.
     */
    private fun fixAutoStart() {
        if (autoStartBusy) return
        autoStartBusy = true
        tvResult.text = "Abrindo a tela da BYD para conferir a chave do Jarvis (uns 5 segundos)..."
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { InicioAutomatico.runFromButton(applicationContext) }
            autoStartBusy = false
            val text = when (r.kind) {
                InicioAutomatico.Kind.DONE -> if (r.changed) "Pronto: a chave do Jarvis estava ligada e foi desligada." else "A chave do Jarvis já estava desligada."
                InicioAutomatico.Kind.LATER -> "Não deu agora: ${r.text}."
                else -> "Não consegui: ${r.text}. Desligue à mão em Ferramentas utilitárias > Desativar inicialização automática."
            }
            tvResult.text = text
            showAutoStart()
            try { Toast.makeText(this@SettingsActivity, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
        }
    }

    private fun showAutoStart() {
        findViewById<TextView>(R.id.tvAutoStart)?.text =
            "Última conferência: " + cfg.autoStartLast.ifBlank { "ainda nenhuma" }
    }

    /** A tela de ajustes da BYD bloqueia essas liberações; o ADB da própria central consegue dar. */
    private fun grantByAdb() {
        save()
        tvResult.text = "Liberando pelo ADB... Se aparecer \"Permitir depuração?\", toque em Sempre permitir."
        lifecycleScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { LocalAdb.grantJarvisAccess(applicationContext) }
            } catch (e: Throwable) {
                "Não consegui: ${e.message}"
            }
            // o sistema leva um instante para ligar os serviços
            var waited = 0
            while (!WhatsAppSender.isRunning() && waited < 10) { kotlinx.coroutines.delay(1000); waited++ }
            if (!WhatsAppSender.isRunning()) {
                // ligado mas parado: o Android travou o serviço; só a parada forçada destrava
                tvResult.text = msg + "\n\nO serviço do volante continua travado. Vou fechar e reabrir o Jarvis para destravar (uns 10 segundos)."
                KeepAlive.log(applicationContext, "Liberar pelo ADB: continua parado, destravando")
                val r = withContext(Dispatchers.IO) {
                    try { LocalAdb.hardReset(applicationContext, reopenScreen = true) } catch (e: Throwable) { "falhou: ${e.message}" }
                }
                tvResult.append("\n" + r)
                return@launch
            }
            updateJarvisStatus()
            tvResult.text = msg + "\n" + tvJarvisStatus.text
        }
    }

    /**
     * Gera o arquivo do registro (o que aconteceu no app + o que o sistema sabe do serviço do volante)
     * e abre o "compartilhar" para mandar ao Claude, por exemplo pelo WhatsApp para você mesmo.
     */
    private fun sendLog() {
        if (reportBusy) {
            Registro.i("configurações", "toque repetido em Enviar registro enquanto o anterior ainda está sendo montado: ignorado")
            return
        }
        saveLogContact()
        if (LogShare.configured(this) && LogShare.busy()) {
            // montar outro arquivo agora apagaria o que ainda está indo
            tvResult.text = LogShare.BUSY_TEXT
            return
        }
        setReportBusy(true, "Montando o registro (até 1 minuto). Não precisa tocar de novo.")
        lifecycleScope.launch {
            try { sendLogNow() } finally { setReportBusy(false) }
        }
    }

    private suspend fun sendLogNow() {
        run {
            val sys = withContext(Dispatchers.IO) {
                try { LocalAdb.wheelReport(applicationContext) } catch (e: Throwable) { "Não consegui ler o sistema pelo ADB: ${e.message}" }
            }
            val file = withContext(Dispatchers.IO) {
                try { Registro.export(applicationContext, sys) } catch (e: Throwable) { null }
            }
            if (file == null) {
                tvResult.text = "Não consegui montar o arquivo do registro."
                return
            }
            if (LogShare.configured(this@SettingsActivity)) {
                tvResult.text = "Mandando o registro (${file.length() / 1024} KB) pelo WhatsApp..."
                val result = withContext(Dispatchers.IO) {
                    try {
                        LogShare.sendFile(applicationContext, file, "Registro do Jarvis, " + file.name.removePrefix("jarvis-registro-").removeSuffix(".txt"))
                    } catch (e: Throwable) {
                        "Não consegui mandar pelo WhatsApp: ${e.message}"
                    }
                }
                tvResult.text = result
                return
            }
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(this@SettingsActivity, "com.wesley.carhome.files", file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, file.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, "Enviar registro do Jarvis"))
                tvResult.text = "Registro pronto (${file.length() / 1024} KB): mande para você mesmo no WhatsApp e anexe o arquivo na conversa com o Claude."
            } catch (e: Exception) {
                tvResult.text = "Não achei um app para enviar o arquivo: ${e.message}"
            }
        }
    }

    /** PIN do liberar de longe: em branco mantém o que já está; 4 a 8 números troca. */
    private fun savePin() {
        val pin = etGatePin.text.toString().trim()
        if (pin.isEmpty()) return
        // v117 (auditoria SEG2-03): o PIN novo tem de 6 a 8 números (o de 4 já cadastrado continua valendo até ser trocado)
        if (!pin.all { it.isDigit() } || pin.length !in Portao.PIN_MIN_DIGITS..8) {
            Toast.makeText(this, "O PIN precisa ter de ${Portao.PIN_MIN_DIGITS} a 8 números. Ele não foi trocado.", Toast.LENGTH_LONG).show()
            return
        }
        withGatePin("o PIN", onDenied = { etGatePin.setText("") }) {
            cfg.setGatePin(pin)
            etGatePin.setText("")
            etGatePin.hint = "PIN cadastrado. Digite outro para trocar."
            Registro.i("configurações", "PIN do portão de longe cadastrado")
        }
    }

    /** O WhatsApp do registro vale na hora, mesmo sem tocar em Salvar. */
    /** v122: a câmera da garagem; a senha só muda quando algo é digitado no campo. */
    private fun saveCamera() {
        val ip = etCameraIp.text.toString().trim()
        if (ip.isNotEmpty() && CameraJanela.target(ip) == null) {
            Toast.makeText(this, "O IP da câmera não parece um endereço (ex.: 192.168.1.2): ele não mudou.", Toast.LENGTH_LONG).show()
        } else {
            cfg.cameraIp = ip
        }
        // v125: o Tailscale ligado sozinho
        cfg.tailscaleAuto = cbTailscaleAuto.isChecked
        cfg.cameraOnGate = cbCameraOnGate.isChecked
        // v128: o portão pela TV de casa (a conversa começa, ou para, já)
        cfg.gateByHouse = cbGateHouse.isChecked
        // v124: a ponte do Fire Stick (vazio = sem ponte)
        val ponte = etCameraBridge.text.toString().trim()
        if (ponte.isNotEmpty() && CameraJanela.target(ponte, CameraJanela.BRIDGE_PORT) == null) {
            Toast.makeText(this, "A ponte não parece um endereço (ex.: 100.101.102.103): ela não mudou.", Toast.LENGTH_LONG).show()
        } else {
            cfg.cameraBridge = ponte
        }
        PortaoCasa.ensure(this, cfg)
        cfg.cameraLogin = etCameraLogin.text.toString()
        val senha = etCameraPassword.text.toString()
        if (senha.isNotEmpty()) {
            cfg.cameraPassword = senha
            etCameraPassword.setText("")
            etCameraPassword.hint = "senha guardada (digite só para trocar)"
        }
    }

    private fun saveLogContact() {
        cfg.logName = etLogName.text.toString()
        cfg.logPrivate = cbLogPrivate.isChecked
        saveNumbers()
    }

    /**
     * v117 (segunda auditoria, SEG2-05): os dois números que recebem mensagens do carro (os recados ao Jarvis do trabalho e
     * o registro) mudam como a casa do portão: com PIN cadastrado, só com ele; e o celular é avisado da mudança.
     */
    private fun saveNumbers() {
        val jNew = etJarvisNumber.text.toString()
        val lNew = etLogNumber.text.toString()
        val jChanged = jNew.filter { it.isDigit() } != cfg.jarvisNumber.filter { it.isDigit() }
        val lChanged = lNew.filter { it.isDigit() } != cfg.logNumber.filter { it.isDigit() }
        if (!jChanged && !lChanged) {
            // só a formatação mudou
            cfg.jarvisNumber = jNew
            cfg.logNumber = lNew
            return
        }
        val what = listOfNotNull(
            "o número do Jarvis do trabalho".takeIf { jChanged },
            "o número que recebe o registro".takeIf { lChanged },
        ).joinToString(" e ")
        withGatePin(what, onDenied = {
            etJarvisNumber.setText(cfg.jarvisNumber)
            etLogNumber.setText(cfg.logNumber)
        }) {
            if (jChanged) {
                cfg.jarvisNumber = jNew
                cfg.noteGateAreaChange("o número do Jarvis do trabalho")
            }
            if (lChanged) {
                cfg.logNumber = lNew
                cfg.noteGateAreaChange("o número que recebe o registro")
            }
        }
    }

    /** Mostra as últimas linhas do registro aqui mesmo. */
    private fun viewLog() {
        val text = Registro.tail(150).ifBlank { "(o registro ainda está vazio)" }
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Registro (últimas linhas)")
                .setMessage(text)
                .setPositiveButton("Fechar", null)
                .setNeutralButton("Enviar arquivo") { _, _ -> sendLog() }
                .show()
        } catch (e: Exception) { }
    }

    private fun updateJarvisStatus() {
        showAutoStart()
        val read = if (JarvisListener.isEnabled(this)) "liberada" else "NÃO liberada"
        val send = if (WhatsAppSender.isEnabled(this)) "liberado" else "NÃO liberado"
        val overlay = if (Settings.canDrawOverlays(this)) "liberada" else "NÃO liberada (toque em Liberar pelo ADB, logo acima)"
        findViewById<TextView>(R.id.tvLastKey).text =
            "Serviço do volante: " + (if (WhatsAppSender.isRunning()) "rodando" else "PARADO") +
            " · religar sozinho: " + (if (KeepAlive.canWriteSecure(this)) "liberado" else "NÃO liberado (toque em Liberar pelo ADB, logo acima)") +
            "\nÚltima tecla vista pelo app: ${cfg.lastKeySeen}\nJanelinha por cima dos apps: $overlay\nÚltima chamada pelo volante: ${cfg.lastWake}" +
            "\nRegistro do volante:\n" + cfg.guardLog.lines().filter { it.isNotBlank() }.take(5).joinToString("\n").ifBlank { cfg.lastGuard } +
            "\nLocalização do carro: ${cfg.lastLocation}" +
            "\nFiltro de voz: ${cfg.lastGate}"
        tvJarvisStatus.text = "Leitura das respostas: $read  ·  Envio automático: $send\nÚltimo evento: ${cfg.lastJarvisEvent}"
    }

    /** "Versão instalada: 56 (de 11/12 às 19:40)", para saber qual está no carro. */
    private fun versionLine(): String = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        val code = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)
        val at = java.text.SimpleDateFormat("dd/MM 'às' HH:mm", java.util.Locale("pt", "BR")).format(java.util.Date(info.lastUpdateTime))
        "Versão instalada: $code (de $at)"
    } catch (e: Exception) {
        "Versão instalada: ?"
    }

    override fun onDestroy() {
        voice?.shutdown()
        super.onDestroy()
    }

    private fun fillFields() {
        etKey.setText(cfg.anthropicKey)
        etModel.setText(cfg.model)
        val region = Config.REGIONS.indexOfFirst { it.second == cfg.tuyaBaseUrl }
        spRegion.setSelection(if (region >= 0) region else 0)
        etClientId.setText(cfg.tuyaClientId)
        etSecret.setText(cfg.tuyaSecret)
        etTomtom.setText(cfg.tomtomKey)
        etGateId.setText(cfg.gateDeviceId)
        etGateCode.setText(cfg.gateCode)
        etHome.setText(cfg.homeText)
        etHomeRadius.setText(cfg.homeRadius.toString())
        cbGateArrival.isChecked = cfg.gateAskOnArrival
        cbGateLeave.isChecked = cfg.gateWarnOnLeave
        // v103: as perguntas da ré e do D saem uma vez (o portão no sinal de luz) antes de mostrar as opções
        try { cfg.migrateGateFlash() } catch (e: Exception) { }
        cbGateFlash.isChecked = cfg.gateFlash
        cbGateAskReverse.isChecked = cfg.gateAskReverse
        cbGateAskDrive.isChecked = cfg.gateAskDrive
        cbGateFlashYes.isChecked = cfg.gateFlashYes
        cbFlashOpens.isChecked = cfg.flashOpens
        etGateArrive.setText(cfg.gateArriveM.toString())
        cbCarEnabled.isChecked = cfg.carEnabled
        etGatePin.setText("")
        etGatePin.hint = if (cfg.hasGatePin()) "PIN cadastrado. Digite outro para trocar." else "Nenhum PIN cadastrado"
        cbCarWarnOff.isChecked = cfg.carWarnOff
        cbAccCapture.isChecked = cfg.accCapture
        cbWarnFuel.isChecked = cfg.warnFuel
        etFuelPrice.setText(cfg.fuelPrice)
        etTyreMin.setText(cfg.tyreMinPsi)
        etKwhPrice.setText(cfg.kwhPrice)
        etSedanKmL.setText(cfg.sedanKmL)
        cbWarnRoute.isChecked = cfg.warnRoute
        cbIntro.isChecked = cfg.introOn
        etFbUrl.setText(cfg.fbUrl)
        etFbKey.setText(cfg.fbKey)
        etCameraIp.setText(cfg.cameraIp)
        etCameraLogin.setText(cfg.cameraLogin)
        etCameraBridge.setText(cfg.cameraBridge)
        cbTailscaleAuto.isChecked = cfg.tailscaleAuto
        cbCameraOnGate.isChecked = cfg.cameraOnGate
        cbGateHouse.isChecked = cfg.gateByHouse
        // a senha guardada não volta para a tela: o campo vazio mantém a guardada
        etCameraPassword.setText("")
        etCameraPassword.hint = if (cfg.cameraPassword.isNotEmpty()) "senha guardada (digite só para trocar)" else "senha da câmera"
        etFbEmail.setText(cfg.fbEmail)
        showFbStatus()
        cbWarnTyres.isChecked = cfg.warnTyres
        cbBeep.isChecked = cfg.beepOnHeard
        cbBeepMic.isChecked = cfg.beepOnMic
        cbLogPrivate.isChecked = cfg.logPrivate
        cbCarBubble.isChecked = cfg.carBubble
        etLights.setText(cfg.lightsText)
        val nav = Config.NAV_APPS.indexOfFirst { it.second == cfg.navApp }
        spNav.setSelection(if (nav >= 0) nav else 0)
        etJarvisNumber.setText(cfg.jarvisNumber)
        etJarvisName.setText(cfg.jarvisName)
        etLogNumber.setText(cfg.logNumber)
        etLogName.setText(cfg.logName)
        cbReadJarvis.isChecked = cfg.readJarvis
        cbConversation.isChecked = cfg.conversationMode
        cbListenOnOpen.isChecked = cfg.listenOnOpen
        cbWebSearch.isChecked = cfg.webSearch
        cbWheel.isChecked = cfg.wheelWake
        cbBargeIn.isChecked = cfg.bargeIn
        cbLive.isChecked = cfg.liveMode
        spSensitivity.setSelection(VoiceGate.LEVELS.indexOfFirst { it.first == cfg.sensitivity }.coerceAtLeast(0))
        etWakeKeys.setText(cfg.wakeKeyCodes)
        fillRoutine()
    }

    // ---------- v78: resumo da semana, manutenção e saída de casa ----------

    private val dateFmt get() = java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale("pt", "BR"))

    private fun fillRoutine() {
        cbWeekly.isChecked = cfg.weeklyOn
        cbMaintWarn.isChecked = cfg.maintWarn
        // v85: o que foi mostrado, para salvar só o que você mudou (uma mudança pela voz com esta tela aberta não é desfeita)
        maintShown.clear()
        etReviewKm.setText(cfg.maintKm(Manutencao.REVISAO)?.toString() ?: "")
        etReviewDate.setText(cfg.maintAt(Manutencao.REVISAO)?.let { dateFmt.format(java.util.Date(it)) } ?: "")
        etOilKm.setText(cfg.maintKm(Manutencao.OLEO)?.toString() ?: "")
        etOilDate.setText(cfg.maintAt(Manutencao.OLEO)?.let { dateFmt.format(java.util.Date(it)) } ?: "")
        etOilEvery.setText(cfg.oilEveryKm.toString())
        etRotationKm.setText(cfg.maintKm(Manutencao.RODIZIO)?.toString() ?: "")
        for (f in listOf(etReviewKm, etReviewDate, etOilKm, etOilDate, etRotationKm)) maintShown[f.id] = f.text.toString()
        etRotationEvery.setText(cfg.rotationEveryKm.toString())
        cbDepart.isChecked = cfg.departOn
        etDepartFrom.setText(cfg.departFrom)
        etDepartTo.setText(cfg.departTo)
        cbDepartWeekdays.isChecked = cfg.departWeekdays
        cbDepartJarvis.isChecked = cfg.departJarvis
        etDepartJarvisText.setText(cfg.departJarvisText)
        cbDepartRoute.isChecked = cfg.departRoute
        workShownText = workShown()
        etWork.setText(workShownText)
        showRoutine()
        showLimitMap(0)
    }

    /** v82: como está o mapa de velocidades guardado; [repeat] = quantas vezes atualizar de 2 em 2 s (baixando). */
    private fun showLimitMap(repeat: Int) {
        val tv = findViewById<TextView>(R.id.tvLimitMap) ?: return
        tv.text = try { MapaLimites.status(this) } catch (e: Exception) { "" }
        if (repeat > 0) tv.postDelayed({ if (!isFinishing) showLimitMap(repeat - 1) }, 2_000)
    }

    /** O trabalho no campo: o endereço achado no mapa ou as coordenadas. */
    private fun workShown(): String {
        val name = cfg.workName
        if (cfg.work() == null) return ""
        return if (name.isBlank() || name == "coordenadas" || name.startsWith("posição salva")) cfg.workText else name
    }

    private fun showRoutine(extra: String? = null) {
        findViewById<TextView>(R.id.tvMaint)?.text = try { Manutencao.status(this) } catch (e: Exception) { "" }
        val work = if (cfg.work() == null) "Trabalho: não salvo (sem ele, a saída de casa não pergunta da rota)."
        else "Trabalho: salvo" + (cfg.workName.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") + "."
        findViewById<TextView>(R.id.tvDepart)?.text = listOfNotNull(work, extra).joinToString("\n")
    }

    /** A última de um item da manutenção: km (vazio = não sei) e data (vazio = não sei; inválida = mantém a anterior). */
    /** O texto de cada campo da manutenção quando a tela foi preenchida (id do campo -> texto). */
    private val maintShown = HashMap<Int, String>()

    private fun saveMaint(km: EditText, date: EditText?, item: String) {
        // a tela ainda não foi preenchida: nada a salvar
        if (maintShown.isEmpty()) return
        val oldK = cfg.maintKm(item)
        val oldD = cfg.maintAt(item)
        val kmChanged = maintShown[km.id] != km.text.toString()
        val dateChanged = date != null && maintShown[date.id] != date.text.toString()
        // v85: nada mudou na tela: não grava (mantém o que a voz tiver mudado nesse meio tempo)
        if (!kmChanged && !dateChanged) return
        val digits = km.text.toString().filter { it.isDigit() }
        val k = when {
            !kmChanged -> oldK
            digits.isEmpty() -> null
            else -> digits.toIntOrNull()?.takeIf { it in 0..2_000_000 } ?: run {
                Toast.makeText(this, "A quilometragem de ${Manutencao.name(item)} não parece certa. Mantive a anterior.", Toast.LENGTH_LONG).show()
                oldK
            }
        }
        val text = date?.text?.toString()?.trim().orEmpty()
        val d = when {
            date == null || !dateChanged -> oldD
            text.isEmpty() -> null
            else -> Manutencao.parseDate(text) ?: run {
                Toast.makeText(this, "A data de ${Manutencao.name(item)} precisa ser dd/mm/aaaa. Mantive a anterior.", Toast.LENGTH_LONG).show()
                oldD
            }
        }
        if (k == oldK && d == oldD) return
        cfg.setMaint(item, k, d)
        Registro.i("configurações", "${Manutencao.name(item)}: a última com ${k?.let { CarState.num(it) + " km" } ?: "km não informado"}")
    }

    private fun saveRoutine() {
        cfg.weeklyOn = cbWeekly.isChecked
        cfg.maintWarn = cbMaintWarn.isChecked
        saveMaint(etReviewKm, etReviewDate, Manutencao.REVISAO)
        saveMaint(etOilKm, etOilDate, Manutencao.OLEO)
        saveMaint(etRotationKm, null, Manutencao.RODIZIO)
        etOilEvery.text.toString().filter { it.isDigit() }.toIntOrNull()?.let { cfg.oilEveryKm = it }
        etRotationEvery.text.toString().filter { it.isDigit() }.toIntOrNull()?.let { cfg.rotationEveryKm = it }
        cfg.departOn = cbDepart.isChecked
        cfg.departFrom = etDepartFrom.text.toString()
        cfg.departTo = etDepartTo.text.toString()
        cfg.departWeekdays = cbDepartWeekdays.isChecked
        cfg.departJarvis = cbDepartJarvis.isChecked
        cfg.departJarvisText = etDepartJarvisText.text.toString()
        cfg.departRoute = cbDepartRoute.isChecked
        saveWork()
    }

    /** O trabalho digitado: coordenadas valem já; um endereço é procurado no mapa (fora da tela). Nada disso vai para o registro. */
    private fun saveWork() {
        val text = etWork.text.toString().trim()
        if (text == workShownText) return
        workShownText = text
        if (text.isEmpty()) {
            cfg.clearWork()
            Registro.i("configurações", "trabalho apagado")
            showRoutine()
            return
        }
        val c = Config.parseCoordinates(text)
        if (c != null) {
            cfg.setWork(c.first, c.second, "coordenadas")
            Registro.i("configurações", "trabalho salvo por coordenadas")
            showRoutine()
            return
        }
        val app = applicationContext
        showRoutine("Procurando o endereço no mapa...")
        Thread({
            val place = try { Geo.lookup(text, CarLocation.recent()) } catch (e: Exception) { null }
            if (place != null) {
                Config(app).setWork(place.lat, place.lon, place.name)
                Registro.i("configurações", "trabalho salvo por endereço (achado no mapa)")
            } else {
                Registro.w("configurações", "o endereço do trabalho não foi achado no mapa")
            }
            runOnUiThread {
                try {
                    showRoutine(
                        if (place != null) "Achei no mapa: ${place.name}. Confira se é o lugar certo."
                        else "Não achei esse endereço no mapa. Tente com a cidade, ou toque em Usar a posição atual estando lá.",
                    )
                } catch (e: Exception) { }
            }
        }, "trabalho-no-mapa").start()
    }

    /** Salva a posição atual do carro como o trabalho. */
    private fun saveWorkHere() {
        save()
        showRoutine("Pegando a posição do carro (até 10 segundos)...")
        lifecycleScope.launch {
            val fix = withContext(Dispatchers.IO) {
                try { CarLocation.fix(applicationContext, 10_000, freshMs = 20_000) } catch (e: Throwable) { null }
            }
            if (fix == null) {
                showRoutine("Não consegui a posição do carro (${cfg.lastLocation}).")
                return@launch
            }
            val acc = Math.round(fix.accuracy)
            cfg.setWork(fix.lat, fix.lon, "posição salva em " + dateFmt.format(java.util.Date()))
            workShownText = workShown()
            etWork.setText(workShownText)
            Registro.i("configurações", "trabalho salvo pela posição do carro (precisão $acc m)")
            showRoutine("Trabalho salvo pela posição do carro" + (if (acc > 0) " (precisão de uns $acc m)." else ".") +
                if (acc > 150) " A precisão está fraca: se puder, espere o GPS firmar e toque de novo." else "")
        }
    }

    /** Manda o resumo da semana agora (o mesmo do domingo). */
    private fun sendWeekly() {
        save()
        if (!LogShare.configured(this)) {
            tvResult.text = "Coloque o seu número do WhatsApp em Acessos e registro (o resumo vai para ele)."
            return
        }
        tvResult.text = "Mandando o resumo da semana pelo WhatsApp..."
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try { Semana.byVoice(applicationContext, send = true) } catch (e: Throwable) { "Não consegui: ${e.message}" }
            }
            tvResult.text = r
        }
    }

    /** Se ficou texto no quadro de colar, importa antes; senão os campos vazios apagariam o que foi colado. */
    private fun importPendingPaste() {
        val box = findViewById<EditText>(R.id.etPaste) ?: return
        if (box.text.isNullOrBlank()) return
        cfg.gatePinOk = !gatePinNeeded()
        if (cfg.importFields(box.text.toString()).isNotEmpty()) {
            box.setText("")
            fillFields()
            clearClipboard()
        }
        gateAreaNote().takeIf { it.isNotEmpty() }?.let { Toast.makeText(this, it.trim(), Toast.LENGTH_LONG).show() }
    }

    /** v106 (auditoria): o texto com as chaves não fica na área de transferência depois de importado. */
    private fun clearClipboard() {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            if (Build.VERSION.SDK_INT >= 28) cm.clearPrimaryClip() else cm.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (e: Exception) {
        }
    }

    /** O aviso de que a casa e o raio não mudaram pelo texto colado (com PIN, mudam só na tela). */
    private fun gateAreaNote(): String =
        if (cfg.gateAreaSkipped.isEmpty()) "" else " A casa e a distância do portão não mudaram pela importação: com o PIN cadastrado, mude na tela (o app pede o PIN)."

    /** Até quando o PIN digitado aqui vale para outras mudanças (5 minutos, pelo relógio desde que a central ligou). */
    private var pinOkUntil = 0L

    /** v106: mudar a casa, a distância ou o PIN pede o PIN atual (se houver um cadastrado e não digitado há pouco). */
    private fun gatePinNeeded(): Boolean = cfg.hasGatePin() && SystemClock.elapsedRealtime() >= pinOkUntil

    /**
     * v106 (auditoria): quem pegar a central por uns segundos não tira a trava de distância do portão. Com PIN cadastrado,
     * [apply] só roda com o PIN certo (3 erros bloqueiam por 5 minutos, como o liberar de longe); senão roda [onDenied].
     */
    private fun withGatePin(what: String, onDenied: () -> Unit, apply: () -> Unit) {
        if (!gatePinNeeded()) {
            apply()
            return
        }
        val lock = Portao.pinLockLeftMs(cfg)
        if (lock > 0L) {
            Toast.makeText(this, "PIN bloqueado por erros por mais ${Portao.waitText(lock)}: $what não mudou.", Toast.LENGTH_LONG).show()
            onDenied()
            return
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN do portão"
        }
        var answered = false
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("PIN do portão")
            .setMessage("Para mudar $what, digite o PIN do portão.")
            .setView(input)
            .setPositiveButton("Confirmar") { _, _ ->
                answered = true
                // v117 (auditoria SEG2-03): a mesma conta de erros do liberar de longe ([Portao.checkPin])
                val r = Portao.checkPin(cfg, input.text.toString(), "mudar $what")
                if (r.ok) {
                    pinOkUntil = SystemClock.elapsedRealtime() + 5 * 60_000L
                    apply()
                } else {
                    Toast.makeText(this, "${r.say} ${what.replaceFirstChar { it.uppercase() }} não mudou.", Toast.LENGTH_LONG).show()
                    onDenied()
                }
            }
            .setNegativeButton("Cancelar") { _, _ -> answered = true; onDenied() }
            .setOnDismissListener { if (!answered) onDenied() }
            .show()
    }

    private fun save() {
        importPendingPaste()
        cfg.anthropicKey = etKey.text.toString()
        cfg.model = etModel.text.toString()
        cfg.tuyaBaseUrl = Config.REGIONS[spRegion.selectedItemPosition.coerceAtLeast(0)].second
        cfg.tuyaClientId = etClientId.text.toString()
        cfg.tuyaSecret = etSecret.text.toString()
        cfg.tomtomKey = etTomtom.text.toString()
        cfg.gateDeviceId = etGateId.text.toString()
        cfg.gateCode = etGateCode.text.toString()
        saveHome()
        cfg.gateAskOnArrival = cbGateArrival.isChecked
        cfg.gateWarnOnLeave = cbGateLeave.isChecked
        cfg.gateFlash = cbGateFlash.isChecked
        cfg.gateAskReverse = cbGateAskReverse.isChecked
        cfg.gateAskDrive = cbGateAskDrive.isChecked
        cfg.gateFlashYes = cbGateFlashYes.isChecked
        cfg.flashOpens = cbFlashOpens.isChecked
        etGateArrive.text.toString().filter { it.isDigit() }.toIntOrNull()?.let { cfg.gateArriveM = it }
        savePin()
        cfg.carEnabled = cbCarEnabled.isChecked
        cfg.carWarnOff = cbCarWarnOff.isChecked
        cfg.accCapture = cbAccCapture.isChecked
        cfg.warnFuel = cbWarnFuel.isChecked
        cfg.fuelPrice = etFuelPrice.text.toString().let { t -> if (t.isBlank() || Viagem.price(t) != null) t else cfg.fuelPrice }
        cfg.tyreMinPsi = etTyreMin.text.toString().trim().let { t -> if (t.isBlank() || t.toIntOrNull()?.let { it in 10..80 } == true) t else cfg.tyreMinPsi }
        // v100: o placar da economia, o posto no caminho e a abertura
        cfg.kwhPrice = etKwhPrice.text.toString().let { t -> if (t.isBlank() || Placar.kwhOf(t) != null) t else cfg.kwhPrice }
        cfg.sedanKmL = etSedanKmL.text.toString().let { t ->
            if (t.isBlank()) "13" else if (Viagem.price(t)?.let { it in 5.0..30.0 } == true) t else cfg.sedanKmL
        }
        cfg.warnRoute = cbWarnRoute.isChecked
        cfg.introOn = cbIntro.isChecked
        saveFb()
        cfg.warnTyres = cbWarnTyres.isChecked
        cfg.beepOnHeard = cbBeep.isChecked
        cfg.beepOnMic = cbBeepMic.isChecked
        cfg.logPrivate = cbLogPrivate.isChecked
        val bubbleBefore = cfg.carBubble
        cfg.carBubble = cbCarBubble.isChecked
        if (bubbleBefore != cfg.carBubble) CarBubble.apply(this)
        cfg.lightsText = etLights.text.toString()
        cfg.navApp = Config.NAV_APPS[spNav.selectedItemPosition.coerceAtLeast(0)].second
        cfg.jarvisName = etJarvisName.text.toString()
        cfg.logName = etLogName.text.toString()
        saveNumbers()
        cfg.readJarvis = cbReadJarvis.isChecked
        cfg.conversationMode = cbConversation.isChecked
        cfg.listenOnOpen = cbListenOnOpen.isChecked
        cfg.webSearch = cbWebSearch.isChecked
        cfg.wheelWake = cbWheel.isChecked
        cfg.bargeIn = cbBargeIn.isChecked
        cfg.liveMode = cbLive.isChecked
        cfg.sensitivity = VoiceGate.LEVELS[spSensitivity.selectedItemPosition.coerceAtLeast(0)].first
        cfg.wakeKeyCodes = etWakeKeys.text.toString()
        saveRoutine()
    }

    // ---------- v101: o app do celular ----------

    /** O endereço, a chave e o e-mail do Firebase (a senha nunca é guardada). */
    private fun saveFb() {
        // v102: o endereço vale como for colado (até o link do console); o campo mostra o endereço que vai ser usado
        val url = com.wesley.nuvem.Firebase.normalizeUrl(etFbUrl.text.toString())
        cfg.fbUrl = url
        if (etFbUrl.text.toString() != url) etFbUrl.setText(url)
        cfg.fbKey = etFbKey.text.toString().replace(Regex("\\s+"), "")
        saveCamera()
        cfg.fbEmail = etFbEmail.text.toString().trim()
    }

    private fun showFbStatus() {
        tvFbStatus.text = if (Celular.configured(cfg)) "Conectado (${cfg.fbEmail}). Último: ${cfg.fbStatus}." else "Não conectado. ${cfg.fbStatus.replaceFirstChar { it.uppercase() }}."
    }

    /** Conectar: entra no Firebase com o e-mail e a senha e manda o primeiro estado. */
    private fun connectPhone() {
        saveFb()
        val email = cfg.fbEmail
        val password = etFbPassword.text.toString()
        tvFbStatus.text = "Conectando..."
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                try { Celular.connect(applicationContext, email, password) } catch (e: Throwable) { "Não conectou: ${e.javaClass.simpleName}." }
            }
            // a senha sai da tela (não fica guardada em lugar nenhum); o endereço pode ter sido corrigido pelo banco
            etFbPassword.setText("")
            etFbUrl.setText(cfg.fbUrl)
            tvFbStatus.text = out
            Toast.makeText(this@SettingsActivity, out, Toast.LENGTH_LONG).show()
        }
    }

    /** Coordenadas de casa e distância máxima (vazio = sem limite). */
    private fun saveHome() {
        val before = cfg.homeText to cfg.homeRadius
        val text = etHome.text.toString().trim()
        val radius = etHomeRadius.text.toString().filter { it.isDigit() }.toIntOrNull()
        // v106: só pede o PIN se a casa ou a distância mudaram de verdade
        val changed = text != cfg.homeText || (radius != null && radius.coerceIn(Config.MIN_RADIUS, Config.MAX_RADIUS) != cfg.homeRadius)
        if (!changed) return
        withGatePin("a casa ou a distância do portão", onDenied = {
            etHome.setText(cfg.homeText)
            etHomeRadius.setText(cfg.homeRadius.toString())
        }) { applyHome(before, text, radius) }
    }

    private fun applyHome(before: Pair<String, Int>, text: String, radius: Int?) {
        if (text.isEmpty()) {
            cfg.clearHome()
        } else {
            val c = Config.parseCoordinates(text)
            if (c != null) {
                cfg.setHome(c.first, c.second)
            } else {
                Toast.makeText(this, "A coordenada de casa precisa ser latitude, longitude (ex.: copiada do Google Maps). Mantive a anterior.", Toast.LENGTH_LONG).show()
                etHome.setText(cfg.homeText)
            }
        }
        radius?.let { cfg.homeRadius = it }
        etHomeRadius.setText(cfg.homeRadius.toString())
        val after = cfg.homeText to cfg.homeRadius
        if (after != before) {
            Registro.i("configurações", "casa " + (if (after.first.isBlank()) "apagada (o portão fica travado, só com o liberar de longe)" else "salva, limite de ${after.second} m"))
        }
    }

    private fun testTuya() {
        save()
        tvResult.text = "Testando conexão com a Tuya..."
        val client = TuyaClient(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret)
        lifecycleScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { client.testConnection() }
                "Conexão com a Tuya OK."
            } catch (e: Exception) {
                "Falhou: ${e.message}"
            }
            Registro.i("configurações", "Testar Tuya: $msg")
            tvResult.text = msg
        }
    }
}
