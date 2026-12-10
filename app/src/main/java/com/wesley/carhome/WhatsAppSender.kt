package com.wesley.carhome

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Serviço de acessibilidade que só faz uma coisa: quando o app acabou de abrir
 * uma conversa do WhatsApp com a mensagem já escrita, aperta o botão "Enviar"
 * e volta para o Casa no Carro. Fora desse momento ele não faz nada.
 */
class WhatsAppSender : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!armed) return
        if (System.currentTimeMillis() > deadline) { armed = false; return }
        val pkg = event?.packageName?.toString() ?: return
        if (pkg !in WHATSAPP_PACKAGES) return
        val root = rootInActiveWindow ?: return

        val button = root.findAccessibilityNodeInfosByViewId("$pkg:id/send")
            ?.firstOrNull { it.isEnabled }
            ?: findByDescription(root)
            ?: return

        armed = false
        val clicked = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (clicked) latch?.countDown()

        // sai da conversa, senão o WhatsApp não gera a notificação da resposta
        handler.postDelayed({
            val back = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            try { startActivity(back) } catch (e: Exception) { performGlobalAction(GLOBAL_ACTION_HOME) }
        }, 900)
    }

    private fun findByDescription(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        val desc = node.contentDescription?.toString()?.trim()?.lowercase()
        if (node.isClickable && node.isEnabled && (desc == "enviar" || desc == "send")) return node
        for (i in 0 until node.childCount) {
            findByDescription(node.getChild(i), depth + 1)?.let { return it }
        }
        return null
    }

    override fun onInterrupt() {}

    companion object {
        val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

        @Volatile private var armed = false
        @Volatile private var deadline = 0L
        @Volatile private var latch: CountDownLatch? = null

        /** Prepara o serviço para apertar "Enviar" na próxima tela do WhatsApp. */
        fun arm(timeoutMs: Long = 15_000) {
            latch = CountDownLatch(1)
            deadline = System.currentTimeMillis() + timeoutMs
            armed = true
        }

        /** Espera a confirmação de que o botão foi apertado. */
        fun awaitSent(timeoutMs: Long): Boolean {
            val ok = latch?.await(timeoutMs, TimeUnit.MILLISECONDS) ?: false
            if (!ok) armed = false
            return ok
        }

        fun isEnabled(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabled.contains(ctx.packageName + "/")
        }
    }
}
