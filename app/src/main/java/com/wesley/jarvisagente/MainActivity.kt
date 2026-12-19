package com.wesley.jarvisagente

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Tela de configuração: chave da API, modelo e permissões. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var statusAcc: TextView
    private lateinit var statusMic: TextView
    private lateinit var statusKey: TextView

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JLog.init(this)
        prefs = Prefs(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(28f), dp(20f), dp(40f))
        }
        fun h(t: String) = TextView(this).apply {
            text = t; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(22f), 0, dp(6f))
        }
        fun p(t: String) = TextView(this).apply { text = t; textSize = 14f; setPadding(0, dp(2f), 0, dp(6f)) }
        fun b(t: String, onClick: () -> Unit) = Button(this).apply { text = t; setOnClickListener { onClick() } }

        col.addView(TextView(this).apply {
            text = "Jarvis Agente"; textSize = 26f; setTypeface(typeface, Typeface.BOLD)
        })
        col.addView(p("Toque uma vez na bolha: o Jarvis fica ouvindo direto e você vai falando os comandos, um atrás do outro. Ações são feitas em silêncio; perguntas ele responde em voz. Para desligar a escuta: toque de novo na bolha ou diga \"parar\"."))

        // 1. Status
        col.addView(h("Situação"))
        statusAcc = p(""); statusMic = p(""); statusKey = p("")
        col.addView(statusAcc); col.addView(statusMic); col.addView(statusKey)

        // 2. Chave
        col.addView(h("1. Chave da API da Anthropic"))
        col.addView(p("Fica guardada só neste aparelho. Crie em console.anthropic.com → API Keys."))
        val keyField = EditText(this).apply {
            hint = "sk-ant-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (prefs.apiKey.isNotEmpty()) setText(prefs.apiKey)
        }
        col.addView(keyField)
        val modelField = EditText(this).apply {
            hint = "modelo"
            setText(prefs.model)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        col.addView(p("Modelo (sonnet = equilíbrio; haiku = mais rápido e barato; opus = mais esperto):"))
        col.addView(modelField)
        col.addView(p("Esforço do modelo: low = responde mais rápido (recomendado para comandos de voz); medium/high = pensa mais em tarefas difíceis."))
        val effortGroup = android.widget.RadioGroup(this).apply { orientation = android.widget.RadioGroup.HORIZONTAL }
        val effortButtons = listOf("low", "medium", "high").associateWith { e ->
            android.widget.RadioButton(this).apply { id = android.view.View.generateViewId(); text = e }.also { effortGroup.addView(it) }
        }
        effortButtons[prefs.effort]?.let { effortGroup.check(it.id) }
        col.addView(effortGroup)
        col.addView(p("Modelo rápido da triagem (responde perguntas gerais na hora; deixe vazio para desligar):"))
        val fastField = EditText(this).apply { hint = "claude-haiku-5-5"; setText(prefs.fastModel); inputType = InputType.TYPE_CLASS_TEXT }
        col.addView(fastField)
        val speakBox = CheckBox(this).apply { text = "Responder perguntas em voz alta"; isChecked = prefs.speak }
        val confirmBox = CheckBox(this).apply { text = "Confirmar por voz antes de enviar, postar, comprar ou apagar"; isChecked = prefs.confirmSensitive }
        col.addView(speakBox); col.addView(confirmBox)
        col.addView(b("Salvar") {
            prefs.apiKey = keyField.text.toString()
            prefs.model = modelField.text.toString()
            prefs.fastModel = fastField.text.toString()
            effortButtons.entries.firstOrNull { it.value.id == effortGroup.checkedRadioButtonId }?.let { prefs.effort = it.key }
            prefs.speak = speakBox.isChecked
            prefs.confirmSensitive = confirmBox.isChecked
            Toast.makeText(this, "Salvo", Toast.LENGTH_SHORT).show()
            refresh()
        })
        col.addView(b("Testar chave") {
            prefs.apiKey = keyField.text.toString(); prefs.model = modelField.text.toString()
            testKey()
        })

        // 3. Permissões
        col.addView(h("Voz em tempo real (opcional)"))
        col.addView(p("Conversa natural com o Gemini Live: você fala e interrompe como numa ligação. O Gemini só cuida da voz; as ações no aparelho continuam com o Claude. Precisa de uma chave do Google AI Studio (aistudio.google.com → Get API key). Sem ela, o app usa a voz do próprio aparelho."))
        val modeGroup = android.widget.RadioGroup(this)
        val rbClassic = android.widget.RadioButton(this).apply { id = android.view.View.generateViewId(); text = "Voz do aparelho (padrão, sem custo extra)" }
        val rbGemini = android.widget.RadioButton(this).apply { id = android.view.View.generateViewId(); text = "Voz em tempo real (Gemini Live)" }
        modeGroup.addView(rbClassic); modeGroup.addView(rbGemini)
        modeGroup.check(if (prefs.voiceMode == "gemini") rbGemini.id else rbClassic.id)
        col.addView(modeGroup)
        val gKey = EditText(this).apply {
            hint = "chave do Gemini (AIza…)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (prefs.geminiKey.isNotEmpty()) setText(prefs.geminiKey)
        }
        val gModel = EditText(this).apply { hint = "modelo"; setText(prefs.geminiModel); inputType = InputType.TYPE_CLASS_TEXT }
        col.addView(gKey); col.addView(p("Modelo do Gemini Live:")); col.addView(gModel)
        val gStatus = p("")
        col.addView(b("Salvar voz") {
            prefs.voiceMode = if (modeGroup.checkedRadioButtonId == rbGemini.id) "gemini" else "classico"
            prefs.geminiKey = gKey.text.toString(); prefs.geminiModel = gModel.text.toString()
            Toast.makeText(this, "Salvo. Vale na próxima vez que ligar a escuta.", Toast.LENGTH_LONG).show()
        })
        col.addView(b("Testar Gemini") {
            prefs.geminiKey = gKey.text.toString(); prefs.geminiModel = gModel.text.toString()
            if (prefs.geminiKey.isBlank()) { gStatus.text = "Cole a chave do Gemini primeiro."; return@b }
            gStatus.text = "Testando…"
            Thread { val r = GeminiLive.test(prefs); runOnUiThread { gStatus.text = r } }.start()
        })
        col.addView(gStatus)

        col.addView(h("2. Microfone e notificação"))
        col.addView(p("A notificação \"Jarvis ouvindo\" aparece enquanto a escuta estiver ligada."))
        col.addView(b("Permitir microfone e notificação") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1) })

        col.addView(h("3. Ativar o agente (Acessibilidade)"))
        col.addView(p("Em Acessibilidade → Apps instalados → Jarvis Agente → ativar.\n\nSe aparecer \"Configuração restrita\": volte, abra Informações do app (botão abaixo) → menu ⋮ no canto → \"Permitir configurações restritas\", e tente de novo."))
        col.addView(b("Abrir Acessibilidade") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        col.addView(b("Informações do app") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })

        col.addView(h("Comandos instantâneos (sem IA)"))
        col.addView(p("Mais de 100 comandos rodam no próprio aparelho, em milissegundos e sem custo (o resto vai para o Claude). Alguns precisam de permissão:"))
        col.addView(b("Permitir contatos, ligar e atender chamadas") {
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS), 2)
        })
        col.addView(b("Permitir mudar brilho e rotação") {
            try { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)) }
        })
        col.addView(b("Permitir modo silencioso e Não perturbe") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        })
        col.addView(b("Ver lista de comandos") {
            android.app.AlertDialog.Builder(this).setTitle("O que o Jarvis faz na hora")
                .setMessage(CommandParser.HELP).setPositiveButton("OK", null).show()
        })
        col.addView(p("Atalhos: o ícone \"Jarvis Ouvir\" liga e desliga a escuta. Para usar a tecla lateral: Configurações → Recursos avançados → Tecla lateral → Pressionar duas vezes → Abrir app → Jarvis Ouvir. Toque longo na bolha abre uma caixa para digitar o comando; toque simples liga/desliga a escuta."))

        col.addView(h("4. Testar sem voz"))
        val testField = EditText(this).apply { hint = "ex.: abra o relógio e mostre o relógio mundial" }
        col.addView(testField)
        col.addView(b("Executar") {
            val svc = AgentService.instance
            if (svc == null) { Toast.makeText(this, "Ative o agente na Acessibilidade primeiro", Toast.LENGTH_LONG).show(); return@b }
            val t = testField.text.toString().trim()
            if (t.isEmpty()) return@b
            moveTaskToBack(true)
            svc.runCommand(t)
        })

        col.addView(h("5. Log (para mandar ao Claude)"))
        col.addView(p("Registra comandos, chamadas da API, erros de voz e falhas. A chave nunca aparece no log."))
        val logView = TextView(this).apply {
            textSize = 11f; typeface = Typeface.MONOSPACE
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            setBackgroundColor(Color.rgb(20, 24, 32)); setTextColor(Color.rgb(200, 220, 230))
            setTextIsSelectable(true)
        }
        fun showLog() { logView.text = JLog.export(this, 6000) }
        col.addView(b("Ver final do log") { showLog() })
        col.addView(b("Copiar log") {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Log Jarvis", JLog.export(this)))
            Toast.makeText(this, "Log copiado. Cole na conversa com o Claude.", Toast.LENGTH_LONG).show()
        })
        col.addView(b("Compartilhar log (arquivo)") { shareLog() })
        col.addView(b("Limpar log") { JLog.clear(); showLog() })
        col.addView(logView)

        col.addView(h("Dicas"))
        col.addView(p("• Locais (sem internet): abrir app pelo nome, voltar, tela inicial, recentes, notificações, lanterna, volume, print, rolar, que horas são.\n• Pelo Claude: tudo o que envolve ler a tela, vários passos ou perguntas (\"pesquise no Maps restaurantes perto de mim\", \"qual prato você recomenda?\", \"mostre onde fica o NFC\").\n• Diga \"parar\" para interromper o que ele está fazendo; diga \"parar\" de novo, \"tchau\" ou toque na bolha para desligar a escuta.\n• Desliga sozinho depois de 5 minutos sem comandos."))

        setContentView(ScrollView(this).apply {
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    override fun onResume() { super.onResume(); refresh() }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun accessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, AgentService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    private fun refresh() {
        fun mark(ok: Boolean, t: String, v: TextView) {
            v.text = (if (ok) "✅ " else "⚠️ ") + t
            v.setTextColor(if (ok) Color.rgb(102, 187, 106) else Color.rgb(255, 167, 38))
        }
        mark(accessibilityOn(), if (accessibilityOn()) "Agente ativo (bolha na tela)" else "Agente desativado — ative na Acessibilidade", statusAcc)
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        mark(mic, if (mic) "Microfone liberado" else "Microfone não liberado", statusMic)
        val key = prefs.apiKey.isNotBlank()
        mark(key, if (key) "Chave configurada (${prefs.model})" else "Sem chave — só comandos locais", statusKey)
    }

    private fun shareLog() {
        try {
            val f = java.io.File(cacheDir, "jarvis-log-envio.txt")
            f.writeText(JLog.export(this, 200_000))
            val uri = android.net.Uri.parse("content://${packageName}.log/jarvis-log.txt")
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Log Jarvis Agente")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "Enviar log"))
        } catch (e: Exception) {
            JLog.e("LOG", "Falha ao compartilhar", e)
            val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, JLog.export(this@MainActivity, 60_000)) }
            startActivity(Intent.createChooser(i, "Enviar log"))
        }
    }

    private fun testKey() {
        statusKey.text = "Testando…"
        Thread {
            val msg = try {
                val body = JSONObject().put("model", prefs.model).put("max_tokens", 20)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Diga só: ok")))
                val c = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; doOutput = true; connectTimeout = 15000; readTimeout = 30000
                    setRequestProperty("content-type", "application/json")
                    setRequestProperty("x-api-key", prefs.apiKey)
                    setRequestProperty("anthropic-version", "2023-06-01")
                }
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
                c.disconnect()
                when (code) {
                    in 200..299 -> "✅ Chave funcionando com ${prefs.model}"
                    401 -> "❌ Chave inválida"
                    404 -> "❌ Modelo \"${prefs.model}\" não encontrado"
                    else -> "❌ Erro $code: " + (try { JSONObject(txt).getJSONObject("error").getString("message") } catch (_: Exception) { txt.take(300) })
                }
            } catch (e: Exception) { "❌ Sem conexão: ${e.javaClass.simpleName}" }
            JLog.i("TESTE", "Testar chave: $msg")
            runOnUiThread { statusKey.text = msg }
        }.start()
    }
}
