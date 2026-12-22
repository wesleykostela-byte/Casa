package com.wesley.casanatv

import com.wesley.nuvem.PortaoCliente
import com.wesley.nuvem.PortaoFio
import com.wesley.nuvem.PortaoFio.Houve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * v17: o app da TV de verdade, instalado num Android (emulador), entre o lado do carro e um módulo de mentira que rodam aqui no
 * computador: a porta aberta pelo serviço, a chave que os dois tiram da mesma configuração e o portão contado pulso a pulso.
 * Só roda com NO_APARELHO=1 e um emulador ligado (verificar-tv.yml). Todas as chaves são inventadas.
 */
class NoAparelhoTest {
    private fun cmd(vararg c: String, seg: Long = 60): String {
        val p = ProcessBuilder(*c).redirectErrorStream(true).start()
        val t = p.inputStream.bufferedReader().readText()
        p.waitFor(seg, TimeUnit.SECONDS)
        return t.trim()
    }

    private fun adb(vararg c: String, seg: Long = 60) = cmd("adb", *c, seg = seg)
    private fun sh(c: String) = adb("shell", c)

    private fun ate(ms: Long, f: () -> Boolean): Boolean {
        val fim = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < fim) { if (f()) return true; Thread.sleep(100) }
        return f()
    }

    private fun foto(nome: String) {
        val dir = File("build/fotos").apply { mkdirs() }
        ProcessBuilder("adb", "exec-out", "screencap", "-p").redirectOutput(File(dir, "$nome.png")).start().waitFor(30, TimeUnit.SECONDS)
    }

    @Test
    fun oCarroMexeNoPortaoPelaTvDeVerdade() {
        assumeTrue(System.getenv("NO_APARELHO") == "1")
        val pkg = "com.wesley.casanatv"
        val apk = File("build/outputs/apk/debug/app-debug.apk")
        println(adb("root")); Thread.sleep(3_000); adb("wait-for-device")
        println(adb("install", "-r", "-g", apk.path, seg = 240))
        // a configuração que a página do celular gravaria, com o módulo já conhecido (o endereço 10.0.2.2 é este computador)
        sh("am start -n $pkg/.MainActivity"); Thread.sleep(6_000)
        sh("am force-stop $pkg")
        val local = "{&quot;id&quot;:&quot;${ModuloFalso.ID}&quot;,&quot;chave&quot;:&quot;${ModuloFalso.CHAVE}&quot;,&quot;dps&quot;:{&quot;gate1&quot;:1,&quot;gate1_fca&quot;:101,&quot;gate1_fcf&quot;:102},&quot;ip&quot;:&quot;10.0.2.2&quot;,&quot;versao&quot;:&quot;3.3&quot;}"
        val xml = File.createTempFile("ajustes", ".xml").apply {
            writeText(
                "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n" +
                    mapOf(
                        "tuya_url" to "http://10.0.2.2:9", "tuya_id" to "id-falso", "tuya_secret" to "segredo-falso", "portao_id" to ModuloFalso.ID,
                        "portao_codigo" to "gate1", "portao_local" to local,
                    ).entries.joinToString("") { "<string name=\"${it.key}\">${it.value}</string>\n" } +
                    "<boolean name=\"cam_v2\" value=\"true\" />\n</map>\n",
            )
        }
        println(adb("push", xml.path, "/data/local/tmp/tv.xml"))
        val dono = sh("stat -c %U /data/data/$pkg")
        println(sh("cp /data/local/tmp/tv.xml /data/data/$pkg/shared_prefs/tv.xml && chown $dono:$dono /data/data/$pkg/shared_prefs/tv.xml && chmod 660 /data/data/$pkg/shared_prefs/tv.xml && restorecon /data/data/$pkg/shared_prefs/tv.xml; ls -la /data/data/$pkg/shared_prefs"))

        ModuloFalso(TuyaLocal.PORTA).use { mod ->
            sh("logcat -c")
            println(sh("am start -n $pkg/.MainActivity"))
            println(adb("forward", "tcp:18555", "tcp:${PortaoFio.PORTA}"))
            val chave = PortaoFio.chave("id-falso", "segredo-falso", ModuloFalso.ID)
            val mudancas = AtomicInteger()
            val carro = PortaoCliente({ "127.0.0.1" to 18555 }, { chave }, aoMudar = { mudancas.incrementAndGet() }, diz = { println("   carro: $it") })
            carro.ligar()
            try {
                val pronto = ate(60_000) { carro.pronto }
                if (!pronto) println(sh("logcat -d -t 300 *:W"))
                assertTrue(carro.motivo, pronto)
                val v = carro.perguntar()!!
                println("   leu em ${carro.demora} ms: ${v.valores}")
                assertEquals(mapOf("gate1" to false, "gate1_fca" to true, "gate1_fcf" to false), v.valores)
                // abre: um comando no módulo, confirmado
                val t0 = System.nanoTime()
                assertEquals(Houve.CONFIRMOU, carro.mandar("gate1", true).houve)
                println("   abriu em ${(System.nanoTime() - t0) / 1_000_000} ms")
                assertEquals(1, mod.comandos.get())
                mod.mudar(101, false)
                assertTrue("o carro vê o portão sair do fechado", ate(5_000) { carro.agora()?.valores?.get("gate1_fca") == false })
                Thread.sleep(1_500)
                foto("tv_portao_aberto")
                sh("uiautomator dump /sdcard/t.xml"); val tela = sh("cat /sdcard/t.xml")
                assertTrue("a TV mostra quem abriu", tela.contains("Aberto pelo carro"))
                // com a chave de outra casa, não entra
                val outro = PortaoCliente({ "127.0.0.1" to 18555 }, { PortaoFio.chave("id-falso", "outro", ModuloFalso.ID) })
                outro.ligar()
                Thread.sleep(2_000)
                assertTrue(outro.motivo, !outro.pronto && outro.motivo.contains("não é a mesma"))
                outro.desligar()
                // o módulo some e volta: a TV conta, e o carro volta a usar
                mod.derrubar()
                assertTrue("volta sozinho", ate(30_000) { carro.pronto })
                // o vigia da TV: a tela Configurar com o carro ligado
                sh("input keyevent 82"); Thread.sleep(2_500)
                foto("tv_configurar")
                // fecha
                assertEquals(Houve.CONFIRMOU, carro.mandar("gate1", false).houve)
                assertEquals(2, mod.comandos.get())
                val quedas = sh("logcat -d -b crash")
                assertTrue(quedas, !quedas.contains(pkg))
            } finally {
                carro.desligar()
            }
        }
    }
}
