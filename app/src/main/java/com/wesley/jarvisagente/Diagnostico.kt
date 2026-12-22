package com.wesley.jarvisagente

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Diagnóstico legível (para quem não é técnico) de tudo que o Jarvis precisa para funcionar.
 * Cada item vira uma linha com ✓ (certo), ✗ (problema, com a correção) ou • (só informação),
 * aparece na tela (callback) e vai para o log. Nunca escreve chave de API: só tamanho/prefixo.
 *
 * Uso: Thread { Diagnostico.run(activity) { item -> runOnUiThread { ... } } }.start()
 * NÃO chame na thread principal (faz rede e espera o motor de voz).
 */
object Diagnostico {

    /** ok: true = certo; false = problema; null = só informação. */
    class Item(val ok: Boolean?, val titulo: String, val detalhe: String, val dica: String? = null) {
        fun linha(): String = (when (ok) { true -> "✓ "; false -> "✗ "; null -> "• " }) + titulo + ": " + detalhe +
                (if (dica != null && ok != true) "\n    → $dica" else "")
    }

    private val main = Handler(Looper.getMainLooper())
    private val direct = Executor { it.run() }
    private val fmt = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))

    /** Tira chaves/tokens de qualquer texto antes de mostrar ou gravar. */
    private val secret = Regex("""sk-ant-[A-Za-z0-9_\-]+|AIza[0-9A-Za-z_\-]{20,}|\bAQ\.[0-9A-Za-z_\-]{20,}|\b(key|token|api[_-]?key|access_token)=[^&\s"]+""", RegexOption.IGNORE_CASE)
    fun redact(s: String): String = secret.replace(s) { m ->
        when {
            m.value.startsWith("sk-ant", true) -> "[CHAVE]"
            m.value.startsWith("AIza") || m.value.startsWith("AQ.") -> "[CHAVE-GEMINI]"
            else -> m.groupValues[1] + "=[OCULTO]"
        }
    }

    /**
     * Roda todas as verificações. [context] de preferência a Activity (para medir a tela).
     * [online] = false pula os testes de rede (Anthropic/Gemini).
     */
    fun run(context: Context, online: Boolean = true, onItem: (Item) -> Unit = {}): List<Item> {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Diagnostico.run não pode rodar na thread principal" }
        val ctx = context.applicationContext
        val out = ArrayList<Item>()
        fun add(i: Item) {
            out.add(i)
            try { JLog.i("DIAG", redact(i.linha())) } catch (_: Throwable) {}
            try { onItem(i) } catch (_: Throwable) {}
        }
        fun safe(nome: String, f: () -> Unit) {
            try { f() } catch (t: Throwable) {
                add(Item(null, nome, "não deu para verificar (" + redact(t.javaClass.simpleName + ": " + (t.message ?: "")).take(160) + ")"))
            }
        }
        JLog.i("DIAG", "Diagnóstico iniciado")
        val prefs = Prefs(ctx)
        safe("Aparelho") { aparelho(context, ctx).forEach { add(it) } }
        safe("Acessibilidade") { acessibilidade(ctx).forEach { add(it) } }
        safe("Microfone") { add(microfone(ctx)) }
        safe("Notificações") { add(notificacoes(ctx)) }
        safe("Bateria") { bateria(ctx).forEach { add(it) } }
        safe("Saídas do app") { add(saidas(ctx)) }
        safe("Permissões extras") { extras(ctx).forEach { add(it) } }
        safe("WhatsApp") { add(whatsapp(ctx)) }
        safe("Internet") { add(rede(ctx)) }
        if (online) {
            safe("Claude") { claude(prefs).forEach { add(it) } }
            safe("Gemini") { gemini(prefs)?.let { add(it) } }
        }
        safe("Reconhecimento de voz") { voz(ctx).forEach { add(it) } }
        safe("Voz de resposta") { add(tts(ctx)) }
        val problemas = out.count { it.ok == false }
        add(Item(problemas == 0, "Resumo", if (problemas == 0) "tudo certo." else "$problemas ponto(s) para resolver (marcados com ✗)."))
        return out
    }

    fun format(items: List<Item>): String = buildString {
        append("=== Diagnóstico Jarvis — ").append(SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(Date())).append(" ===\n")
        items.forEach { append(it.linha()).append('\n') }
    }

    // ---------------- aparelho ----------------

    /** Versão do One UI (só Samsung). null = não é Samsung; "?" = não deu para ler. */
    fun oneUi(): String? {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return null
        try {
            // Campo da Samsung: 150100 = One UI 6.1; 170000 = One UI 8.0.
            val v = Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
            val major = v / 10000 - 9
            if (major in 1..40) return "$major.${(v % 10000) / 100}"
        } catch (_: Throwable) {}
        try {
            val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            val v = (get.invoke(null, "ro.build.version.oneui") as? String)?.trim()?.toIntOrNull()   // ex.: 60100
            if (v != null && v > 0) return "${v / 10000}.${(v % 10000) / 100}"
        } catch (_: Throwable) {}
        return "?"
    }

    private fun aparelho(visual: Context, ctx: Context): List<Item> {
        val r = ArrayList<Item>()
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        r.add(Item(null, "App", "Jarvis Agente v${pi.versionName} (build ${pi.longVersionCode})"))
        val ui = oneUi()
        r.add(Item(null, "Sistema", "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})" + (if (ui != null) " · One UI $ui" else "") +
                " · ${Build.MANUFACTURER} ${Build.MODEL}"))
        val cfg = ctx.resources.configuration
        val dm = ctx.resources.displayMetrics
        val (w, h) = try {
            val b = visual.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            b.width() to b.height()
        } catch (_: Throwable) { dm.widthPixels to dm.heightPixels }
        val tipo = if (cfg.smallestScreenWidthDp >= 600) "tablet" else "celular"
        r.add(Item(null, "Tela", "${w}×${h} px, ${dm.densityDpi} dpi, menor lado ${cfg.smallestScreenWidthDp} dp ($tipo), " +
                (if (w > h) "deitada" else "em pé")))
        return r
    }

    // ---------------- acessibilidade ----------------

    /** O serviço está ligado nas Configurações? (aceita o nome curto e o completo do componente) */
    fun accessibilityEnabled(ctx: Context): Boolean {
        val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(ctx, AgentService::class.java)
        return list.split(':').any { s -> s.isNotBlank() && (ComponentName.unflattenFromString(s.trim()) == me) }
    }

    private fun instaladoPorArquivo(ctx: Context): Pair<Boolean, String> {
        return try {
            val info = ctx.packageManager.getInstallSourceInfo(ctx.packageName)
            val inst = info.installingPackageName
            val ini = info.initiatingPackageName
            val loja = inst == "com.android.vending" || inst == "com.sec.android.app.samsungapps"
            val origem = when {
                Build.VERSION.SDK_INT >= 33 -> when (info.packageSource) {
                    2 -> "loja"; 3 -> "arquivo local"; 4 -> "arquivo baixado"; else -> "outro"
                }
                else -> if (loja) "loja" else "arquivo"
            }
            Pair(!loja, "instalado por: ${ini ?: inst ?: "?"} ($origem)")
        } catch (t: Throwable) { Pair(true, "origem da instalação desconhecida") }
    }

    private fun acessibilidade(ctx: Context): List<Item> {
        val r = ArrayList<Item>()
        val on = accessibilityEnabled(ctx)
        val running = AgentService.instance != null
        val (porArquivo, origem) = instaladoPorArquivo(ctx)
        val restrita = porArquivo && Build.VERSION.SDK_INT >= 33
        r.add(when {
            on && running -> Item(true, "Acessibilidade", "ligada e o agente está rodando (bolha na tela)")
            on && !running -> Item(false, "Acessibilidade", "ligada nas Configurações, mas o agente NÃO está rodando",
                "Desligue e ligue de novo: Configurações → Acessibilidade → Apps instalados → Jarvis Agente. Se acontecer sempre, veja o item Bateria.")
            else -> Item(false, "Acessibilidade", "desligada — sem ela o Jarvis não toca, não rola e não lê a tela",
                "Configurações → Acessibilidade → Apps instalados → Jarvis Agente → ligar." +
                        (if (restrita) " Se aparecer \"Configuração restrita\": Configurações → Apps → Jarvis Agente → ⋮ (canto de cima) → Permitir configurações restritas, e tente de novo." else ""))
        })
        r.add(Item(null, "Instalação", origem + if (restrita) " — no Android 13+ a acessibilidade de app instalado por arquivo começa \"restrita\"" else ""))
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                val cls = Class.forName("android.security.advancedprotection.AdvancedProtectionManager")
                val svc = ctx.getSystemService(cls)
                val ativo = svc?.let { cls.getMethod("isAdvancedProtectionEnabled").invoke(it) as? Boolean }
                if (ativo == true) r.add(Item(false, "Proteção Avançada", "LIGADA — ela bloqueia apps de acessibilidade que não são ferramenta para deficiência (Android 17) e app instalado por arquivo",
                    "Para usar o Jarvis é preciso desligar a Proteção Avançada (Configurações → Segurança e privacidade)."))
                else if (ativo == false) r.add(Item(true, "Proteção Avançada", "desligada"))
            } catch (t: Throwable) {
                r.add(Item(null, "Proteção Avançada", "não deu para ler (${t.javaClass.simpleName})"))
            }
        }
        return r
    }

    // ---------------- permissões ----------------

    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun microfone(ctx: Context): Item =
        if (granted(ctx, Manifest.permission.RECORD_AUDIO)) Item(true, "Microfone", "liberado")
        else Item(false, "Microfone", "não liberado — o Jarvis não consegue ouvir", "Na tela do app: \"Permitir microfone e notificação\".")

    private fun notificacoes(ctx: Context): Item {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val perm = Build.VERSION.SDK_INT < 33 || granted(ctx, Manifest.permission.POST_NOTIFICATIONS)
        val on = nm.areNotificationsEnabled()
        val canal = nm.getNotificationChannel("jarvis_mic")
        val canalOff = canal != null && canal.importance == NotificationManager.IMPORTANCE_NONE
        return when {
            perm && on && !canalOff -> Item(true, "Notificações", "liberadas (aviso \"Jarvis ouvindo\" com botão Parar)")
            canalOff -> Item(false, "Notificações", "o aviso \"Jarvis ouvindo\" está bloqueado", "Configurações → Apps → Jarvis Agente → Notificações → ligar \"Jarvis ouvindo\".")
            else -> Item(false, "Notificações", "bloqueadas — você não vê quando o microfone está ligado", "Na tela do app: \"Permitir microfone e notificação\".")
        }
    }

    private fun extras(ctx: Context): List<Item> {
        val r = ArrayList<Item>()
        val cont = granted(ctx, Manifest.permission.READ_CONTACTS)
        val call = granted(ctx, Manifest.permission.CALL_PHONE)
        val answer = granted(ctx, Manifest.permission.ANSWER_PHONE_CALLS)
        r.add(Item(if (cont && call) true else null, "Contatos e ligar (opcional)",
            listOf("contatos" to cont, "ligar" to call, "atender" to answer).joinToString(", ") { (n, ok) -> n + if (ok) " ✓" else " ✗" },
            if (!(cont && call)) "Para \"liga pro João\"/\"manda mensagem pra Maria\": botão \"Permitir contatos, ligar e atender\"." else null))
        val ws = Settings.System.canWrite(ctx)
        r.add(Item(if (ws) true else null, "Brilho e rotação (opcional)", if (ws) "liberado" else "não liberado",
            if (!ws) "Botão \"Permitir mudar brilho e rotação\"." else null))
        val dnd = ctx.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        r.add(Item(if (dnd) true else null, "Não perturbe/silencioso (opcional)", if (dnd) "liberado" else "não liberado",
            if (!dnd) "Botão \"Permitir modo silencioso e Não perturbe\"." else null))
        return r
    }

    // ---------------- bateria e estabilidade ----------------

    private fun bateria(ctx: Context): List<Item> {
        val r = ArrayList<Item>()
        val pm = ctx.getSystemService(PowerManager::class.java)
        val am = ctx.getSystemService(ActivityManager::class.java)
        val livre = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        val restrito = am.isBackgroundRestricted
        val dica = "Toque em \"Liberar bateria\" (escolha Permitir). No Samsung também: Configurações → Bateria → Limites de uso em segundo plano → " +
                "Apps que nunca entram em suspensão → + → Jarvis Agente; e Apps → Jarvis Agente → Bateria → Sem restrições."
        r.add(when {
            restrito -> Item(false, "Bateria", "uso em segundo plano RESTRITO — o sistema pode parar o Jarvis", dica)
            livre -> Item(true, "Bateria", "sem restrição (o sistema não deve colocar o Jarvis para dormir)")
            else -> Item(false, "Bateria", "otimizada (padrão) — o One UI pode colocar o Jarvis em suspensão", dica)
        })
        val extra = ArrayList<String>()
        try {
            val b = ctx.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            if (b != null) extra.add("grupo de espera: " + when (b) {
                5 -> "isento"; 10 -> "ativo"; 20 -> "uso frequente"; 30 -> "frequente"; 40 -> "raro"; 45 -> "restrito"; else -> b.toString()
            })
        } catch (_: Throwable) {}
        if (pm.isPowerSaveMode) extra.add("economia de energia LIGADA")
        if (extra.isNotEmpty()) r.add(Item(null, "Energia", extra.joinToString("; ")))
        return r
    }

    private fun motivo(code: Int): String = when (code) {
        1 -> "saiu sozinho"; 2 -> "encerrado por sinal do sistema"; 3 -> "pouca memória"; 4 -> "erro (crash)"
        5 -> "erro nativo"; 6 -> "travou (ANR)"; 7 -> "falha ao iniciar"; 8 -> "permissão mudou"; 9 -> "uso excessivo de recursos"
        10 -> "parado pelo usuário"; 11 -> "parado (usuário trocou/encerrou)"; 12 -> "dependência morreu"; 13 -> "outro"
        14 -> "congelado"; 15 -> "pacote mudou"; 16 -> "app atualizado"; else -> "desconhecido ($code)"
    }

    /** Últimas vezes que o processo do app morreu (Android 11+): mostra se o sistema anda matando o Jarvis. */
    private fun saidas(ctx: Context): Item {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 6)
        if (list.isEmpty()) return Item(null, "Saídas do app", "nenhuma registrada")
        val agora = System.currentTimeMillis()
        val graves = list.count { (it.reason == 4 || it.reason == 5 || it.reason == 6 || it.reason == 3 || it.reason == 9) && agora - it.timestamp < 3 * 86_400_000L }
        val txt = list.joinToString("; ") { e ->
            fmt.format(Date(e.timestamp)) + " " + motivo(e.reason) + (e.description?.takeIf { it.isNotBlank() }?.let { " (" + redact(it).take(60) + ")" } ?: "")
        }
        return Item(if (graves > 0) false else null, "Saídas do app", txt,
            if (graves > 0) "Houve erro/travamento/falta de memória nos últimos 3 dias: mande o log ao Claude." else null)
    }

    private fun whatsapp(ctx: Context): Item {
        val pm = ctx.packageManager
        val achados = listOf("com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business").mapNotNull { (p, n) ->
            try { n + " " + pm.getPackageInfo(p, 0).versionName } catch (_: Exception) { null }
        }
        return if (achados.isNotEmpty()) Item(true, "WhatsApp", achados.joinToString(", "))
        else Item(null, "WhatsApp", "não instalado (mensagens pelo WhatsApp não funcionam)")
    }

    private fun rede(ctx: Context): Item {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?: return Item(false, "Internet", "sem conexão — só comandos locais funcionam", "Ligue o Wi‑Fi ou os dados móveis.")
        val tipo = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi‑Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "dados móveis"
            else -> "outra rede"
        }
        val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return Item(ok, "Internet", if (ok) "$tipo, funcionando" else "$tipo, mas sem acesso confirmado à internet",
            if (!ok) "Confira o Wi‑Fi (pode pedir login) ou troque para dados móveis." else null)
    }

    // ---------------- Claude (Anthropic) ----------------

    private fun claude(prefs: Prefs): List<Item> {
        val r = ArrayList<Item>()
        val k = prefs.apiKey
        if (k.isBlank()) {
            r.add(Item(false, "Chave da Anthropic", "não configurada — só os comandos locais funcionam",
                "Crie em console.anthropic.com → API Keys, cole no campo \"Chave\" e toque em Salvar."))
            return r
        }
        if (!k.startsWith("sk-ant-") || k.length < 40) {
            r.add(Item(false, "Chave da Anthropic", "não parece uma chave da Anthropic (${k.length} caracteres; deve começar com sk-ant-)",
                "Copie a chave de novo em console.anthropic.com → API Keys."))
            return r
        }
        r.add(testeModelo(prefs.apiKey, prefs.model, prefs.effort, "Modelo principal"))
        val fast = prefs.fastModel
        if (fast.isNotBlank() && fast != prefs.model) r.add(testeModelo(prefs.apiKey, fast, "low", "Modelo da triagem"))
        return r
    }

    /** Chama a Messages API com os mesmos cabeçalhos e o mesmo "effort" do agente; mede o tempo de resposta. */
    fun testeModelo(key: String, model: String, effort: String, titulo: String): Item {
        val body = JSONObject().put("model", model).put("max_tokens", 16)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Responda só: ok")))
        if (effort in setOf("low", "medium", "high")) body.put("output_config", JSONObject().put("effort", effort))
        val t0 = System.nanoTime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 12_000; readTimeout = 40_000
                setRequestProperty("content-type", "application/json")
                setRequestProperty("x-api-key", key)
                setRequestProperty("anthropic-version", "2023-06-01")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val txt = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val ms = (System.nanoTime() - t0) / 1_000_000
            val msg = try { JSONObject(txt).getJSONObject("error").optString("message") } catch (_: Exception) { txt.take(200) }
            val det = redact(msg).take(200)
            when (code) {
                in 200..299 -> Item(true, titulo, "\"$model\" respondeu em $ms ms (esforço ${effort.ifBlank { "padrão" }}); chave válida")
                400 -> Item(false, titulo, "\"$model\" recusou o pedido (400): $det", "Confira o nome do modelo e o esforço (low/medium/high).")
                401 -> Item(false, titulo, "chave inválida (401)", "Gere outra chave em console.anthropic.com → API Keys.")
                403 -> Item(false, titulo, "a chave não tem permissão para \"$model\" (403): $det", "Use outro modelo ou confira a organização da chave.")
                404 -> Item(false, titulo, "modelo \"$model\" não encontrado (404)", "Corrija o nome do modelo (ex.: claude-haiku-5-5).")
                429 -> Item(false, titulo, "limite de uso ou créditos (429): $det", "Confira os créditos/limites no console da Anthropic.")
                in 500..599 -> Item(false, titulo, "a API está instável agora ($code, $ms ms)", "Tente de novo em alguns minutos.")
                else -> Item(false, titulo, "erro $code: $det")
            }
        } catch (e: Exception) {
            Item(false, titulo, "sem conexão com a Anthropic (${e.javaClass.simpleName})", "Confira a internet.")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun gemini(prefs: Prefs): Item? {
        if (prefs.geminiKey.isBlank()) {
            return if (prefs.voiceMode == "gemini") Item(false, "Gemini Live", "modo tempo real escolhido, mas sem chave do Gemini (o app usa a voz do aparelho)",
                "Cole a chave do Google AI Studio em \"Voz em tempo real\" ou volte para a voz do aparelho.") else null
        }
        val t0 = System.nanoTime()
        val res = redact(GeminiLive.test(prefs))
        val ms = (System.nanoTime() - t0) / 1_000_000
        val ok: Boolean? = when { res.startsWith("✅") -> true; res.startsWith("⚠") -> null; else -> false }
        return Item(ok, "Gemini Live", res.removePrefix("✅ ").removePrefix("❌ ") + " ($ms ms)" +
                if (prefs.voiceMode != "gemini") " — modo atual: voz do aparelho" else "")
    }

    // ---------------- voz ----------------

    private fun <T> naMain(timeoutMs: Long, f: (done: (T?) -> Unit) -> Unit): T? {
        val latch = CountDownLatch(1)
        var r: T? = null
        main.post {
            try { f { v -> r = v; latch.countDown() } } catch (_: Throwable) { latch.countDown() }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return r
    }

    private fun temPtBr(list: List<String>?): Boolean =
        list?.any { it.replace('_', '-').lowercase(Locale.ROOT).let { t -> t == "pt-br" || t == "pt" } } == true

    /** checkRecognitionSupport (Android 13+): o pacote pt-BR offline está instalado? */
    private fun suporte(ctx: Context, onDevice: Boolean): String {
        if (Build.VERSION.SDK_INT < 33) return "não informado (precisa Android 13+)"
        var rec: SpeechRecognizer? = null
        val res: Any? = naMain(6000) { done ->
            rec = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            rec!!.checkRecognitionSupport(i, direct, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) { done(s) }
                override fun onError(error: Int) { done(error) }
            })
        }
        main.post { try { rec?.destroy() } catch (_: Throwable) {} }
        return when (res) {
            is RecognitionSupport -> when {
                temPtBr(res.installedOnDeviceLanguages) -> "pt-BR offline INSTALADO"
                temPtBr(res.pendingOnDeviceLanguages) -> "pt-BR offline baixando"
                temPtBr(res.supportedOnDeviceLanguages) -> "pt-BR offline disponível, mas NÃO instalado"
                Build.VERSION.SDK_INT >= 34 && temPtBr(res.onlineLanguages) -> "pt-BR só on-line"
                else -> "sem pt-BR na lista do reconhecedor"
            }
            is Int -> "o reconhecedor não informa (erro $res)"
            else -> "sem resposta do reconhecedor"
        }
    }

    private fun voz(ctx: Context): List<Item> {
        val r = ArrayList<Item>()
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            r.add(Item(false, "Reconhecimento de voz", "indisponível neste aparelho",
                "Instale/atualize o app Google e o \"Reconhecimento de fala e síntese do Google\" na Play Store."))
            return r
        }
        val padrao = Settings.Secure.getString(ctx.contentResolver, "voice_recognition_service")
            ?.let { ComponentName.unflattenFromString(it)?.packageName ?: it } ?: "padrão do sistema"
        val s1 = suporte(ctx, onDevice = false)
        val offlineOk = s1.contains("INSTALADO")
        r.add(Item(if (offlineOk) true else null, "Reconhecimento de voz", "serviço: $padrao; $s1",
            if (!offlineOk) "Para responder mais rápido e sem internet: Configurações → Gerenciamento geral → Idioma → (ou app Google → Voz) → Reconhecimento offline → baixar Português (Brasil)." else null))
        if (Build.VERSION.SDK_INT >= 31) {
            val od = SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
            r.add(Item(null, "Reconhecimento no aparelho", if (od) "disponível; " + suporte(ctx, onDevice = true) else "não disponível"))
        }
        return r
    }

    private fun tts(ctx: Context): Item {
        val latch = CountDownLatch(1)
        var status = Int.MIN_VALUE
        var tts: TextToSpeech? = null
        main.post {
            try { tts = TextToSpeech(ctx) { s -> status = s; latch.countDown() } } catch (_: Throwable) { latch.countDown() }
        }
        latch.await(6, TimeUnit.SECONDS)
        val t = tts
        try {
            if (t == null || status != TextToSpeech.SUCCESS) return Item(false, "Voz de resposta", "o motor de voz (TTS) não iniciou",
                "Configurações → Gerenciamento geral → Saída de conversão de texto em voz → escolha um mecanismo e baixe Português (Brasil).")
            val pt = Locale("pt", "BR")
            val lang = t.isLanguageAvailable(pt)
            val vozes = try { t.voices?.filter { it.locale.language == "pt" && (it.locale.country == "BR" || it.locale.country.isEmpty()) }.orEmpty() } catch (_: Throwable) { emptyList() }
            val offline = vozes.count { v -> !v.isNetworkConnectionRequired && !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
            val motor = t.defaultEngine ?: "?"
            val ok = lang >= TextToSpeech.LANG_AVAILABLE
            return Item(if (ok && offline > 0) true else if (ok) null else false, "Voz de resposta",
                "motor $motor; pt-BR " + (if (ok) "disponível" else if (lang == TextToSpeech.LANG_MISSING_DATA) "sem dados (não baixado)" else "não suportado") +
                        "; ${vozes.size} voz(es) pt-BR, $offline offline",
                if (!ok || offline == 0) "Configurações → Gerenciamento geral → Saída de conversão de texto em voz → ⚙ do mecanismo → instalar dados de voz → Português (Brasil)." else null)
        } finally {
            main.post { try { t?.shutdown() } catch (_: Throwable) {} }
        }
    }
}
