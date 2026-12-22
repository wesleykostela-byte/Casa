package com.wesley.jarvisagente

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.telecom.TelecomManager
import android.media.AudioManager
import android.view.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Controles do aparelho que não precisam da tela: mídia, volume, brilho, informações, contatos, ligações. */
class Device(private val ctx: Context) {

    private val am get() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val br = Locale.forLanguageTag("pt-BR")

    fun has(perm: String) = ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    // ---------- mídia e volume ----------

    fun mediaKey(code: Int) {
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t + 20, KeyEvent.ACTION_UP, code, 0))
    }

    val musicActive: Boolean get() = try { am.isMusicActive } catch (_: Exception) { false }

    fun volumeStep(up: Boolean, steps: Int = 2) {
        repeat(steps) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                if (it == steps - 1) AudioManager.FLAG_SHOW_UI else 0)
        }
    }

    fun volumePercent(pct: Int) {
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val v = Math.round(pct.coerceIn(0, 100) / 100f * max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, v, AudioManager.FLAG_SHOW_UI)
    }

    fun mute(on: Boolean) {
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
    }

    /** null = deu certo; texto = explicação do problema. */
    fun ringer(mode: String): String? = try {
        am.ringerMode = when (mode) {
            "silent" -> AudioManager.RINGER_MODE_SILENT
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        null
    } catch (_: SecurityException) {
        "Preciso do acesso ao Não perturbe. No app Jarvis, toque em Permissões extras."
    }

    /**
     * Um ajuste do painel rápido como o Android o guarda agora: ligado, desligado ou null (daqui não dá para saber). Vale mais
     * que o texto do botão, que muda de um aparelho para outro e às vezes diz "ligando…".
     */
    fun switchState(what: String): Boolean? = try {
        fun saved(name: String) = Settings.Global.getInt(ctx.contentResolver, name, -1)
        when (what) {
            "wifi" -> saved(Settings.Global.WIFI_ON).let { if (it < 0) null else it == 1 || it == 2 }          // 3 = desligado pelo modo avião
            // o ajuste guardado continua "ligado" quando o modo avião desliga o rádio: vale o rádio
            "bluetooth" -> ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled
            "airplane" -> saved(Settings.Global.AIRPLANE_MODE_ON).let { if (it < 0) null else it != 0 }
            "saver" -> ctx.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode
            "location" -> ctx.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled
            "dark" -> ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            else -> null
        }
    } catch (_: Exception) { null }

    /**
     * Liga/desliga o Não perturbe. false = não deu por aqui (o LocalRouter tenta pelo painel rápido).
     * Android 15+ com targetSdk 35: a doc de setInterruptionFilter diz que o app NÃO muda mais o filtro global;
     * a chamada liga/desliga só um AutomaticZenRule do próprio app. Então, ao desligar, confere se o Não perturbe
     * (do usuário ou de outro modo) continua ativo e, nesse caso, devolve false em vez de dizer que desligou.
     */
    fun dnd(on: Boolean): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return false
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        if (Build.VERSION.SDK_INT < 35) return true
        val want = { f: Int -> if (on) f != NotificationManager.INTERRUPTION_FILTER_ALL else f == NotificationManager.INTERRUPTION_FILTER_ALL }
        val end = SystemClock.uptimeMillis() + 400
        while (true) {
            val f = try { nm.currentInterruptionFilter } catch (_: Exception) { NotificationManager.INTERRUPTION_FILTER_UNKNOWN }
            if (f != NotificationManager.INTERRUPTION_FILTER_UNKNOWN && want(f)) return true
            if (SystemClock.uptimeMillis() >= end) return false
            Thread.sleep(80)
        }
    }

    // ---------- tela ----------

    val canWriteSettings: Boolean get() = Settings.System.canWrite(ctx)

    private val NO_WRITE = "Preciso da permissão Alterar configurações do sistema. No app Jarvis, toque em Permissões extras."

    /**
     * Brilho em % DA BARRA do Android (não do valor linear). A barra usa curva gama: gravar 128/255 deixa a barra em
     * ~87 %; por isso "brilho 50" grava ~22/255 (ver BrightnessCurve). "up"/"down" andam 12 pontos na barra.
     */
    fun brightness(mode: String, value: Int): String? {
        if (!canWriteSettings) return NO_WRITE
        val cr = ctx.contentResolver
        return try {
            if (mode == "auto") {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                return null
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val cur = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val curPct = if (GAMMA_SLIDER) BrightnessCurve.toPercent(cur) else Math.round(cur / 2.55f)
            val pct = when (mode) {
                "max" -> 100
                "min" -> 0
                "up" -> curPct + 12
                "down" -> curPct - 12
                else -> value
            }.coerceIn(0, 100)
            val v = if (GAMMA_SLIDER) BrightnessCurve.toSetting(pct) else Math.round(pct * 2.55f).coerceIn(3, 255)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
            null
        } catch (e: Exception) { "Não consegui mudar o brilho (${e.javaClass.simpleName})." }
    }

    fun rotation(on: Boolean): String? {
        if (!canWriteSettings) return NO_WRITE
        return try {
            Settings.System.putInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0); null
        } catch (e: Exception) { "Não consegui mudar a rotação (${e.javaClass.simpleName})." }
    }

    // ---------- informações ----------

    fun timeText(): String = "Agora são " + SimpleDateFormat("HH:mm", br).format(Date()) + "."

    fun dateText(): String = "Hoje é " + SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy", br).format(Date()) + "."

    fun batteryText(): String {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val st = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        return "Bateria em $pct%" + (if (charging) ", carregando." else ".")
    }

    fun storageText(): String {
        val s = StatFs(Environment.getDataDirectory().path)
        val free = s.availableBytes / 1_000_000_000.0
        val total = s.totalBytes / 1_000_000_000.0
        return "Tem %.0f GB livres de %.0f GB.".format(br, free, total)
    }

    fun networkText(): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "Sem conexão com a internet agora."
        val via = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "no Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "nos dados móveis"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "no cabo de rede"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "numa VPN"
            else -> "conectado"
        }
        val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return "Você está $via" + (if (ok) ", com internet." else ", mas sem acesso à internet.")
    }

    fun androidText(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}."

    fun appLabel(pkg: String?): String? = try {
        if (pkg == null) null else ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { null }

    fun copy(text: String) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("Jarvis", text))
    }

    // ---------- contatos e ligações ----------

    /** mobile = celular (tipo Celular na agenda, ou número com 9 dígitos começando por 9). */
    data class Contact(val name: String, val number: String, val mobile: Boolean = false)

    /** DDD mais comum na agenda: completa números salvos sem DDD (no Brasil, são da região do próprio usuário). */
    @Volatile private var defaultDdd: String? = null

    /**
     * null = sem permissão. Mesma pessoa com vários números: vem primeiro o número principal (marcado na agenda),
     * depois o celular (para o WhatsApp e para ligar não cair no fixo).
     */
    fun findContacts(who: String): List<Contact>? {
        if (!has(Manifest.permission.READ_CONTACTS)) return null
        val q = CommandParser.norm(who)
            .replace(Regex("""^(?:para|pra|pro|ao|a|o|minha|meu|minhas|meus|a minha|o meu)\s+"""), "")
            .replace(Regex("""^(?:minha|meu)\s+"""), "").trim()
        if (q.isEmpty()) return emptyList()
        val all = ArrayList<Pair<Contact, Int>>()
        val ddds = HashMap<String, Int>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY, ContactsContract.CommonDataKinds.Phone.TYPE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val num = c.getString(1) ?: continue
                PhoneBR.ddd(num)?.let { ddds[it] = (ddds[it] ?: 0) + 1 }
                val name = c.getString(0) ?: continue
                val sc = CommandParser.matchScore(q, name)
                if (sc < 60) continue
                val mobile = c.getInt(3) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE || PhoneBR.isMobile(num)
                all.add(Contact(name, num, mobile) to sc + (if (c.getInt(2) == 1) 1 else 0))
            }
        }
        ddds.maxByOrNull { it.value }?.let { if (it.value >= 3) defaultDdd = it.key }
        if (all.isEmpty()) return emptyList()
        val best = all.maxOf { it.second }
        return all.filter { it.second >= best - 1 }
            .sortedWith(compareByDescending<Pair<Contact, Int>> { it.second }.thenByDescending { it.first.mobile })
            .map { it.first }
            .distinctBy { it.name.lowercase() + "|" + it.number.filter(Char::isDigit).takeLast(8) }
    }

    @SuppressLint("MissingPermission")
    fun call(number: String): Boolean {
        if (number.count(Char::isDigit) < 3) return false
        val uri = Uri.fromParts("tel", number, null)
        return try {
            if (has(Manifest.permission.CALL_PHONE)) {
                ctx.startActivity(Intent(Intent.ACTION_CALL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
            } else {
                ctx.startActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); false
            }
        } catch (_: Exception) { false }
    }

    /** Número no formato do WhatsApp (55 + DDD + número). Número salvo sem DDD ganha o DDD mais comum da agenda. */
    fun whatsappNumber(number: String): String = PhoneBR.whatsapp(number, defaultDdd)

    fun openWhatsapp(number: String, text: String): Boolean {
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=" + whatsappNumber(number) + "&text=" + Uri.encode(text))
        val pm = ctx.packageManager
        val pkg = WHATSAPP.firstOrNull { p ->
            try { pm.getPackageInfo(p, 0); true } catch (_: Exception) { false }
        } ?: return false
        return try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
        catch (_: Exception) { false }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun phone(answer: Boolean): Boolean {
        if (!has(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        val tm = ctx.getSystemService(TelecomManager::class.java)
        return try { if (answer) { tm.acceptRingingCall(); true } else tm.endCall() } catch (_: Exception) { false }
    }

    fun camera(selfie: Boolean): Boolean = try {
        val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (selfie) {
            i.putExtra("android.intent.extras.CAMERA_FACING", 1)
            i.putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
            i.putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            i.putExtra("camerafacing", "front")
        }
        ctx.startActivity(i); true
    } catch (_: Exception) { false }

    companion object {
        /**
         * A barra de brilho usa a curva gama do AOSP (BrightnessUtils)? Se no aparelho "brilho 50" deixar a barra
         * bem abaixo do meio, a barra da Samsung é linear: troque para false (volta ao comportamento da v1.0.12).
         */
        const val GAMMA_SLIDER = true

        /** Pacotes do WhatsApp (normal e Business), na ordem de preferência. */
        val WHATSAPP = listOf("com.whatsapp", "com.whatsapp.w4b")
    }
}
