package com.wesley.carhome

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config as RoboConfig

/** v125: o Tailscale ligado sozinho (o pedido de conectar, o mesmo que o Tasker manda). */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V125Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun oPedido() {
        val i = TailscaleVpn.connectIntent()
        assertEquals("com.tailscale.ipn.CONNECT_VPN", i.action)
        assertEquals("com.tailscale.ipn", i.component?.packageName)
        assertEquals("com.tailscale.ipn.IPNReceiver", i.component?.className)
    }

    /** Sem o Tailscale instalado, nada é pedido (e nada quebra). */
    @Test
    fun semTailscale() {
        assertTrue(Config(app).tailscaleAuto)
        assertFalse(TailscaleVpn.ask(app, "teste"))
        TailscaleVpn.ensure(app, "teste")
    }

    /** A câmera abre sozinha quando o portão é acionado pelo carro; já aberta, o prazo recomeça; de ré, espera sair. */
    @Test
    fun cameraNoPortao() {
        assertTrue(Config(app).cameraOnGate)
        val c = CameraJanela
        assertEquals(CameraJanela.GateAuto.OPEN, c.gateAuto(optionOn = true, configured = true, isOpen = false, reversing = false))
        assertEquals(CameraJanela.GateAuto.RENEW, c.gateAuto(optionOn = true, configured = true, isOpen = true, reversing = false))
        assertEquals(CameraJanela.GateAuto.WAIT_REVERSE, c.gateAuto(optionOn = true, configured = true, isOpen = false, reversing = true))
        assertEquals(CameraJanela.GateAuto.SKIP, c.gateAuto(optionOn = false, configured = true, isOpen = false, reversing = false))
        assertEquals(CameraJanela.GateAuto.SKIP, c.gateAuto(optionOn = true, configured = false, isOpen = false, reversing = false))
        // sem a câmera configurada, o portão acionado não abre nada (e não quebra)
        c.openForGate(app, "teste")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertFalse(c.isOpen)
    }

    /** Com ele instalado, o pedido sai; com a opção desligada em Configurações, não. */
    @Test
    fun comTailscale() {
        shadowOf(app.packageManager).installPackage(
            PackageInfo().apply {
                packageName = TailscaleVpn.PKG
                applicationInfo = ApplicationInfo().apply { packageName = TailscaleVpn.PKG }
            },
        )
        assertTrue(TailscaleVpn.ask(app, "teste"))
        assertTrue(shadowOf(app).broadcastIntents.any { it.action == TailscaleVpn.CONNECT && it.component?.className == TailscaleVpn.RECEIVER })
        Config(app).tailscaleAuto = false
        assertFalse(TailscaleVpn.ask(app, "teste"))
    }
}
