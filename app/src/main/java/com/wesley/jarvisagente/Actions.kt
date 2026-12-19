package com.wesley.jarvisagente

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Ações físicas no aparelho: tocar, rolar, digitar, abrir apps, botões do sistema. */
class Actions(private val service: AccessibilityService) {

    // ---------- elementos ----------

    fun tapNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 6) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break
            }
            cur = cur.parent; hops++
        }
        val r = Rect(); n.getBoundsInScreen(r)
        return tapXY(r.centerX().toFloat(), r.centerY().toFloat())
    }

    fun longPressNode(n: AccessibilityNodeInfo): Boolean {
        if (n.isLongClickable && n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
        val r = Rect(); n.getBoundsInScreen(r)
        return gesture(r.centerX().toFloat(), r.centerY().toFloat(), r.centerX().toFloat(), r.centerY().toFloat(), 800)
    }

    fun typeText(n: AccessibilityNodeInfo, text: String, submit: Boolean): Boolean {
        var target = n
        if (!target.isEditable) {
            findEditable(n)?.let { target = it }
        }
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (submit) {
            Thread.sleep(250)
            target.refresh()
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    private fun findEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findEditable(c)?.let { return it }
        }
        return null
    }

    fun scroll(direction: String, node: AccessibilityNodeInfo?): Boolean {
        if (node != null) {
            var cur: AccessibilityNodeInfo? = node
            var hops = 0
            while (cur != null && hops < 8) {
                if (cur.isScrollable) {
                    val action = when (direction) {
                        "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    }
                    if (cur.performAction(action)) return true
                    break
                }
                cur = cur.parent; hops++
            }
        }
        return swipe(direction)
    }

    /** "down" = ver o conteúdo de baixo (o dedo sobe). */
    fun swipe(direction: String): Boolean {
        val b = service.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        val w = b.width().toFloat(); val h = b.height().toFloat()
        return when (direction) {
            "down" -> gesture(w / 2, h * 0.72f, w / 2, h * 0.30f, 350)
            "up" -> gesture(w / 2, h * 0.30f, w / 2, h * 0.72f, 350)
            "right" -> gesture(w * 0.80f, h / 2, w * 0.20f, h / 2, 300)
            "left" -> gesture(w * 0.20f, h / 2, w * 0.80f, h / 2, 300)
            else -> false
        }
    }

    fun tapXY(x: Float, y: Float): Boolean = gesture(x, y, x, y, 60)

    /** Pinça com dois dedos no centro da tela (zoom). */
    fun pinch(zoomIn: Boolean): Boolean {
        val b = service.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        val cx = b.width() / 2f; val cy = b.height() / 2f
        val near = b.width() * 0.06f; val far = b.width() * 0.30f
        val s = if (zoomIn) near else far
        val e = if (zoomIn) far else near
        val p1 = Path().apply { moveTo(cx - s, cy); lineTo(cx - e, cy) }
        val p2 = Path().apply { moveTo(cx + s, cy); lineTo(cx + e, cy) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 400))
            .addStroke(GestureDescription.StrokeDescription(p2, 0, 400))
            .build()
        return dispatch(g, 400)
    }

    fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return dispatch(g, durationMs)
    }

    private fun dispatch(g: GestureDescription, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = service.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }, null)
        if (!dispatched) return false
        latch.await(durationMs + 2000, TimeUnit.MILLISECONDS)
        return ok
    }

    // ---------- sistema ----------

    fun global(action: Int): Boolean = service.performGlobalAction(action)

    fun back() = global(AccessibilityService.GLOBAL_ACTION_BACK)
    fun home() = global(AccessibilityService.GLOBAL_ACTION_HOME)
    fun recents() = global(AccessibilityService.GLOBAL_ACTION_RECENTS)
    fun notifications() = global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
    fun quickSettings() = global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
    fun takeScreenshotToGallery() = global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)

    data class AppEntry(val label: String, val norm: String, val pkg: String)

    fun installedApps(): List<AppEntry> {
        val pm = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            .map {
                val label = it.loadLabel(pm).toString()
                AppEntry(label, normalize(label), it.activityInfo.packageName)
            }
            .distinctBy { it.pkg }
    }

    /** Procura o app pelo nome falado. strict = só aceita casamento quase exato. */
    fun findApp(name: String, strict: Boolean): AppEntry? {
        val q = normalize(name).removePrefix("app ").removePrefix("aplicativo ").trim()
        if (q.isEmpty()) return null
        val apps = installedApps()
        apps.firstOrNull { it.pkg == name.trim() }?.let { return it }
        apps.firstOrNull { it.norm == q }?.let { return it }
        ALIASES[q]?.let { alias -> apps.firstOrNull { a -> alias.any { a.pkg == it || a.norm == it } }?.let { return it } }
        if (strict) return null
        apps.filter { it.norm.startsWith(q) || q.startsWith(it.norm) }.minByOrNull { it.norm.length }?.let { return it }
        return apps.filter { it.norm.contains(q) }.minByOrNull { it.norm.length }
    }

    fun launch(app: AppEntry): Boolean {
        val i = service.packageManager.getLaunchIntentForPackage(app.pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try { service.startActivity(i); true } catch (_: Exception) { false }
    }

    fun openUri(uri: String): Boolean {
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            service.startActivity(i); true
        } catch (_: Exception) { false }
    }

    fun openSettings(action: String): Boolean = try {
        service.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    fun setAlarm(hour: Int, minute: Int, label: String? = null): Boolean = try {
        service.startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
            .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
            .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
            .apply { if (!label.isNullOrBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    fun setTimer(seconds: Int, label: String? = null): Boolean = try {
        service.startActivity(Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
            .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
            .apply { if (!label.isNullOrBlank() && label != "Jarvis") putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (_: Exception) { false }

    fun copyText(text: String) {
        val cm = service.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Jarvis", text))
    }

    fun torch(on: Boolean): Boolean {
        return try {
            val cm = service.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return false
            cm.setTorchMode(id, on); true
        } catch (_: Exception) { false }
    }

    fun volume(up: Boolean) {
        val am = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    companion object {
        fun normalize(s: String): String {
            val n = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
                .replace("\\p{M}+".toRegex(), "")
            return n.replace("[^a-z0-9 ]".toRegex(), " ").replace("\\s+".toRegex(), " ").trim()
        }

        /** Nomes falados comuns → pacotes ou rótulos normalizados. */
        val ALIASES = mapOf(
            "maps" to listOf("com.google.android.apps.maps"),
            "google maps" to listOf("com.google.android.apps.maps"),
            "mapa" to listOf("com.google.android.apps.maps"),
            "mapas" to listOf("com.google.android.apps.maps"),
            "zap" to listOf("com.whatsapp"),
            "whats" to listOf("com.whatsapp"),
            "whatsapp" to listOf("com.whatsapp"),
            "insta" to listOf("com.instagram.android"),
            "youtube" to listOf("com.google.android.youtube"),
            "x" to listOf("com.twitter.android"),
            "twitter" to listOf("com.twitter.android"),
            "relogio" to listOf("com.sec.android.app.clockpackage", "com.google.android.deskclock"),
            "camera" to listOf("com.sec.android.app.camera"),
            "configuracoes" to listOf("com.android.settings"),
            "ajustes" to listOf("com.android.settings"),
            "galeria" to listOf("com.sec.android.gallery3d"),
            "calculadora" to listOf("com.sec.android.app.popupcalculator"),
            "chrome" to listOf("com.android.chrome"),
            "spotify" to listOf("com.spotify.music"),
            "agenda" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
            "calendario" to listOf("com.samsung.android.calendar", "com.google.android.calendar"),
            "telefone" to listOf("com.samsung.android.dialer", "com.google.android.dialer"),
            "mensagens" to listOf("com.samsung.android.messaging", "com.google.android.apps.messaging"),
            "teams" to listOf("com.microsoft.teams"),
            "outlook" to listOf("com.microsoft.office.outlook"),
            "dji" to listOf("dji.go.v5", "dji.pilot2")
        )
    }
}
