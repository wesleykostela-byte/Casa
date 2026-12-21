package com.wesley.jarvisagente

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Tela do app: primeira configuração passo a passo (✓/✗), chave e modelo, voz, atalhos, histórico,
 * diagnóstico/autoteste e log. Sem AndroidX: insets tratados à mão (Android 15+ desenha de borda a borda).
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var scroll: ScrollView
    private lateinit var faltaBox: TextView
    private lateinit var statusKey: TextView
    private lateinit var keyField: EditText
    private lateinit var macrosBox: LinearLayout
    private lateinit var historyView: TextView
    private lateinit var diagOut: TextView
    private val steps = ArrayList<Step>()
    @Volatile private var diagRunning = false
    private var ultimoRelatorio = ""

    /** Um passo da primeira configuração. */
    private class Step(
        val nome: String,
        val obrigatorio: Boolean,
        val title: TextView,
        val body: TextView,
        val check: () -> Pair<Boolean, String>,
    )

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
    private val verde = Color.rgb(102, 187, 106)
    private val laranja = Color.rgb(255, 167, 38)
    private val vermelho = Color.rgb(239, 83, 80)

    // ---------- helpers de layout ----------

    private fun h(t: String) = TextView(this).apply {
        text = t; textSize = 19f; setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(26f), 0, dp(6f))
    }
    private fun p(t: String, size: Float = 14f) = TextView(this).apply { text = t; textSize = size; setPadding(0, dp(2f), 0, dp(6f)) }
    private fun b(t: String, onClick: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; setOnClickListener { onClick() } }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun card(bg: Int = Color.argb(40, 79, 195, 247)) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        background = GradientDrawable().apply { cornerRadius = dp(14f).toFloat(); setColor(bg) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) }
    }
    private fun safeStart(vararg intents: Intent) {
        for (i in intents) { try { startActivity(i); return } catch (_: Exception) {} }
        toast("Não consegui abrir essa tela neste aparelho.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JLog.init(this)
        prefs = Prefs(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(16f), dp(20f), dp(40f))
        }

        val versao = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        col.addView(TextView(this).apply { text = "Jarvis Agente"; textSize = 26f; setTypeface(typeface, Typeface.BOLD) })
        col.addView(p("v$versao — toque uma vez na bolha e vá falando os comandos, um atrás do outro. Ações são feitas em silêncio; " +
                "perguntas ele responde em voz. Para desligar: toque de novo na bolha ou diga \"parar\"."))

        // ---------- primeira configuração ----------
        col.addView(h("Primeiros passos"))
        faltaBox = p("", 16f).apply { setPadding(dp(14f), dp(12f), dp(14f), dp(12f)); setTypeface(typeface, Typeface.BOLD) }
        col.addView(faltaBox)

        addStep(col, "Ligar o agente (Acessibilidade)", true,
            "É o que deixa o Jarvis ver a tela, tocar e rolar. Toque em \"Abrir\", procure Jarvis Agente e ligue.\n" +
                    "Se aparecer \"Configuração restrita\" (app instalado por arquivo): volte, toque em \"Liberar configuração restrita\" → " +
                    "menu ⋮ no canto de cima → \"Permitir configurações restritas\" → confirme com a digital/PIN, e ligue de novo.",
            listOf(
                "Abrir a Acessibilidade" to { safeStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                "Ir direto à página do Jarvis" to { abrirAcessibilidade() },
                "Liberar configuração restrita" to { safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
            )) {
            val on = Diagnostico.accessibilityEnabled(this)
            val run = AgentService.instance != null
            when {
                on && run -> true to "ligado — a bolha está na tela"
                on -> false to "ligado nas Configurações, mas não está rodando: desligue e ligue de novo"
                else -> false to "desligado"
            }
        }
        addStep(col, "Microfone", true, "Para o Jarvis ouvir os comandos.",
            listOf("Permitir microfone e notificação" to { pedirMicNotif() })) {
            val ok = granted(Manifest.permission.RECORD_AUDIO)
            ok to (if (ok) "liberado" else "não liberado")
        }
        addStep(col, "Chave da Anthropic (inteligência)", true,
            "Sem a chave só funcionam os comandos simples (voltar, rolar, abrir app, volume...). Cole a chave na seção \"Inteligência\" abaixo, toque em Salvar e em Testar.",
            listOf("Ir para a chave" to { scroll.post { scroll.smoothScrollTo(0, keyField.top); keyField.requestFocus() } })) {
            val k = prefs.apiKey
            val teste = getSharedPreferences(SETUP, Context.MODE_PRIVATE).getString("key_test", null)
            when {
                k.isBlank() -> false to "não configurada"
                teste == "falhou" -> false to "configurada, mas o último teste falhou — toque em Testar"
                teste == "ok" -> true to "configurada e testada"
                else -> true to "configurada (toque em Testar para conferir)"
            }
        }
        addStep(col, "Notificação \"Jarvis ouvindo\" (recomendado)", false,
            "Mostra quando o microfone está ligado e tem o botão Parar.",
            listOf("Permitir notificação" to { pedirMicNotif() }, "Abrir notificações do app" to {
                safeStart(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            })) {
            val nm = getSystemService(NotificationManager::class.java)
            val ok = (Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)) && nm.areNotificationsEnabled()
            ok to (if (ok) "liberada" else "bloqueada")
        }
        addStep(col, "Bateria sem restrição (recomendado no Samsung)", false,
            "O One UI coloca apps \"em suspensão\" e pode desligar o Jarvis. Toque em \"Liberar bateria\" e escolha Permitir. " +
                    "Se ainda parar sozinho: Configurações → Bateria → Limites de uso em segundo plano → Apps que nunca entram em suspensão → + → Jarvis Agente.",
            listOf("Liberar bateria" to { liberarBateria() }, "Abrir bateria do app" to {
                safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            })) {
            val pm = getSystemService(PowerManager::class.java)
            val am = getSystemService(android.app.ActivityManager::class.java)
            when {
                am.isBackgroundRestricted -> false to "RESTRITA — o sistema pode parar o Jarvis"
                pm.isIgnoringBatteryOptimizations(packageName) -> true to "sem restrição"
                else -> false to "otimizada (padrão)"
            }
        }
        addStep(col, "Extras (opcional)", false,
            "Contatos e ligar: \"liga pro João\", \"manda mensagem pra Maria\". Brilho e rotação: \"brilho 50\". Não perturbe: \"modo silencioso\".",
            listOf(
                "Permitir contatos, ligar e atender" to {
                    requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS), 2)
                },
                "Permitir mudar brilho e rotação" to {
                    safeStart(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")), Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS))
                },
                "Permitir modo silencioso e Não perturbe" to { safeStart(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) },
            )) {
            val c = granted(Manifest.permission.READ_CONTACTS) && granted(Manifest.permission.CALL_PHONE)
            val w = Settings.System.canWrite(this)
            val d = getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
            (c && w && d) to listOf("contatos/ligar" to c, "brilho" to w, "não perturbe" to d).joinToString(", ") { (n, ok) -> n + if (ok) " ✓" else " ✗" }
        }

        // ---------- inteligência ----------
        col.addView(h("Inteligência (Claude)"))
        col.addView(p("Chave da API da Anthropic: fica guardada só neste aparelho. Crie em console.anthropic.com → API Keys."))
        keyField = EditText(this).apply {
            hint = "sk-ant-…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (prefs.apiKey.isNotEmpty()) setText(prefs.apiKey)
        }
        col.addView(keyField)
        col.addView(p("Modelo (haiku = mais rápido e barato; sonnet = equilíbrio; opus = mais esperto):"))
        val modelField = EditText(this).apply { hint = "modelo"; setText(prefs.model); inputType = InputType.TYPE_CLASS_TEXT }
        col.addView(modelField)
        col.addView(p("Esforço: low = responde mais rápido (recomendado para voz); medium/high = pensa mais em tarefas difíceis."))
        val effortGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val effortButtons = listOf("low", "medium", "high").associateWith { e ->
            RadioButton(this).apply { id = View.generateViewId(); text = e }.also { effortGroup.addView(it) }
        }
        effortButtons[prefs.effort]?.let { effortGroup.check(it.id) }
        col.addView(effortGroup)
        col.addView(p("Modelo rápido da triagem (responde perguntas gerais na hora; deixe vazio para desligar):"))
        val fastField = EditText(this).apply { hint = "claude-haiku-5-5"; setText(prefs.fastModel); inputType = InputType.TYPE_CLASS_TEXT }
        col.addView(fastField)
        val speakBox = CheckBox(this).apply { text = "Responder em voz alta (desmarcado = modo sem voz: tudo aparece só na tela; também por voz: “sem voz” / “com voz”)"; isChecked = prefs.speak }
        val confirmBox = CheckBox(this).apply { text = "Confirmar por voz antes de enviar, postar, comprar ou apagar"; isChecked = prefs.confirmSensitive }
        // [A6b] Privacidade: apps de banco/senhas ficam fora do alcance do agente (não lê, não captura, não toca).
        val protectBox = CheckBox(this).apply { text = "Proteger apps de banco, carteira, autenticador e senhas (o Claude não lê nem mexe neles)"; isChecked = prefs.protectApps }
        val soundsBox = CheckBox(this).apply { text = "Som curto de confirmação (feito / esperando seu sim)"; isChecked = prefs.sounds }
        val earlyBox = CheckBox(this).apply { text = "Começar enquanto eu falo (mais rápido: abre o app e já chama o Claude antes do fim da frase; digitar, enviar e perguntas esperam a frase terminar; às vezes gasta uma chamada a mais da API)"; isChecked = prefs.earlyStart }
        col.addView(speakBox); col.addView(confirmBox); col.addView(protectBox); col.addView(soundsBox); col.addView(earlyBox)
        col.addView(p("Dizer “Jarvis” antes do comando (evita que música, TV ou conversa virem comando):"))
        val wakeGroup = android.widget.RadioGroup(this)
        val wakeOpts = linkedMapOf("nunca" to "Não precisa (como no vídeo)", "auto" to "Só quando tiver música tocando", "sempre" to "Sempre")
        val wakeButtons = wakeOpts.mapValues { (k, label) ->
            android.widget.RadioButton(this).apply { id = android.view.View.generateViewId(); text = label }.also { wakeGroup.addView(it) }
        }
        wakeButtons[prefs.wakeMode]?.let { wakeGroup.check(it.id) }
        col.addView(wakeGroup)
        fun salvarIa() {
            val mudouChave = keyField.text.toString().filterNot { it.isWhitespace() } != prefs.apiKey
            prefs.apiKey = keyField.text.toString()
            prefs.model = modelField.text.toString()
            prefs.fastModel = fastField.text.toString()
            effortButtons.entries.firstOrNull { it.value.id == effortGroup.checkedRadioButtonId }?.let { prefs.effort = it.key }
            prefs.speak = speakBox.isChecked
            prefs.confirmSensitive = confirmBox.isChecked
            prefs.protectApps = protectBox.isChecked
            prefs.sounds = soundsBox.isChecked
            prefs.earlyStart = earlyBox.isChecked
            wakeButtons.entries.firstOrNull { it.value.id == wakeGroup.checkedRadioButtonId }?.let { prefs.wakeMode = it.key }
            if (mudouChave) getSharedPreferences(SETUP, Context.MODE_PRIVATE).edit().remove("key_test").apply()
        }
        statusKey = p("")
        col.addView(b("Salvar") { salvarIa(); toast("Salvo"); refreshSteps() })
        col.addView(b("Testar chave e modelo") { salvarIa(); testKey() })
        col.addView(statusKey)

        // ---------- voz em tempo real ----------
        col.addView(h("Voz em tempo real (opcional)"))
        col.addView(p("Conversa natural com o Gemini Live: você fala e interrompe como numa ligação. O Gemini só cuida da voz; as ações no aparelho " +
                "continuam com o Claude. Precisa de uma chave do Google AI Studio (aistudio.google.com → Get API key). Sem ela, o app usa a voz do próprio aparelho."))
        val modeGroup = RadioGroup(this)
        val rbClassic = RadioButton(this).apply { id = View.generateViewId(); text = "Voz do aparelho (padrão, sem custo extra)" }
        val rbGemini = RadioButton(this).apply { id = View.generateViewId(); text = "Voz em tempo real (Gemini Live)" }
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
        // [A6b] Aviso claro do que vai para o Google.
        col.addView(p("Privacidade: no modo Gemini, o áudio do microfone, a transcrição do que você fala e as respostas das ações vão para o Google. Com chave do plano gratuito, o Google pode usar esse conteúdo para melhorar produtos e pessoas podem revisá-lo; não fale senhas nem dados sensíveis. A tela nunca é enviada ao Gemini."))
        val privateBox = CheckBox(this).apply { text = "Respostas sobre a tela pela voz do aparelho (não voltam ao Google)"; isChecked = prefs.privateAnswers }
        col.addView(privateBox)
        val gStatus = p("")
        col.addView(b("Salvar voz") {
            prefs.voiceMode = if (modeGroup.checkedRadioButtonId == rbGemini.id) "gemini" else "classico"
            prefs.geminiKey = gKey.text.toString(); prefs.geminiModel = gModel.text.toString()
            prefs.privateAnswers = privateBox.isChecked
            toast("Salvo. Vale na próxima vez que ligar a escuta.")
        })
        col.addView(b("Testar Gemini") {
            prefs.geminiKey = gKey.text.toString(); prefs.geminiModel = gModel.text.toString()
            if (prefs.geminiKey.isBlank()) { gStatus.text = "Cole a chave do Gemini primeiro."; return@b }
            gStatus.text = "Testando…"
            Thread { val r = Diagnostico.redact(GeminiLive.test(prefs)); runOnUiThread { gStatus.text = r } }.start()
        })
        col.addView(gStatus)

        // ---------- atalhos ----------
        col.addView(h("Atalhos"))
        col.addView(p("Frases suas que viram um ou mais comandos. Para criar, fale: \"quando eu disser bom dia, abre o Spotify e volume 30\". " +
                "Para apagar por voz: \"esquece o atalho bom dia\"."))
        macrosBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(macrosBox)
        col.addView(p("Apelidos (por voz): \"salva o apelido esposa para o contato Maria Souza\" → \"liga pra esposa\"; " +
                "\"apelido banco é o app Itaú\" → \"abre o banco\". Para apagar: \"esquece o apelido esposa\"."))
        val aliasView = p(prefs.aliases.entries.joinToString("\n") { "• ${it.key} → ${it.value.substringAfter('|')}" }.ifBlank { "(nenhum apelido ainda)" })
        col.addView(aliasView)

        // ---------- histórico ----------
        col.addView(h("Histórico"))
        col.addView(p("Os últimos comandos e o que o Jarvis fez (fica só no aparelho)."))
        historyView = TextView(this).apply {
            textSize = 12f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            setBackgroundColor(Color.rgb(20, 24, 32)); setTextColor(Color.rgb(200, 220, 230))
        }
        col.addView(historyView)
        val histRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        histRow.addView(b("Atualizar") { refreshHistory() })
        histRow.addView(b("Apagar histórico") {
            AlertDialog.Builder(this).setMessage("Apagar todo o histórico de comandos?")
                .setPositiveButton("Apagar") { _, _ -> try { History.clear(this) } catch (_: Throwable) {}; refreshHistory() }
                .setNegativeButton("Cancelar", null).show()
        })
        col.addView(histRow)

        // ---------- testar sem voz ----------
        col.addView(h("Testar sem voz"))
        val testField = EditText(this).apply { hint = "ex.: abra o relógio e mostre o relógio mundial" }
        col.addView(testField)
        col.addView(b("Executar") {
            val svc = AgentService.instance
            if (svc == null) { toast("Ligue o agente primeiro (passo \"Ligar o agente\")."); return@b }
            val t = testField.text.toString().trim()
            if (t.isEmpty()) return@b
            moveTaskToBack(true)
            svc.runCommand(t, typed = true)
        })

        // ---------- diagnóstico ----------
        col.addView(h("Diagnóstico"))
        col.addView(p("Confere chave, modelo (com o tempo de resposta), acessibilidade, microfone, voz offline em português, bateria e mais. " +
                "O autoteste mede o agente na tela que estava aberta antes (lê a tela, rola e volta, mostra e esconde os números) — não toca em nada."))
        val diagRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        diagRow.addView(b("Diagnóstico") { rodarDiagnostico() })
        diagRow.addView(b("Autoteste") { rodarAutoteste() })
        diagRow.addView(b("Copiar") {
            if (ultimoRelatorio.isBlank()) { toast("Rode o diagnóstico primeiro."); return@b }
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Diagnóstico Jarvis", ultimoRelatorio))
            toast("Relatório copiado.")
        })
        col.addView(diagRow)
        diagOut = TextView(this).apply {
            textSize = 12f; setTextIsSelectable(true)
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            setBackgroundColor(Color.rgb(20, 24, 32)); setTextColor(Color.rgb(220, 230, 235))
            text = "(toque em Diagnóstico)"
        }
        col.addView(diagOut)

        // ---------- log ----------
        col.addView(h("Log (para mandar ao Claude)"))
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
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Log Jarvis", JLog.export(this)))
            toast("Log copiado. Cole na conversa com o Claude.")
        })
        col.addView(b("Compartilhar log (arquivo)") { shareLog() })
        col.addView(b("Limpar log") { JLog.clear(); showLog() })
        col.addView(logView)

        // ---------- dicas ----------
        col.addView(h("Dicas"))
        col.addView(b("Ver lista de comandos") {
            AlertDialog.Builder(this).setTitle("O que o Jarvis faz na hora").setMessage(CommandParser.HELP).setPositiveButton("OK", null).show()
        })
        col.addView(p("• O ícone \"Jarvis Ouvir\" liga e desliga a escuta. Tecla lateral: Configurações → Recursos avançados → Tecla lateral → " +
                "Pressionar duas vezes → Abrir app → Jarvis Ouvir.\n• Toque longo na bolha abre uma caixa para digitar o comando.\n" +
                "• Diga \"mostra os números\" e depois o número do item para tocar nele.\n• Diga \"parar\" para interromper; \"parar\" de novo, " +
                "\"tchau\" ou toque na bolha para desligar a escuta.\n• Desliga sozinho depois de 5 minutos sem comandos."))

        // Raiz: FrameLayout que recebe os insets (barras, recorte da câmera e teclado). O ScrollView muda de tamanho
        // quando o teclado abre, e o próprio ScrollView rola até o campo em foco.
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val root = FrameLayout(this)
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshSteps(); refreshMacros(); refreshHistory()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshSteps()
    }

    // ---------- passos ----------

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun addStep(col: LinearLayout, nome: String, obrigatorio: Boolean, explicacao: String,
                        botoes: List<Pair<String, () -> Unit>>, check: () -> Pair<Boolean, String>) {
        val c = card()
        val title = TextView(this).apply { textSize = 16f; setTypeface(typeface, Typeface.BOLD) }
        val body = p(explicacao, 13f)
        c.addView(title); c.addView(body)
        for ((t, f) in botoes) c.addView(b(t, f))
        col.addView(c)
        steps.add(Step(nome, obrigatorio, title, body, check))
    }

    private fun refreshSteps() {
        val faltam = ArrayList<String>()
        val recomendados = ArrayList<String>()
        for ((i, s) in steps.withIndex()) {
            val (ok, estado) = try { s.check() } catch (t: Throwable) { false to "não deu para verificar" }
            s.title.text = (if (ok) "✓ " else "✗ ") + "${i + 1}. ${s.nome} — $estado"
            s.title.setTextColor(if (ok) verde else if (s.obrigatorio) vermelho else laranja)
            if (!ok) (if (s.obrigatorio) faltam else recomendados).add("${i + 1}. ${s.nome}")
        }
        val bg = GradientDrawable().apply { cornerRadius = dp(14f).toFloat() }
        if (faltam.isEmpty()) {
            faltaBox.text = "✓ Tudo pronto. Toque na bolha e fale." +
                    (if (recomendados.isNotEmpty()) "\nRecomendado ainda: " + recomendados.joinToString("; ") else "")
            bg.setColor(Color.argb(70, 102, 187, 106))
        } else {
            faltaBox.text = "Falta fazer:\n" + faltam.joinToString("\n") +
                    (if (recomendados.isNotEmpty()) "\n\nRecomendado: " + recomendados.joinToString("; ") else "")
            bg.setColor(Color.argb(80, 255, 167, 38))
        }
        faltaBox.background = bg
    }

    private fun abrirAcessibilidade() {
        val me = ComponentName(this, AgentService::class.java).flattenToString()
        // Android 11+: abre direto a página do Jarvis; se o aparelho não aceitar, a lista de Acessibilidade.
        safeStart(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(Intent.EXTRA_COMPONENT_NAME, me),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun pedirMicNotif() {
        val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.RECORD_AUDIO)
        if (perms.all { granted(it) } && getSystemService(NotificationManager::class.java).areNotificationsEnabled()) { toast("Já está liberado."); return }
        // Se o usuário negou duas vezes, o Android não mostra mais o pedido: abre a tela do app.
        if (perms.any { !granted(it) && !shouldShowRequestPermissionRationale(it) } && getSharedPreferences(SETUP, Context.MODE_PRIVATE).getBoolean("asked_mic", false)) {
            toast("Libere em Permissões (Microfone) e Notificações nesta tela.")
            safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        getSharedPreferences(SETUP, Context.MODE_PRIVATE).edit().putBoolean("asked_mic", true).apply()
        requestPermissions(perms, 1)
    }

    private fun liberarBateria() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("A bateria já está sem restrição. Se ainda parar, use \"Apps que nunca entram em suspensão\" (texto acima).")
            safeStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            return
        }
        safeStart(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    // ---------- atalhos e histórico ----------

    private fun refreshMacros() {
        macrosBox.removeAllViews()
        val m = try { prefs.macros } catch (_: Throwable) { emptyMap() }
        if (m.isEmpty()) { macrosBox.addView(p("Nenhum atalho ainda.", 13f)); return }
        for ((gatilho, corpo) in m.toSortedMap()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(p("“$gatilho” → $corpo"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(b("Apagar") {
                AlertDialog.Builder(this).setMessage("Apagar o atalho “$gatilho”?")
                    .setPositiveButton("Apagar") { _, _ -> prefs.macros = prefs.macros - gatilho; refreshMacros() }
                    .setNegativeButton("Cancelar", null).show()
            })
            macrosBox.addView(row)
        }
    }

    private fun refreshHistory() {
        val lines = try { History.lines(this) } catch (t: Throwable) { listOf("(histórico indisponível: ${t.javaClass.simpleName})") }
        // asReversed(): mais recente primeiro (não use reversed() em List: com compileSdk 35 pode cair no List.reversed() do Android 15).
        historyView.text = if (lines.isEmpty()) "(vazio)" else lines.takeLast(40).asReversed().joinToString("\n")
    }

    // ---------- diagnóstico e autoteste ----------

    private fun rodarDiagnostico() {
        if (diagRunning) { toast("O diagnóstico já está rodando."); return }
        diagRunning = true
        diagOut.text = "Verificando… (até ~40 s; os testes de chave e voz usam a internet)\n"
        val sb = StringBuilder()
        Thread {
            val txt = try {
                val items = Diagnostico.run(this) { item -> runOnUiThread { sb.append(item.linha()).append('\n'); diagOut.text = sb.toString() } }
                Diagnostico.format(items)
            } catch (t: Throwable) {
                JLog.e("DIAG", "Falha no diagnóstico", t); "Falha no diagnóstico: ${t.javaClass.simpleName}"
            }
            runOnUiThread { diagOut.text = txt; ultimoRelatorio = txt; diagRunning = false; refreshSteps() }
        }.start()
    }

    private fun rodarAutoteste() {
        val svc = AgentService.instance
        if (svc == null) { toast("Ligue o agente primeiro (passo \"Ligar o agente\")."); return }
        if (SelfTest.running) { toast("O autoteste já está rodando."); return }
        diagOut.text = "Autoteste: o app vai para o fundo e o teste roda na tela que estava aberta antes (~15 s). Depois o app volta sozinho."
        moveTaskToBack(true)
        Thread {
            val r = SelfTest.run(svc, delayMs = 1500)
            runOnUiThread {
                diagOut.text = r; ultimoRelatorio = r
                try {
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                } catch (_: Exception) {}
            }
        }.start()
    }

    private fun testKey() {
        statusKey.text = "Testando…"
        statusKey.setTextColor(Color.LTGRAY)
        val key = prefs.apiKey; val model = prefs.model; val effort = prefs.effort
        Thread {
            val res = if (key.isBlank()) Diagnostico.Item(false, "Chave", "cole a chave primeiro")
            else Diagnostico.testeModelo(key, model, effort, "Chave e modelo")
            JLog.i("TESTE", Diagnostico.redact(res.linha()))
            if (key.isNotBlank()) getSharedPreferences(SETUP, Context.MODE_PRIVATE).edit()
                .putString("key_test", if (res.ok == true) "ok" else "falhou").apply()
            runOnUiThread {
                statusKey.text = res.linha()
                statusKey.setTextColor(if (res.ok == true) verde else vermelho)
                refreshSteps()
            }
        }.start()
    }

    private fun shareLog() {
        try {
            val f = java.io.File(cacheDir, "jarvis-log-envio.txt")
            f.writeText(JLog.export(this, 200_000))
            val uri = Uri.parse("content://${packageName}.log/jarvis-log.txt")
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Log Jarvis Agente")
                // Android 18 deixa de conceder o acesso implicitamente: flag + ClipData explícitos.
                clipData = ClipData.newRawUri("Log Jarvis", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "Enviar log"))
        } catch (e: Exception) {
            JLog.e("LOG", "Falha ao compartilhar", e)
            val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, JLog.export(this@MainActivity, 60_000)) }
            startActivity(Intent.createChooser(i, "Enviar log"))
        }
    }

    companion object {
        /** SharedPreferences só desta tela (resultado do último teste da chave etc.). */
        private const val SETUP = "jarvis_setup"
    }
}
