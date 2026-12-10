package com.wesley.carhome

import android.content.Intent
import android.os.Bundle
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

    private lateinit var cfg: Config
    private lateinit var etKey: EditText
    private lateinit var etModel: EditText
    private lateinit var spRegion: Spinner
    private lateinit var etClientId: EditText
    private lateinit var etSecret: EditText
    private lateinit var etGateId: EditText
    private lateinit var etGateCode: EditText
    private lateinit var etLights: EditText
    private lateinit var spNav: Spinner
    private lateinit var etJarvisNumber: EditText
    private lateinit var etJarvisName: EditText
    private lateinit var cbReadJarvis: CheckBox
    private lateinit var cbConversation: CheckBox
    private lateinit var cbListenOnOpen: CheckBox
    private lateinit var cbWebSearch: CheckBox
    private lateinit var tvJarvisStatus: TextView
    private lateinit var tvResult: TextView
    private var voice: Voice? = null

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                val n = cfg.importText(text)
                fillFields()
                tvResult.text = "Importados $n campos do arquivo."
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
        etGateId = findViewById(R.id.etGateId)
        etGateCode = findViewById(R.id.etGateCode)
        etLights = findViewById(R.id.etLights)
        spNav = findViewById(R.id.spNav)
        etJarvisNumber = findViewById(R.id.etJarvisNumber)
        etJarvisName = findViewById(R.id.etJarvisName)
        cbReadJarvis = findViewById(R.id.cbReadJarvis)
        cbConversation = findViewById(R.id.cbConversation)
        cbListenOnOpen = findViewById(R.id.cbListenOnOpen)
        cbWebSearch = findViewById(R.id.cbWebSearch)
        tvJarvisStatus = findViewById(R.id.tvJarvisStatus)
        tvResult = findViewById(R.id.tvResult)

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
            val n = cfg.importText(box.text.toString())
            if (n > 0) {
                box.setText("")
                fillFields()
            }
            tvResult.text = if (n > 0) "Importados $n campos do texto colado." else "Não achei nenhum campo no texto colado."
        }
        findViewById<Button>(R.id.btnDiagnostic).setOnClickListener {
            startActivity(Intent(this, DiagnosticActivity::class.java))
        }
        findViewById<Button>(R.id.btnAdbGrant).setOnClickListener { grantByAdb() }
        val tvVoice = findViewById<TextView>(R.id.tvVoice)
        voice = Voice(this, onState = { _, info -> tvVoice.text = info })
        findViewById<Button>(R.id.btnVoiceTest).setOnClickListener {
            val ok = voice?.speak("Olá! A voz do Casa no Carro está funcionando.", "teste", flush = true) == true
            tvVoice.text = if (ok) (voice?.info ?: "") + " Se você não ouviu nada, aumente o volume de mídia." else (voice?.info ?: "Sem voz.")
        }
        findViewById<Button>(R.id.btnVoiceInstall).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://f-droid.org/pt_BR/packages/com.github.olga_yakovleva.rhvoice.android/")))
            } catch (e: Exception) {
                tvVoice.text = "Abra no navegador: f-droid.org e procure por RHVoice."
            }
        }
        findViewById<Button>(R.id.btnNotifAccess).setOnClickListener {
            openSystemScreen(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            openSystemScreen(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }
    }

    override fun onResume() {
        super.onResume()
        updateJarvisStatus()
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
            kotlinx.coroutines.delay(1500)
            updateJarvisStatus()
            tvResult.text = msg + "\n" + tvJarvisStatus.text
        }
    }

    private fun updateJarvisStatus() {
        val read = if (JarvisListener.isEnabled(this)) "liberada" else "NÃO liberada"
        val send = if (WhatsAppSender.isEnabled(this)) "liberado" else "NÃO liberado"
        tvJarvisStatus.text = "Leitura das respostas: $read  ·  Envio automático: $send\nÚltimo evento: ${cfg.lastJarvisEvent}"
    }

    private fun openSystemScreen(action: String) {
        save()
        try {
            startActivity(Intent(action))
        } catch (e: Exception) {
            tvResult.text = "A central não abriu essa tela. Veja no LEIA-ME como liberar pelo ADB."
        }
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
        etGateId.setText(cfg.gateDeviceId)
        etGateCode.setText(cfg.gateCode)
        etLights.setText(cfg.lightsText)
        val nav = Config.NAV_APPS.indexOfFirst { it.second == cfg.navApp }
        spNav.setSelection(if (nav >= 0) nav else 0)
        etJarvisNumber.setText(cfg.jarvisNumber)
        etJarvisName.setText(cfg.jarvisName)
        cbReadJarvis.isChecked = cfg.readJarvis
        cbConversation.isChecked = cfg.conversationMode
        cbListenOnOpen.isChecked = cfg.listenOnOpen
        cbWebSearch.isChecked = cfg.webSearch
    }

    private fun save() {
        cfg.anthropicKey = etKey.text.toString()
        cfg.model = etModel.text.toString()
        cfg.tuyaBaseUrl = Config.REGIONS[spRegion.selectedItemPosition.coerceAtLeast(0)].second
        cfg.tuyaClientId = etClientId.text.toString()
        cfg.tuyaSecret = etSecret.text.toString()
        cfg.gateDeviceId = etGateId.text.toString()
        cfg.gateCode = etGateCode.text.toString()
        cfg.lightsText = etLights.text.toString()
        cfg.navApp = Config.NAV_APPS[spNav.selectedItemPosition.coerceAtLeast(0)].second
        cfg.jarvisNumber = etJarvisNumber.text.toString()
        cfg.jarvisName = etJarvisName.text.toString()
        cfg.readJarvis = cbReadJarvis.isChecked
        cfg.conversationMode = cbConversation.isChecked
        cfg.listenOnOpen = cbListenOnOpen.isChecked
        cfg.webSearch = cbWebSearch.isChecked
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
            tvResult.text = msg
        }
    }
}
