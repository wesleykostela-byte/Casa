package com.wesley.carhome

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import org.robolectric.annotation.Config as RoboConfig

/**
 * Monta a tela principal (deitada e em pé) com dados de exemplo, sem a central, e salva uma imagem
 * de cada caso em app/build/telas. Também falha se faltar um id ou se um id tiver o tipo errado
 * num dos dois desenhos.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [34], application = Application::class)
class TelaPrincipalTest {

    // 11/12/2026, 08:30 (fixo, para as imagens saírem sempre iguais)
    private val now = java.util.Calendar.getInstance().apply { set(2026, 11, 11, 8, 30, 0) }.timeInMillis
    private val minute = 60_000L

    @Test
    @RoboConfig(qualifiers = "w1280dp-h640dp-land-mdpi")
    fun deitadaPortaoAberto() = render("1-deitada-aberto") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setChip(ui.chipPlace, "Vilhena", null)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange("Você disse: o portão fechou?", "Não. O portão está aberto há 3 minutos.", muted = false)
        ui.showWork(JarvisListener.WorkMessage("Reunião confirmada às 14h, na sala 2.", now - 4 * minute), now)
        ui.showGate(GateInfo(GateInfo.State.OPEN, since = now - 3 * minute), "A 40 m de casa.", far = false, armed = null, now = now)
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h640dp-land-mdpi")
    fun deitadaLongeDeCasa() = render("2-deitada-longe") { ui ->
        ui.setChip(ui.chipWheel, "Volante parado", MainScreen.Tone.OFF)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setChip(ui.chipPlace, null, null)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(
            "Você disse: tem pizzaria perto?",
            "Achei três: Pizzaria Bella, Forno a Lenha e Don Mario. Qual você quer?\n" +
                "1. Pizzaria Bella, Centro, aberta até 23h\n2. Forno a Lenha, 4,6 estrelas\n3. Don Mario, entrega rápida",
            muted = false,
        )
        ui.showWork(null, now)
        ui.showGate(
            GateInfo(GateInfo.State.CLOSED, since = now - 14 * 60 * minute),
            "A 3,2 km de casa. Abre e fecha só a até 500 m.", far = true, armed = null, now = now,
        )
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h640dp-land-mdpi")
    fun deitadaAbrindoPensando() = render("3-deitada-abrindo") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setChip(ui.chipPlace, "Vilhena", null)
        ui.setOrb(OrbView.Mode.THINKING, "Pensando…\ntoque para cancelar")
        ui.showExchange("Você disse: abre o portão e me diz o tempo amanhã", "…", muted = true)
        ui.showWork(JarvisListener.WorkMessage(
            "Relatório de obras atualizado. As obras da prestadora com prazo vencido estão marcadas em vermelho na planilha, " +
                "e a fiscalização ficou para sexta.", now - 26 * 60 * minute,
        ), now)
        ui.showGate(GateInfo(GateInfo.State.OPENING, since = now - 5_000L), "A 20 m de casa.", far = false, armed = true, now = now)
    }

    @Test
    @RoboConfig(qualifiers = "w720dp-h1280dp-port-mdpi")
    fun emPe() = render("4-em-pe") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setChip(ui.chipPlace, "Vilhena", null)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(null, "Bom dia.", muted = false)
        ui.showWork(JarvisListener.WorkMessage("Reunião confirmada às 14h, na sala 2.", now - 42 * minute), now)
        ui.showGate(GateInfo(GateInfo.State.CLOSED, since = now - 21 * minute), "A 15 m de casa.", far = false, armed = false, now = now)
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h640dp-land-mdpi")
    fun deitadaSemLeitura() = render("5-deitada-sem-leitura") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão sem conexão", MainScreen.Tone.OFF)
        ui.setChip(ui.chipPlace, null, null)
        ui.setOrb(OrbView.Mode.LISTENING, "Ouvindo…\ntoque para parar")
        ui.showExchange(null, "Boa noite.", muted = false)
        ui.showWork(null, now)
        ui.showGate(GateInfo(GateInfo.State.OFFLINE, note = "O módulo do portão está sem internet."), null, far = false, armed = null, now = now)
    }

    /** A tela de verdade (MainActivity): abre, gira para em pé e fecha sem travar. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h640dp-land-mdpi")
    fun atividadeAbreGiraEFecha() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        save("6-atividade-deitada", controller.get().findViewById(R.id.root))
        RuntimeEnvironment.setQualifiers("w720dp-h1280dp-port-mdpi")
        controller.configurationChange()
        save("7-atividade-em-pe", controller.get().findViewById(R.id.root))
        controller.pause().stop().destroy()
    }

    private fun render(name: String, fill: (MainScreen) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val ctx = ContextThemeWrapper(app, R.style.Theme_CarHome)
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null)
        val ui = MainScreen(root)
        fill(ui)
        val dm = ctx.resources.displayMetrics
        // presa numa janela, como na central: só assim os ícones "start" dos textos são resolvidos
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        host.setContentView(root, ViewGroup.LayoutParams(dm.widthPixels, dm.heightPixels))
        save(name, root)
    }

    private fun save(name: String, root: View) {
        val dm = root.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${w}x$h")
    }
}
