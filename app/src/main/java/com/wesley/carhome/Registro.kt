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
    /** Percebe o relógio e o fuso da central mudando entre uma linha e outra (v85; v86: só pulos de 1 minuto ou mais). */
    private val clock = ClockWatch(60_000L)

    /**
     * v86: a hora das linhas. Em 14/12 a central trocou de fuso (UTC-3 e UTC-4) umas dez vezes em três horas de estrada e
     * pulou 11 s para lá e para cá a toda hora: com a hora do carro, as linhas iam e voltavam uma hora. Agora é a hora do
     * carro quando o processo começou, andando pelo relógio desde que a central ligou, no fuso daquele momento (a linha
     * "processo iniciado" diz qual). As mudanças do relógio e do fuso do carro continuam anotadas ("relógio").
     */
    @Volatile private var baseWall = System.currentTimeMillis()
    @Volatile private var baseElapsed = android.os.SystemClock.elapsedRealtime()
    private val baseZone: java.util.TimeZone = java.util.TimeZone.getDefault().clone() as java.util.TimeZone

    /** A hora de uma linha do registro agora (veja [baseWall]). */
    private fun logTime(): Long = baseWall + (android.os.SystemClock.elapsedRealtime() - baseElapsed)

    /**
     * v87: a hora de agora como a das linhas do registro (o mesmo relógio e o mesmo fuso), para outro arquivo bater com
     * ele (a captura do ACC). O padrão "HH:mm:ss.S" sai com décimos de segundo.
     */
    fun clockText(pattern: String = "HH:mm:ss.S"): String {
        val tenths = pattern.endsWith(".S")
        val f = SimpleDateFormat(if (tenths) pattern.removeSuffix(".S") + ".SSS" else pattern, Locale("pt", "BR"))
        f.timeZone = baseZone
        val text = f.format(Date(logTime()))
        return if (tenths) text.dropLast(2) else text
    }

    /** O fuso das horas do registro neste processo, ex.: "UTC-4". */
    fun zoneName(): String = ClockWatch.utc(baseZone.getOffset(baseWall))

    /**
     * v117 (segunda auditoria, SEG2-08): o APK de testes (debuggable) copia as linhas inteiras para o logcat da central; o de
     * verdade copia só o nível e a etiqueta, sem o texto (falas, respostas e recados ficam só no arquivo do registro, que
     * passa pela limpeza de dados pessoais ao ser enviado).
     */
    @Volatile private var fullLogcat = false

    fun init(ctx: Context) {
        fullLogcat = try { (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 } catch (e: Throwable) { false }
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
            Log.println(
                if (level == 'E') Log.ERROR else if (level == 'W') Log.WARN else Log.INFO, "$TAG/$tag",
                if (fullLogcat) clean.take(3000) else "(o texto fica só no registro do Jarvis)",
            )
        } catch (e: Throwable) { }
        val time = logTime()
        // v85: o relógio ou o fuso da central mudou desde a linha anterior: uma linha antes desta
        val note = clockNote()
        try {
            writer.execute {
                if (note != null) append(time, 'I', "relógio", note)
                append(time, level, tag, clean)
            }
        } catch (e: Throwable) { }
    }

    /** Grava na hora (usado quando o app vai cair: não dá para esperar a fila). */
    fun now(level: Char, tag: String, msg: String) = append(logTime(), level, tag, redact(msg))

    /**
     * v86: confere agora o relógio e o fuso da central (o aviso do sistema de hora ou fuso trocados) e anota só se mudou de
     * verdade. Antes o aviso virava uma linha a mais, junto com a do [ClockWatch].
     */
    fun checkClock() {
        val note = clockNote() ?: return
        val time = logTime()
        try { writer.execute { append(time, 'I', "relógio", note) } } catch (e: Throwable) { }
    }

    /** A linha da mudança do relógio ou do fuso da central desde a última conferida (null = nada mudou). */
    private fun clockNote(): String? = try {
        val wall = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val note = clock.note(wall, elapsed, java.util.TimeZone.getDefault().getOffset(wall))
        // um pulo de horas (a central ligou com a data errada e acertou depois): as linhas passam a seguir a hora nova
        if (note != null && kotlin.math.abs((wall - elapsed) - (baseWall - baseElapsed)) >= 6 * 3_600_000L) {
            baseWall = wall
            baseElapsed = elapsed
        }
        note
    } catch (e: Throwable) {
        null
    }

    /**
     * Uma linha do registro com a hora no fuso [zone] (v86: o do começo do processo, com a hora andando pelo relógio desde
     * que a central ligou; veja [baseWall]).
     */
    internal fun formatLine(time: Long, level: Char, tag: String, msg: String, zone: java.util.TimeZone): String {
        val text = msg.replace("\n", "\n        ")
        synchronized(lock) {
            stamp.timeZone = zone
            return "${stamp.format(Date(time))} $level [$tag] $text"
        }
    }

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
                File(d, FILE).appendText(formatLine(time, level, tag, msg, baseZone) + "\n")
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
        Regex("(?i)(access_token|\"token\"|refresh_token|\"sign\"|client_secret|tuya_secret|tomtom_chave|anthropic_key|x-api-key)([\"'=: ]+)[A-Za-z0-9._\\-]{8,}") to "$1$2***",
        // v95: a chave do TomTom vai na URL da consulta (key=...)
        Regex("(?i)([?&]key=)[A-Za-z0-9._\\-]{8,}") to "$1***",
        // v101: o Firebase do celular (o token vai na URL do banco; o refresh token e a chave de API, nas preferências)
        Regex("(?i)([?&]auth=)[A-Za-z0-9._%\\-]{8,}") to "$1***",
        Regex("(?i)(idToken|id_token|refreshToken|firebase_chave|firebase_senha|fb_refresh|fb_key)([\"'=: ]+)[A-Za-z0-9._\\-]{6,}") to "$1$2***",
        Regex("AIza[0-9A-Za-z_\\-]{20,}") to "AIza***",
        // v106 (auditoria SEG-08): senhas (do Firebase, do PIN digitado por engano num campo de texto)
        Regex("(?i)(password|passwd|senha)(\"?\\s*[=:]\\s*\"?)[^\\s\"',;]{4,}") to "$1$2***",
    )

    /** Tira do texto qualquer coisa que pareça chave ou token. */
    fun redact(s: String): String {
        var out = s
        for ((rx, rep) in SECRETS) out = out.replace(rx, rep)
        return out
    }

    /** Quanto do fim de cada arquivo a tela lê (v85: antes lia os dois arquivos inteiros, até 1,2 MB, na thread da tela). */
    private const val TAIL_BYTES = 32 * 1024

    /** As últimas linhas do registro (para mostrar na tela). */
    fun tail(maxLines: Int = 120): String {
        val d = dir ?: return ""
        synchronized(lock) {
            val cur = File(d, FILE)
            val curLen = if (cur.exists()) cur.length() else 0L
            var text = if (curLen > 0L) try { tailOf(cur, TAIL_BYTES) } catch (e: Throwable) { "" } else ""
            // o arquivo atual é curto (acabou de ser trocado) e foi lido inteiro: completa com o fim do anterior
            if (curLen < TAIL_BYTES && text.lines().count { it.isNotEmpty() } < maxLines) {
                val old = File(d, OLD)
                if (old.exists()) {
                    val more = try { tailOf(old, TAIL_BYTES) } catch (e: Throwable) { "" }
                    text = if (text.isEmpty()) more else more.trimEnd('\n') + "\n" + text
                }
            }
            return text.trimEnd('\n').lines().takeLast(maxLines).joinToString("\n")
        }
    }

    /** O fim de [f], até [maxBytes], começando numa linha inteira (v85). */
    internal fun tailOf(f: File, maxBytes: Int): String {
        val len = f.length()
        if (len <= 0L) return ""
        val start = (len - maxBytes).coerceAtLeast(0L)
        val bytes = java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray((len - start).toInt())
            raf.readFully(buf)
            buf
        }
        val text = String(bytes, Charsets.UTF_8)
        // começou no meio de uma linha: ela fica de fora
        return if (start > 0L) text.substringAfter('\n', "") else text
    }

    private const val CAR_REPORT = "diagnostico-do-carro.txt"
    private const val WHEEL_SNAPSHOTS = "volante-sistema.txt"
    /** v97: 20.000 (com 14.000 a última parte do retrato, a de quem fecha o app à força, ficava de fora). */
    private const val SNAPSHOT_MAX = 20_000
    /** Começo de cada retrato no arquivo (as seções de dentro usam "== ... =="). */
    private const val MARK = "#### retrato de"

    /**
     * Guarda o retrato do sistema de quando o serviço do volante foi achado parado (v74): o que o Android diz do serviço
     * e as linhas do registro do sistema sobre o app. Ficam os 3 últimos, o mais novo em cima, e vão no fim do registro
     * enviado. É com eles que dá para ver por que a central deixa o volante parado depois de desligar o carro.
     */
    fun saveWheelSnapshot(ctx: Context, reason: String, text: String) {
        val d = try { ctx.applicationContext.filesDir } catch (e: Throwable) { null } ?: return
        try {
            val f = File(d, WHEEL_SNAPSHOTS)
            val stamp = SimpleDateFormat("dd/MM HH:mm:ss", Locale("pt", "BR")).format(Date())
            val entry = "$MARK $stamp · $reason\n" + redact(text).trim().take(SNAPSHOT_MAX) + "\n\n"
            val old = if (f.exists()) f.readText() else ""
            val kept = old.split(Regex("(?m)^(?=$MARK )")).filter { it.startsWith("$MARK ") }.take(2)
            f.writeText(entry + kept.joinToString(""))
        } catch (e: Throwable) { }
    }

    /** Os retratos guardados (o mais novo em cima), ou "" se não houver. */
    fun wheelSnapshots(ctx: Context): String = try {
        File(ctx.applicationContext.filesDir, WHEEL_SNAPSHOTS).takeIf { it.exists() }?.readText().orEmpty()
    } catch (e: Throwable) {
        ""
    }

    /**
     * Qual reconhecimento de voz a central usa (v74): o padrão do sistema e os que estão instalados. A janelinha usa o
     * padrão; antes de mexer no assistente da BYD (o "Olá BYD", que gasta bastante processador), é preciso saber se é ele.
     */
    fun recognizerInfo(ctx: Context): String = try {
        val app = ctx.applicationContext
        val cr = app.contentResolver
        fun secure(key: String): String? = android.provider.Settings.Secure.getString(cr, key)?.trim()?.takeIf { it.isNotEmpty() }
        val services = app.packageManager.queryIntentServices(android.content.Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0)
            .mapNotNull { it.serviceInfo }
            .map { si -> si.packageName + "/" + si.name.removePrefix(si.packageName) }
            .distinct()
        val available = try { android.speech.SpeechRecognizer.isRecognitionAvailable(app) } catch (e: Throwable) { false }
        "padrão " + (secure("voice_recognition_service") ?: "nenhum marcado") +
            "; instalados: " + services.joinToString().ifBlank { "nenhum" } +
            (secure("assistant")?.let { "; assistente: $it" } ?: "") +
            (secure("voice_interaction_service")?.let { "; interação por voz: $it" } ?: "") +
            "; disponível para o app: " + if (available) "sim" else "NÃO"
    } catch (e: Throwable) {
        "? (${e.javaClass.simpleName})"
    }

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
    /** v106 (auditoria SEG-08): um par "lat, lon" com 3 casas (uns 100 m) também é posição (sozinho, 1.230 é milhar). */
    private val COORD_PAIR = Regex("(?<![\\d.,])-?\\d{1,3}\\.\\d{3,}\\s*,\\s*-?\\d{1,3}\\.\\d{3,}(?![\\d])")
    private val PHONE = Regex("(?<![\\d])(?:\\+?55[\\s-]?)?\\(?\\d{2}\\)?[\\s-]?9\\d{4}[\\s-]?\\d{4}(?![\\d])")
    /** v106: telefone fixo, só com o DDD (entre parênteses ou depois do +55), para não pegar datas e números do carro. */
    private val LANDLINE = Regex("(?<![\\d])(?:\\+?55[\\s-]?\\d{2}|\\(\\d{2}\\))[\\s-]?[2-5]\\d{3}[\\s-]?\\d{4}(?![\\d])")
    private val STREET = Regex("(?i)\\b(rua|avenida|av\\.|alameda|travessa|praça|rodovia|estrada)\\s+[^,;\\n)\"]{2,60}")
    private val DEVICE_ID = Regex("\\b[a-z0-9]{20,24}\\b")

    /** "notificação de \"Fulano\" ignorada" (como as versões até a 84 guardavam): o nome de outra pessoa. */
    private val OTHER_CHAT = Regex("notificação de \"[^\"]*\" ignorada")

    /**
     * A última leitura da localização para o cabeçalho do registro (v85): sem as coordenadas e sem endereço, que ficam só
     * no aparelho (a linha guardada tem os dois, para a tela de Configurações).
     */
    internal fun locationLine(saved: String): String =
        scrub(saved).replace(Regex("\\(posição\\)(\\s*,\\s*\\(posição\\))?"), "(posição conhecida)")

    /**
     * Tira do texto o que é pessoal (v70, para o "registro sem dados pessoais"): coordenadas, números de telefone,
     * nomes de rua e ids de aparelho da Tuya. Os números do carro, os horários e o resto ficam.
     */
    fun scrub(s: String): String = s
        .replace(COORD_PAIR, "(posição), (posição)")
        .replace(COORD, "(posição)")
        .replace(PHONE, "(telefone)")
        .replace(LANDLINE, "(telefone)")
        .replace(STREET, "(endereço)")
        .replace(DEVICE_ID) { m -> if (m.value.any { it.isDigit() } && m.value.any { it.isLetter() }) "(id)" else m.value }

    /**
     * Monta o arquivo para mandar ao Claude: cabeçalho (versão, central, ajustes sem segredos),
     * o registro do volante, o relatório do sistema (se vier), o registro completo, os retratos do sistema de quando o
     * volante parou e o último diagnóstico do carro.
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
            .append(" (").append(cfg.tuyaBaseUrl).append(")")
            .append(" · TomTom ").append(if (cfg.tomtomKey.isNotBlank()) "preenchida" else "VAZIA")
            .append(" · Estrada: ").append(if (cfg.estradaMapa) "mapa" else "carro").append('\n')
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
        sb.append("Reconhecimento de voz: ").append(recognizerInfo(app)).append('\n')
        sb.append("Inicialização automática da BYD: ").append(cfg.autoStartLast.ifBlank { "ainda não conferida" }).append('\n')
        // v78 (sem o endereço do trabalho)
        val weekDay = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("pt", "BR"))
        sb.append("Resumo da semana: ").append(if (cfg.weeklyOn) "ligado" else "desligado")
            .append(" · último: ").append(if (cfg.weeklySentFor > 0) "domingo " + weekDay.format(java.util.Date(cfg.weeklySentFor)) else "nenhum").append('\n')
        sb.append("Saída de casa: ").append(if (cfg.departOn) "ligada, ${cfg.departFrom}–${cfg.departTo}" + (if (cfg.departWeekdays) " dias úteis" else "") else "desligada")
            .append(" · Jarvis: ").append(cfg.departJarvis).append(" · rota: ").append(cfg.departRoute)
            .append(" · trabalho ").append(if (cfg.work() != null) "salvo" else "não salvo")
            .append(" · última: ").append(cfg.departDoneDay.ifBlank { "nenhuma" }).append('\n')
        sb.append("Manutenção: ").append(Manutencao.ITEMS.joinToString(" · ") { i -> "${Manutencao.name(i)} ${cfg.maintKm(i)?.let { "$it km" } ?: "?"}" })
            .append(" · avisos: ").append(cfg.maintWarn).append('\n')
        // v81
        sb.append("Mapa de velocidades: ").append(try { MapaLimites.status(ctx) } catch (e: Exception) { "?" }).append('\n')
        // v100: o Mark 100 (sem preços, sem o destino: só se está ligado e preenchido)
        sb.append("Mark 100: abertura ").append(if (cfg.introOn) "ligada" else "desligada")
            .append(" · posto no caminho ").append(if (cfg.warnRoute) "ligado" else "desligado")
            .append(if (cfg.routeDest.isNotBlank()) " (com destino da rota)" else " (até a casa)")
            .append(" · placar: litro ").append(if (cfg.fuelPrice.isNotBlank()) "preenchido" else "vazio")
            .append(", kWh ").append(if (cfg.kwhPrice.isNotBlank()) "preenchido" else "vazio")
            .append(", sedã ").append(cfg.sedanKmL).append(" km/l").append('\n')
        // v101: o app do celular (só se está conectado e o último envio; nunca o endereço, a chave ou o e-mail)
        sb.append("Celular: ").append(if (Celular.configured(cfg)) "conectado" else "não conectado")
            .append(" · ").append(cfg.fbStatus).append('\n')
        sb.append("Voz embutida: ").append(cfg.embeddedVoice).append(" · modo live: ").append(cfg.liveMode)
            .append(" · sensibilidade: ").append(cfg.sensitivity).append(" · teclas: ").append(cfg.wakeKeyCodes).append('\n')
        sb.append("Última tecla: ").append(cfg.lastKeySeen).append('\n')
        // v85: nunca as coordenadas no registro (nem o endereço): só a hora, a precisão e de onde veio a leitura
        sb.append("Localização: ").append(if (noPersonal) "(omitida)" else locationLine(cfg.lastLocation)).append('\n')
        sb.append("Posição em segundo plano: ").append(try { CarLocation.status(app) } catch (e: Throwable) { "?" }).append('\n')
        sb.append("WhatsApp: ").append(cfg.whatsappApp).append(" · em uso: ").append(cfg.whatsappSeen.ifBlank { "ainda não visto" }).append('\n')
        // v85: sem o nome de outras conversas nem números (versões antigas guardavam o nome de quem mandou)
        sb.append("Jarvis do trabalho: ").append(scrub(cfg.lastJarvisEvent).replace(OTHER_CHAT, "notificação de outra conversa ignorada")).append('\n')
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
            val snaps = wheelSnapshots(app)
            if (snaps.isNotBlank()) out.appendText("\n== Retratos do sistema quando o volante parou (os 3 últimos) ==\n" + clean(snaps) + "\n")
        } catch (e: Throwable) { }
        try {
            val car = File(app.filesDir, CAR_REPORT)
            if (car.exists()) out.appendText("\n== Último diagnóstico do carro ==\n" + clean(car.readText()) + "\n")
        } catch (e: Throwable) { }
        // v87: o que a central tem para o ACC (uma vez por versão) e a captura com o carro andando (o fim do arquivo)
        try {
            AccCaptura.catalogText(app)?.let { out.appendText("\n== ACC: o que a central tem ==\n" + clean(it) + "\n") }
        } catch (e: Throwable) { }
        try {
            AccCaptura.shareText(app)?.let { out.appendText("\n== Captura do ACC (o fim do arquivo) ==\n" + clean(it) + "\n") }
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
 * Percebe o relógio e o fuso da central mudando (v85). Em 12 e 13/12 a hora do carro pulou uma hora para trás e para a
 * frente (e uns 11 s) com o app aberto, e o registro parecia fora de ordem. A diferença entre o relógio do carro e o
 * relógio desde que a central ligou fica igual enquanto ninguém mexe na hora: se ela muda mais que [thresholdMs], o
 * relógio foi ajustado. [note] devolve a linha para o registro, ou null.
 */
internal class ClockWatch(private val thresholdMs: Long = 2_000L) {
    private var lastOffset: Long? = null
    private var lastZone: Int? = null

    @Synchronized
    fun note(wall: Long, elapsed: Long, zoneOffsetMs: Int): String? {
        val offset = wall - elapsed
        val prevOffset = lastOffset
        val prevZone = lastZone
        lastOffset = offset
        lastZone = zoneOffsetMs
        val parts = mutableListOf<String>()
        if (prevOffset != null) {
            val jump = offset - prevOffset
            if (kotlin.math.abs(jump) > thresholdMs) parts += "relógio da central mudou ${if (jump > 0) "+" else "-"}${kotlin.math.abs(jump) / 1000} s"
        }
        if (prevZone != null && prevZone != zoneOffsetMs) parts += "fuso mudou de ${utc(prevZone)} para ${utc(zoneOffsetMs)}"
        return if (parts.isEmpty()) null else parts.joinToString("; ")
    }

    companion object {
        /** "UTC-4", "UTC+5:30". */
        fun utc(offsetMs: Int): String {
            val total = offsetMs / 60_000
            val h = kotlin.math.abs(total / 60)
            val m = kotlin.math.abs(total % 60)
            return "UTC" + (if (total < 0) "-" else "+") + h + (if (m != 0) ":" + m.toString().padStart(2, '0') else "")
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
        Registro.i("app", "processo iniciado (versão $version, Android ${Build.VERSION.RELEASE}/SDK ${Build.VERSION.SDK_INT}; horas do registro em ${Registro.zoneName()})")
        // v74: a central reabre o app depois de desligar o carro, às vezes sem o serviço fixo (13/12, 08:35: o app abriu e
        // nada rodou até a partida seguinte). Sobe ele: é o serviço fixo que confere o volante e o destrava já com o carro
        // desligado, para ele estar pronto na partida.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                val um = getSystemService(USER_SERVICE) as android.os.UserManager
                if (um.isUserUnlocked && !KeepAliveService.alive) KeepAlive.start(this, "início")
            } catch (e: Throwable) { }
            // v125: o Tailscale (a VPN de casa, para a câmera fora de casa) liga junto
            try { TailscaleVpn.ensure(this, "o app abriu") } catch (e: Throwable) { }
            // v128: e a conversa com a TV de casa sobre o portão, para ela já estar pronta no primeiro comando
            try { PortaoCasa.ensure(this, Config(this)) } catch (e: Throwable) { }
        }, 3_000L)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                Registro.now('E', "TRAVOU", "erro fatal na thread ${thread.name}: ${error.javaClass.name}: ${error.message}\n" + Registro.stack(error))
            } catch (e: Throwable) { }
            previous?.uncaughtException(thread, error)
        }
    }
}
