package com.wesley.carhome

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 85, a auditoria do registro de 13/12 (22:17) nos serviços: a leitura das telas dos outros apps fora da thread
 * da tela e sem devolver lista pela metade, o relógio da central pulando, o desligar do carro perdido quando a BYD fecha
 * o app, os avisos de carro ligado repetidos, a conversa do Jarvis do trabalho pelo número ou nome exato e o registro
 * sem coordenadas nem nome de outras conversas.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V85ServicosTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** A leitura demorou mais que o prazo: volta nada (nunca uma lista que a outra thread ainda está enchendo). */
    @Test
    fun leituraDaTelaQueDemoraNaoDevolveListaPelaMetade() {
        val ht = HandlerThread("telas-teste").apply { start() }
        try {
            val h = Handler(ht.looper)
            val sawLate = AtomicBoolean(false)
            val slow = WhatsAppSender.runOn(h, 100L) { late ->
                val out = mutableListOf("a")
                Thread.sleep(400)
                out.add("b")
                sawLate.set(late.get())
                out.toList()
            }
            assertNull(slow)
            // o bloco atrasado ficou sabendo que quem pediu desistiu (não toca em nada depois disso)
            Thread.sleep(600)
            assertTrue(sawLate.get())

            // rápido: a lista inteira
            val fast = WhatsAppSender.runOn(h, 2_000L) { _ -> listOf("x", "y") }
            assertEquals(listOf("x", "y"), fast)

            // um erro dentro do bloco não derruba quem pediu
            assertNull(WhatsAppSender.runOn<String>(h, 2_000L) { _ -> throw IllegalStateException("tela sumiu") })
        } finally {
            ht.quitSafely()
        }
    }

    /** O envio armado desiste se a tela ficar 5 s fora do WhatsApp depois de ele ter aparecido. */
    @Test
    fun envioArmadoDesisteQuandoATelaSaiDoWhatsApp() {
        val pk = WhatsAppSender.WHATSAPP_PACKAGES
        // ainda não apareceu: esperando o WhatsApp abrir, não conta
        assertEquals(WhatsAppSender.Away.NONE, WhatsAppSender.leftApp(pk, "com.waze", false, 0L, 10_000L))
        assertEquals(WhatsAppSender.Away.SEEN, WhatsAppSender.leftApp(pk, "com.whatsapp.w4b", false, 0L, 10_000L))
        assertEquals(WhatsAppSender.Away.NONE, WhatsAppSender.leftApp(pk, "com.whatsapp.w4b", true, 0L, 10_000L))
        // saiu: começa a contar; volta antes de 5 s, zera
        assertEquals(WhatsAppSender.Away.STARTED, WhatsAppSender.leftApp(pk, "com.wesley.carhome", true, 0L, 20_000L))
        assertEquals(WhatsAppSender.Away.NONE, WhatsAppSender.leftApp(pk, "com.wesley.carhome", true, 20_000L, 23_000L))
        assertEquals(WhatsAppSender.Away.SEEN, WhatsAppSender.leftApp(pk, "com.whatsapp", true, 20_000L, 23_000L))
        // 5 s fora: desiste
        assertEquals(WhatsAppSender.Away.GIVE_UP, WhatsAppSender.leftApp(pk, "com.wesley.carhome", true, 20_000L, 25_000L))
        assertEquals(WhatsAppSender.Away.NONE, WhatsAppSender.leftApp(pk, null, true, 20_000L, 99_000L))
    }

    /** Desarmar: quem espera o envio fica sabendo na hora que não saiu, e nada fica "a caminho". */
    @Test
    fun desarmarLiberaQuemEspera() {
        WhatsAppSender.arm(60_000L)
        assertFalse(WhatsAppSender.armedDone())
        WhatsAppSender.disarm()
        assertTrue(WhatsAppSender.armedDone())
        val t0 = System.nanoTime()
        assertFalse(WhatsAppSender.awaitSent(5_000L))
        // não esperou os 5 s
        assertTrue((System.nanoTime() - t0) / 1_000_000L < 2_000L)
        assertFalse(LogShare.busy())
    }

    /** Horas guardadas: uma diferença negativa (o relógio voltou, a central reiniciou) conta como antiga. */
    @Test
    fun relogioVoltandoNaoBloqueia() {
        assertFalse(KeepAlive.recentWithin(0L, 50_000L, 60_000L)) // nunca
        assertTrue(KeepAlive.recentWithin(10_000L, 50_000L, 60_000L))
        assertFalse(KeepAlive.recentWithin(10_000L, 70_000L, 60_000L))
        assertFalse(KeepAlive.recentWithin(10_000L, 69_999L + 1L, 60_000L))
        // o relógio voltou uma hora: antes ficava "destravei há pouco" por uma hora
        assertFalse(KeepAlive.recentWithin(5_000_000L, 5_000_000L - 3_600_000L, 3 * 60_000L))
        // a hora guardada pela v84 (do relógio do carro) contra o relógio desde que a central ligou
        assertFalse(KeepAlive.recentWithin(1_765_000_000_000L, 3_000_000L, 60 * 60_000L))
    }

    /** Cada linha do registro sai com a hora no fuso de agora, e a mudança de relógio ou de fuso vira uma linha. */
    @Test
    fun registroNoFusoDeAgoraEMudancaDeRelogio() {
        val t = 1_765_000_000_000L
        val a = Registro.formatLine(t, 'I', "teste", "linha", TimeZone.getTimeZone("GMT-03:00"))
        val b = Registro.formatLine(t, 'I', "teste", "linha", TimeZone.getTimeZone("GMT-04:00"))
        val hourA = a.substring(6, 8).toInt()
        val hourB = b.substring(6, 8).toInt()
        assertEquals((hourA + 23) % 24, hourB)
        assertTrue(a, a.endsWith(" I [teste] linha"))

        val w = ClockWatch()
        val zone4 = -4 * 3_600_000
        val zone3 = -3 * 3_600_000
        assertNull(w.note(1_000_000_000L, 500_000L, zone4)) // a primeira só guarda
        assertNull(w.note(1_000_060_000L, 560_000L, zone4)) // um minuto depois, nada mudou
        val jump = w.note(1_000_120_000L - 3_600_000L, 620_000L, zone4)
        assertEquals("relógio da central mudou -3600 s", jump)
        assertNull(w.note(1_000_180_000L - 3_600_000L + 500L, 680_000L, zone4)) // meio segundo é só o atraso normal
        val zone = w.note(1_000_240_000L - 3_600_000L, 740_000L, zone3)
        assertEquals("fuso mudou de UTC-4 para UTC-3", zone)
        assertEquals("UTC+5:30", ClockWatch.utc(5 * 3_600_000 + 30 * 60_000))
        assertEquals("UTC-3:30", ClockWatch.utc(-(3 * 3_600_000 + 30 * 60_000)))
    }

    /** O cabeçalho do registro: sem as coordenadas da última posição e sem o nome de outras conversas. */
    @Test
    fun cabecalhoSemCoordenadasNemOutrasConversas() {
        val line = "22:10:01: -1.50000, -2.50000 (de 3 s atrás, gps) em Cidade Teste"
        val shown = Registro.locationLine(line)
        assertFalse(shown, shown.contains("1.50000") || shown.contains("2.50000"))
        assertTrue(shown, shown.contains("(posição conhecida)") && shown.contains("gps") && shown.contains("Cidade Teste"))

        Registro.init(app)
        val cfg = Config(app)
        cfg.saveLocation(line, "posição (de 3 s atrás, gps)")
        cfg.lastJarvisEvent = "18:27:58 notificação de \"Fulano de Tal\" ignorada (não é o contato do Jarvis)"
        cfg.logPrivate = false
        val text = Registro.export(app, null).readText()
        val header = text.substringBefore("== Registro do app ==")
        assertFalse(header, header.contains("1.50000") || header.contains("2.50000"))
        assertFalse(header, header.contains("Fulano"))
        assertTrue(header, header.contains("notificação de outra conversa ignorada"))
    }

    /** A tela de Configurações lê só o fim do registro, começando numa linha inteira. */
    @Test
    fun fimDoRegistroLeSoOFinal() {
        val f = File(app.filesDir, "fim-teste.txt")
        f.writeText((1..2000).joinToString("\n") { "linha número $it com algum texto para ocupar espaço" } + "\n")
        val tail = Registro.tailOf(f, 1024)
        assertTrue(tail.length <= 1024)
        assertTrue(tail, tail.startsWith("linha número "))
        assertTrue(tail, tail.trimEnd().endsWith("linha número 2000 com algum texto para ocupar espaço"))
        // arquivo pequeno: inteiro
        val small = File(app.filesDir, "pequeno-teste.txt").apply { writeText("a\nb\n") }
        assertEquals("a\nb\n", Registro.tailOf(small, 1024))
    }

    /** A conversa do Jarvis do trabalho: pelo número ou pelo nome exato (não qualquer conversa com "Jarvis" no nome). */
    @Test
    fun conversaDoJarvisPeloNumeroOuNomeExato() {
        assertTrue(JarvisListener.matchesJarvis("Jarvis", emptyList(), "Jarvis", ""))
        assertTrue(JarvisListener.matchesJarvis("jarvis ", emptyList(), "Jarvis", ""))
        assertTrue(JarvisListener.matchesJarvis("Jarvis (3 mensagens)", emptyList(), "Jarvis", ""))
        assertFalse(JarvisListener.matchesJarvis("Jarvis Equipe", emptyList(), "Jarvis", ""))
        assertFalse(JarvisListener.matchesJarvis("Grupo da obra: Jarvis", emptyList(), "Jarvis", ""))
        assertFalse(JarvisListener.matchesJarvis("WhatsApp Business", emptyList(), "Jarvis", ""))
        // pelo número (números de mentira), mesmo com outro nome na agenda
        assertTrue(JarvisListener.matchesJarvis("Assistente", listOf("0|5500912345678@s.whatsapp.net", null), "Jarvis", "+55 00 91234-5678"))
        assertFalse(JarvisListener.matchesJarvis("Assistente", listOf("0|5500987654321@s.whatsapp.net"), "Jarvis", "5500912345678"))
        assertFalse(JarvisListener.matchesJarvis("Jarvis", emptyList(), "", "5500912345678"))
        // v106 (auditoria SEG-07): um grupo com o nome exato do Jarvis (ou com o número dele dentro) não é o Jarvis
        assertFalse(JarvisListener.matchesJarvis("Jarvis", emptyList(), "Jarvis", "", group = true))
        assertFalse(JarvisListener.matchesJarvis("Assistente", listOf("0|5500912345678@s.whatsapp.net"), "Jarvis", "5500912345678", group = true))
    }

    /** Avisos de carro ligado: só os esperados, e o mesmo ligar por dois avisos conta uma vez. */
    @Test
    fun avisosDeCarroLigado() {
        val pkg = "com.wesley.carhome"
        assertEquals(BootReceiver.CAR_ON, BootReceiver.reasonFor(Intent.ACTION_BOOT_COMPLETED, pkg))
        assertEquals(BootReceiver.CAR_ON, BootReceiver.reasonFor("android.intent.action.QUICKBOOT_POWERON", pkg))
        assertNull(BootReceiver.reasonFor(Intent.ACTION_LOCKED_BOOT_COMPLETED, pkg))
        assertNull(BootReceiver.reasonFor("com.outro.app.QUALQUER", pkg))
        assertNull(BootReceiver.reasonFor("", pkg))
        // v106 (auditoria SEG-09): o "destravado" só pelo receptor protegido (o shell do ADB)
        assertNull(BootReceiver.reasonFor("$pkg.RELIGAR", pkg))
        assertEquals("destravado", BootReceiver.reasonFor("$pkg.RELIGAR", pkg, fromShell = true))
        assertEquals("app atualizado", BootReceiver.reasonFor(Intent.ACTION_MY_PACKAGE_REPLACED, pkg))
        assertNotNull(BootReceiver.reasonFor(Intent.ACTION_TIMEZONE_CHANGED, pkg))
        assertFalse(BootReceiver.duplicateCarOn(0L, 1_000L))
        assertTrue(BootReceiver.duplicateCarOn(1_000L, 31_000L))
        assertFalse(BootReceiver.duplicateCarOn(1_000L, 61_001L))
        // a central reiniciou (o relógio dela recomeça): não é repetição
        assertFalse(BootReceiver.duplicateCarOn(9_000_000L, 20_000L))
    }

    /** O desligar que a BYD esconde fechando o app: a primeira leitura do app reaberto vale como desligar. */
    @Test
    fun desligarVistoDepoisDeOAppReabrir() {
        val now = 10_000_000L
        assertTrue(CarWatch.offAfterRestart(null, false, now - 30_000L, now))
        assertFalse(CarWatch.offAfterRestart(true, false, now - 30_000L, now)) // o mesmo processo já viu
        assertFalse(CarWatch.offAfterRestart(null, true, now - 30_000L, now)) // ligado
        assertFalse(CarWatch.offAfterRestart(null, false, 0L, now)) // nunca visto ligado
        assertFalse(CarWatch.offAfterRestart(null, false, now - 120_000L, now)) // desligado há tempo
        assertFalse(CarWatch.offAfterRestart(null, false, now + 5_000L, now)) // central reiniciada

        assertEquals(true, CarWatch.parkedNow("P", 0.0))
        assertEquals(true, CarWatch.parkedNow("P", null))
        assertEquals(false, CarWatch.parkedNow("P", 12.0))
        assertEquals(false, CarWatch.parkedNow("D", 0.0))
        assertNull(CarWatch.parkedNow(null, 0.0))
        assertTrue(CarWatch.justParked(false, true))
        assertFalse(CarWatch.justParked(null, true)) // a primeira leitura do app não conta
        assertFalse(CarWatch.justParked(true, true))
        assertFalse(CarWatch.justParked(false, null))
    }

    /** O motor no registro: o "estado de energia" (troca a cada minuto) sozinho não faz linha nova. */
    @Test
    fun motorSemOEstadoDeEnergiaNaConta() {
        fun reading(estado: Int, motor: Int = 1) = CarState(
            org.json.JSONObject().put("modo_energia", 1).put("motor_rpm", 0).put("motor_estado", motor)
                .put("gerando", 0).put("estado_energia", estado),
        )
        EngineLog.forget()
        assertNotNull(EngineLog.line(reading(2), full = true))
        assertNull(EngineLog.line(reading(5), full = true))
        assertNull(EngineLog.line(reading(0), full = true))
        val changed = EngineLog.line(reading(0, motor = 3), full = true)
        assertNotNull(changed)
        assertTrue(changed!!, changed.contains("estado de energia 0"))
        EngineLog.forget()
    }

    /** Só um prazo de verdade conta como "o carro demorou" (o sinal de luz e o painel têm prazo curto de propósito). */
    @Test
    fun soPrazoLongoContaComoDemora() {
        assertFalse(CarLink.countsAsSlow(1_500))
        assertFalse(CarLink.countsAsSlow(2_500))
        assertFalse(CarLink.countsAsSlow(3_000))
        assertTrue(CarLink.countsAsSlow(5_000))
        assertTrue(CarLink.countsAsSlow(15_000))
    }

    /** O roteiro do destravar: o valor fica entre aspas simples dentro do roteiro (o "$" de classes internas não muda). */
    @Test
    fun aspasDoRoteiroDoDestravar() {
        assertEquals("'\\''a/.B\$C:d/e.F'\\''", LocalAdb.shellQuoteInner("a/.B\$C:d/e.F"))
        assertEquals("'\\''semaspas'\\''", LocalAdb.shellQuoteInner("sem'aspas"))
    }
}
