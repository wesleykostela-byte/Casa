package com.wesley.carhome

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Registro do app (o "log"): o que você falou, o que o Jarvis respondeu, cada chamada à Tuya e ao
 * Claude, o volante, os erros e os travamentos. Fica num arquivo dentro do app (com rodízio para
 * não crescer sem fim) e sai num arquivo pelo botão "Enviar registro para o Claude".
 *
 * Nunca entra: chaves da API, Access Secret, tokens, assinaturas.
 */
object Registro {
    private const val TAG = "Jarvis"
    private const val FILE = "registro.txt"
    private const val OLD = "registro-anterior.txt"
    private const val MAX_BYTES = 600_000L

    @Volatile private var dir: File? = null
    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor()
    private val stamp = SimpleDateFormat("dd/MM HH:mm:ss.SSS", Locale("pt", "BR"))

    fun init(ctx: Context) {
        // antes de a central "desbloquear" o armazenamento não dá para gravar; tenta de novo depois
        if (dir == null) dir = try { ctx.applicationContext.filesDir } catch (e: Throwable) { null }
    }

    fun i(tag: String, msg: String) = add('I', tag, msg)
    fun w(tag: String, msg: String) = add('W', tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        add('E', tag, if (t == null) msg else "$msg: ${t.javaClass.simpleName}: ${t.message}\n${stack(t, 12)}")

    private fun add(level: Char, tag: String, msg: String) {
        val clean = redact(msg)
        try {
            Log.println(if (level == 'E') Log.ERROR else if (level == 'W') Log.WARN else Log.INFO, "$TAG/$tag", clean.take(3000))
        } catch (e: Throwable) { }
        val time = System.currentTimeMillis()
        try { writer.execute { append(time, level, tag, clean) } } catch (e: Throwable) { }
    }

    /** Grava na hora (usado quando o app vai cair: não dá para esperar a fila). */
    fun now(level: Char, tag: String, msg: String) = append(System.currentTimeMillis(), level, tag, redact(msg))

    private fun append(time: Long, level: Char, tag: String, msg: String) {
        val d = dir ?: return
        synchronized(lock) {
            try {
                val f = File(d, FILE)
                if (f.length() > MAX_BYTES) {
                    val old = File(d, OLD)
                    old.delete()
                    f.renameTo(old)
                }
                val text = msg.replace("\n", "\n        ")
                File(d, FILE).appendText("${stamp.format(Date(time))} $level [$tag] $text\n")
            } catch (e: Throwable) { }
        }
    }

    fun stack(t: Throwable, maxLines: Int = 40): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString().lines().take(maxLines).joinToString("\n")
    }

    private val SECRETS = listOf(
        Regex("sk-ant-[A-Za-z0-9_\\-]{6,}") to "sk-ant-***",
        Regex("(?i)(access_token|\"token\"|refresh_token|\"sign\"|client_secret|tuya_secret|anthropic_key|x-api-key)([\"'=: ]+)[A-Za-z0-9._\\-]{8,}") to "$1$2***",
    )

    /** Tira do texto qualquer coisa que pareça chave ou token. */
    fun redact(s: String): String {
        var out = s
        for ((rx, rep) in SECRETS) out = out.replace(rx, rep)
        return out
    }

    /** As últimas linhas do registro (para mostrar na tela). */
    fun tail(maxLines: Int = 120): String {
        val d = dir ?: return ""
        synchronized(lock) {
            val lines = mutableListOf<String>()
            for (name in listOf(OLD, FILE)) {
                val f = File(d, name)
                if (f.exists()) try { lines.addAll(f.readLines()) } catch (e: Throwable) { }
            }
            return lines.takeLast(maxLines).joinToString("\n")
        }
    }

    private const val CAR_REPORT = "diagnostico-do-carro.txt"

    /**
     * Guarda o diagnóstico do carro num arquivo à parte (só o último): ele tem centenas de linhas e, gravado no registro
     * a cada vez, enchia o arquivo e empurrava o resto para fora (v70). Vai uma vez no fim do registro enviado.
     */
    fun saveCarReport(ctx: Context, text: String) {
        val d = try { ctx.applicationContext.filesDir } catch (e: Throwable) { null } ?: return
        try {
            val stamp = SimpleDateFormat("dd/MM HH:mm:ss", Locale("pt", "BR")).format(Date())
            File(d, CAR_REPORT).writeText("Feito em $stamp\n" + redact(text))
        } catch (e: Throwable) { }
        i("diagnóstico do carro", "feito (${text.lines().size} linhas); só o último fica guardado e vai no fim do registro enviado")
    }

    private val COORD = Regex("(?<![\\d.,])-?\\d{1,3}[.,]\\d{4,}(?![\\d])")
    private val PHONE = Regex("(?<![\\d])(?:\\+?55[\\s-]?)?\\(?\\d{2}\\)?[\\s-]?9\\d{4}[\\s-]?\\d{4}(?![\\d])")
    private val STREET = Regex("(?i)\\b(rua|avenida|av\\.|alameda|travessa|praça)\\s+[^,;\\n)\"]{2,60}")
    private val DEVICE_ID = Regex("\\b[a-z0-9]{20,24}\\b")

    /**
     * Tira do texto o que é pessoal (v70, para o "registro sem dados pessoais"): coordenadas, números de telefone,
     * nomes de rua e ids de aparelho da Tuya. Os números do carro, os horários e o resto ficam.
     */
    fun scrub(s: String): String = s
        .replace(COORD, "(posição)")
        .replace(PHONE, "(telefone)")
        .replace(STREET, "(endereço)")
        .replace(DEVICE_ID) { m -> if (m.value.any { it.isDigit() } && m.value.any { it.isLetter() }) "(id)" else m.value }

    /**
     * Monta o arquivo para mandar ao Claude: cabeçalho (versão, central, ajustes sem segredos),
     * o registro do volante, o relatório do sistema (se vier), o registro completo e o último diagnóstico do carro.
     * Com "sem dados pessoais" em Configurações, tudo passa por [scrub].
     */
    fun export(ctx: Context, systemReport: String?): File {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val noPersonal = cfg.logPrivate
        val version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (e: Exception) { "?" }
        val outDir = File(app.filesDir, "compartilhar").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val name = "jarvis-registro-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"
        val out = File(outDir, name)
        val sb = StringBuilder()
        sb.append("REGISTRO DO JARVIS").append(if (noPersonal) " (sem dados pessoais)" else "").append('\n')
        sb.append("Gerado em: ").append(SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("pt", "BR")).format(Date())).append('\n')
        sb.append("App: ").append(version).append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(") · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("Serviço do volante: ").append(if (WhatsAppSender.isRunning()) "rodando" else "PARADO")
            .append(" · religar sozinho: ").append(if (KeepAlive.canWriteSecure(app)) "liberado" else "NÃO liberado").append('\n')
        sb.append("Ajustes: modelo ").append(cfg.model)
            .append(" · chave do Claude ").append(if (cfg.anthropicKey.isNotBlank()) "preenchida" else "VAZIA")
            .append(" · Tuya ").append(if (cfg.tuyaClientId.isNotBlank() && cfg.tuyaSecret.isNotBlank()) "preenchida" else "VAZIA")
            .append(" (").append(cfg.tuyaBaseUrl).append(")\n")
        sb.append("Portão: id=").append(cfg.gateDeviceId.ifBlank { "-" })
            .append(" · comando=").append(cfg.gateCode).append(" · modo=").append(cfg.gateMode)
            .append(" · abrir=").append(cfg.gateOpenValue.ifBlank { "-" }).append(" · fechar=").append(cfg.gateCloseValue.ifBlank { "-" })
            .append(" · sensores=").append(cfg.gateSensor).append('/').append(cfg.gateSensorLearned.ifBlank { "não aprendido" })
            .append(" · casa=").append(if (cfg.home() != null) "salva, limite ${cfg.homeRadius} m" else "não salva").append('\n')
        sb.append("Luzes: ").append(cfg.lights().joinToString { "${it.name} (${it.code})" }.ifBlank { "nenhuma" }).append('\n')
        sb.append("Carro: funções ").append(if (cfg.carEnabled) "ligadas" else "DESLIGADAS")
            .append(" · aviso ao desligar ").append(if (cfg.carWarnOff) "ligado" else "desligado")
            .append(" · caminho ").append(CarLink.route.ifBlank { "nenhum ainda" })
            .append(" · última leitura ").append(CarLink.full?.let { SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(it.at)) } ?: "nenhuma")
            .append(" · problema ").append(CarLink.lastError ?: "nenhum").append('\n')
        sb.append("Voz embutida: ").append(cfg.embeddedVoice).append(" · modo live: ").append(cfg.liveMode)
            .append(" · sensibilidade: ").append(cfg.sensitivity).append(" · teclas: ").append(cfg.wakeKeyCodes).append('\n')
        sb.append("Última tecla: ").append(cfg.lastKeySeen).append('\n')
        sb.append("Localização: ").append(if (noPersonal) "(omitida)" else cfg.lastLocation).append('\n')
        sb.append("Posição em segundo plano: ").append(try { CarLocation.status(app) } catch (e: Throwable) { "?" }).append('\n')
        sb.append("WhatsApp: ").append(cfg.whatsappApp).append(" · em uso: ").append(cfg.whatsappSeen.ifBlank { "ainda não visto" }).append('\n')
        sb.append("Jarvis do trabalho: ").append(cfg.lastJarvisEvent).append('\n')
        sb.append("\n== Registro do volante ==\n").append(cfg.guardLog.ifBlank { "(vazio)" }).append('\n')
        if (!systemReport.isNullOrBlank()) sb.append("\n== Sistema (pelo ADB) ==\n").append(systemReport.trim()).append('\n')
        sb.append("\n== Registro do app ==\n")
        val clean: (String) -> String = { t -> if (noPersonal) scrub(redact(t)) else redact(t) }
        out.writeText(clean(sb.toString()))
        val d = dir
        if (d != null) synchronized(lock) {
            for (n in listOf(OLD, FILE)) {
                val f = File(d, n)
                if (f.exists()) try { out.appendText(if (noPersonal) scrub(f.readText()) else f.readText()) } catch (e: Throwable) { }
            }
        }
        try {
            val car = File(app.filesDir, CAR_REPORT)
            if (car.exists()) out.appendText("\n== Último diagnóstico do carro ==\n" + clean(car.readText()) + "\n")
        } catch (e: Throwable) { }
        return out
    }

    fun clear() {
        val d = dir ?: return
        synchronized(lock) {
            File(d, FILE).delete()
            File(d, OLD).delete()
        }
    }
}

/**
 * O app em si: liga o registro logo no começo e anota qualquer travamento (erro fatal) antes de o
 * Android fechar o app.
 */
class JarvisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Registro.init(this)
        Weather.init(this)
        Viagem.init(this)
        Guardar.init(this)
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        Registro.i("app", "processo iniciado (versão $version, Android ${Build.VERSION.RELEASE}/SDK ${Build.VERSION.SDK_INT})")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Registro.now('E', "TRAVOU", "erro fatal na thread ${thread.name}: ${error.javaClass.name}: ${error.message}\n" + Registro.stack(error))
            } catch (e: Throwable) { }
            previous?.uncaughtException(thread, error)
        }
    }
}
