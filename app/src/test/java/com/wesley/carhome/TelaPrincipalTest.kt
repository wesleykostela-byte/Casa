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
@RoboConfig(sdk = [29, 34], application = Application::class)
class TelaPrincipalTest {

    // 11/12/2026, 08:30 (fixo, para as imagens saírem sempre iguais)
    private val now = java.util.Calendar.getInstance().apply { set(2026, 11, 11, 8, 30, 0) }.timeInMillis
    private val minute = 60_000L

    // As telas deitadas são desenhadas em 1280 x 604 dp: a área do app de verdade na central, sem a barra de cima (56 dp) e a
    // de baixo (60 dp) da BYD (registro de 13/12, janelas da acessibilidade). Em pé, 720 x 1164 dp (as mesmas barras).
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaPortaoAberto() = render("1-deitada-aberto") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setChip(ui.chipWeather, Weather.chip(fakeForecast()), null)
        ui.setChip(ui.chipPlace, "Vilhena", null)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange("Você disse: o portão fechou?", "Não. O portão está aberto há 3 minutos.", muted = false)
        ui.showDash("Sexta-feira, 11 de dezembro, 08:30", fakeCar(alert = false), null)
        ui.showWork(JarvisListener.WorkMessage("Reunião confirmada às 14h, na sala 2.", now - 4 * minute), now)
        ui.showGate(GateInfo(GateInfo.State.OPEN, since = now - 3 * minute), "A 40 m de casa.", far = false, armed = null, now = now)
    }

    /**
     * A leitura do carro parou há alguns segundos (em 12/12 a velocidade ficou presa em 84 km/h): a velocidade fica
     * apagada e o motor aparece "sem leitura", em vez de parecerem atuais. Bateria e tanque vêm da leitura do painel.
     */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaLeituraParada() = render("17-deitada-leitura-parada") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(null, "Boa tarde.", muted = false, greeting = true)
        val live = CarState(
            org.json.JSONObject().put("lido_em", now).put("energia", 3).put("velocidade", 84.0).put("marcha", "D")
                .put("motor_rpm", 2100).put("bateria", 31.0).put("tanque", 58),
        )
        ui.showDash("Sábado, 12 de dezembro, 16:20", fakeCar(alert = false), null, live = live, stale = true)
        ui.showWork(null, now)
        ui.showGate(GateInfo(GateInfo.State.CLOSED, since = now - 90 * minute), "A 712 km de casa.", far = true, armed = null, now = now)
        val speed = ui.root.findViewById<android.widget.TextView>(R.id.tvDashSpeed)
        check(speed.text.toString() == "84") { "velocidade: ${speed.text}" }
        check(speed.currentTextColor != ui.root.context.getColor(R.color.text)) { "a velocidade parada devia estar apagada" }
        val battery = ui.root.findViewById<android.widget.TextView>(R.id.tvDashBattery).text.toString()
        check(battery == "31%") { "bateria do painel: $battery" }
    }

    /** Portão basculante marcado à mão como fechado (o sensor não tinha avisado). */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaPortaoMarcadoAMao() = render("13-deitada-marcado-a-mao") { ui ->
        ui.setGateStyle(true)
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(null, "Marquei o portão como fechado. Só corrigi a tela: o portão não foi acionado.", muted = true)
        ui.showWork(null, now)
        ui.showGate(GateInfo(GateInfo.State.CLOSED, since = now - 2 * minute, manual = true), "A 1,2 km de casa.", far = false, armed = null, now = now)
        val since = ui.root.findViewById<android.widget.TextView>(R.id.tvGateSince).text.toString()
        check(since == "marcado à mão (08:28)") { "linha do portão: $since" }
    }

    /** Fechou pelo Jarvis e o sensor de fechado não avisou: a tela diz isso, em vez de só "Aberto". */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaFechamentoSemConfirmacao() = render("14-deitada-sem-confirmacao") { ui ->
        ui.setGateStyle(true)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(null, "Fechando o portão.", muted = true)
        ui.showWork(null, now)
        val note = "Fechei às 08:11, mas o sensor não confirmou. Se fechou, toque aqui."
        ui.showGate(GateInfo(GateInfo.State.OPEN, since = now - 20 * minute, note = note), "A 2 km de casa.", far = true, armed = null, now = now)
        val since = ui.root.findViewById<android.widget.TextView>(R.id.tvGateSince).text.toString()
        check(since == note) { "linha do portão: $since" }
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaLongeDeCasa() = render("2-deitada-longe") { ui ->
        ui.setChip(ui.chipWheel, "Volante parado", MainScreen.Tone.OFF)
        ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        ui.setCarChip("Pneu com pressão baixa", alert = true)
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
            "A 3,2 km de casa. Abre e fecha só a até 500 m.", far = true, armed = null, now = now, remoteOffer = true,
        )
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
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
    @RoboConfig(qualifiers = "w720dp-h1164dp-port-mdpi")
    fun emPe() = render("4-em-pe") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        // em pé, com um alerta do carro na barra, o "Portão conectado" sai (como a MainActivity faz)
        ui.setChip(ui.chipGate, null, null)
        ui.setCarChip("Pneu com pressão baixa", alert = true)
        ui.setChip(ui.chipWeather, "31°, poucas nuvens", null)
        ui.setChip(ui.chipPlace, null, null)
        ui.setOrb(OrbView.Mode.IDLE, "Toque para falar\nou dois toques no mudo")
        ui.showExchange(null, "Bom dia.", muted = false, greeting = true)
        ui.showDash("Sexta-feira, 11 de dezembro, 08:30", fakeCar(alert = true), null)
        ui.showWork(JarvisListener.WorkMessage("Reunião confirmada às 14h, na sala 2.", now - 42 * minute), now)
        ui.showGate(GateInfo(GateInfo.State.CLOSED, since = now - 21 * minute), "A 15 m de casa.", far = false, armed = false, now = now)
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun deitadaSemLeitura() = render("5-deitada-sem-leitura") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.setChip(ui.chipGate, "Portão sem conexão", MainScreen.Tone.OFF)
        ui.setChip(ui.chipPlace, null, null)
        ui.setOrb(OrbView.Mode.LISTENING, "Ouvindo…\ntoque para parar")
        ui.showExchange(null, "Boa noite.", muted = false, greeting = true)
        // andando: marcha D e velocidade da leitura rápida
        val quick = CarState(org.json.JSONObject().put("lido_em", now).put("velocidade", 62.4).put("marcha", "D").put("energia", 3))
        ui.showDash("Sexta-feira, 11 de dezembro, 08:30", fakeCar(alert = false), quick)
        ui.showWork(null, now)
        ui.showGate(GateInfo(GateInfo.State.OFFLINE, note = "O módulo do portão está sem internet."), null, far = false, armed = null, now = now)
    }

    /** A janela da previsão do tempo, com uma resposta do Open-Meteo montada aqui. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun previsaoDoTempo() {
        val app = RuntimeEnvironment.getApplication()
        val ctx = ContextThemeWrapper(app, R.style.Theme_CarHome)
        val root = LayoutInflater.from(ctx).inflate(R.layout.dialog_tempo, null)
        val f = fakeForecast()
        WeatherPanel(root).fill(f, now)
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        host.setContentView(root, ViewGroup.LayoutParams(860, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(860, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        root.layout(0, 0, 860, root.measuredHeight)
        val bmp = Bitmap.createBitmap(860, root.measuredHeight, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "8-previsao.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // o texto que o Claude recebe da ferramenta previsao_do_tempo
        File(dir, "tempo-resumo.txt").writeText(Weather.summary(f, now))
    }

    /** A janela dos dados do carro, com uma leitura como a que o ajudante devolve. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun dadosDoCarro() = carPanel("9-carro", fakeCar(alert = false))

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun dadosDoCarroComAlerta() = carPanel("10-carro-alerta", fakeCar(alert = true))

    private fun carPanel(name: String, s: CarState) {
        val app = RuntimeEnvironment.getApplication()
        val ctx = ContextThemeWrapper(app, R.style.Theme_CarHome)
        val root = LayoutInflater.from(ctx).inflate(R.layout.dialog_carro, null)
        CarPanel(root).fill(s)
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        host.setContentView(root, ViewGroup.LayoutParams(860, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.measure(
            View.MeasureSpec.makeMeasureSpec(860, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        root.layout(0, 0, 860, root.measuredHeight)
        val bmp = Bitmap.createBitmap(860, root.measuredHeight, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "$name.txt").writeText(s.summary())
    }

    private fun fakeCar(alert: Boolean): CarState {
        val o = org.json.JSONObject()
            .put("lido_em", now).put("energia", if (alert) 0 else 3).put("velocidade", 0.0).put("marcha", "P")
            .put("janelas", org.json.JSONArray(if (alert) listOf(30, 0, 0, 100) else listOf(0, 0, 0, 0)))
            .put("portas", org.json.JSONArray(listOf(0, 0, 0, 0, 0, if (alert) 1 else 0)))
            .put("bateria", 80.4).put("tanque", 62).put("autonomia_eletrica", 85).put("autonomia_combustivel", 540)
            .put("hodometro", 12345).put("consumo_eletrico", 15.2).put("consumo_combustivel", 4.1)
            .put("fora", 31).put("ar_ligado", true).put("ar_temp", 22).put("ar_temp_passageiro", 22).put("ar_vento", 3)
            .put("ar_auto", true).put("ar_recircula", false)
            .put("pneus", org.json.JSONArray(listOf(250, 252, 245, if (alert) 180 else 248)))
            .put("pneus_estado", org.json.JSONArray(listOf(0, 0, 0, if (alert) 2 else 0)))
            .put("pneus_vazamento", org.json.JSONArray(listOf(0, 0, 0, 0)))
            .put("travas", org.json.JSONArray(listOf(2, 2, 2, 2)))
            // motor a combustão: ligado na tela normal, desligado na de alerta
            .put("motor_rpm", if (alert) 0 else 1520)
        return CarState(o)
    }

    /** Uma resposta do Open-Meteo como a de verdade (timeformat=unixtime), lida pelo app. */
    private fun fakeForecast(): Weather.Forecast {
        val hourMs = 3_600_000L
        val firstHour = now - (now % hourMs) - 6 * hourMs
        val hourly = org.json.JSONObject()
        val hTime = org.json.JSONArray(); val hTemp = org.json.JSONArray(); val hRain = org.json.JSONArray(); val hCode = org.json.JSONArray()
        for (i in 0 until 48) {
            hTime.put((firstHour + i * hourMs) / 1000)
            hTemp.put(22.0 + 9 * Math.sin((i - 4) / 24.0 * 2 * Math.PI))
            hRain.put(if (i in 12..16) 60 else 10)
            hCode.put(if (i in 12..16) 81 else if (i % 5 == 0) 2 else 3)
        }
        hourly.put("time", hTime).put("temperature_2m", hTemp).put("precipitation_probability", hRain).put("weather_code", hCode)
        val day0 = java.util.Calendar.getInstance().apply { timeInMillis = now; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
        val daily = org.json.JSONObject()
        val dTime = org.json.JSONArray(); val dCode = org.json.JSONArray(); val dMax = org.json.JSONArray(); val dMin = org.json.JSONArray(); val dRain = org.json.JSONArray(); val dMm = org.json.JSONArray()
        val codes = intArrayOf(81, 3, 2, 95, 61, 0, 1)
        for (i in 0 until 7) {
            dTime.put((day0 + i * 24 * hourMs) / 1000)
            dCode.put(codes[i]); dMax.put(31.0 + i % 3); dMin.put(21.0 - i % 2)
            dRain.put(intArrayOf(60, 20, 10, 80, 50, 0, 5)[i]); dMm.put(doubleArrayOf(4.2, 0.0, 0.0, 12.5, 2.0, 0.0, 0.0)[i])
        }
        daily.put("time", dTime).put("weather_code", dCode).put("temperature_2m_max", dMax).put("temperature_2m_min", dMin)
            .put("precipitation_probability_max", dRain).put("precipitation_sum", dMm)
        val current = org.json.JSONObject().put("time", now / 1000).put("temperature_2m", 27.3).put("apparent_temperature", 30.1)
            .put("relative_humidity_2m", 72).put("is_day", 1).put("weather_code", 3).put("wind_speed_10m", 7.9)
        val json = org.json.JSONObject().put("current", current).put("hourly", hourly).put("daily", daily)
        return Weather.parse(json, -12.7, -60.1, "Vilhena", now)
    }

    /** A tela de verdade (MainActivity): abre, gira para em pé e fecha sem travar. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun atividadeAbreGiraEFecha() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        save("6-atividade-deitada", controller.get().findViewById(R.id.root))
        RuntimeEnvironment.setQualifiers("w720dp-h1164dp-port-mdpi")
        controller.configurationChange()
        save("7-atividade-em-pe", controller.get().findViewById(R.id.root))
        controller.pause().stop().destroy()
    }

    /** Os dois desenhos do portão (de correr e basculante): fechado, abrindo, no meio e aberto. */
    @Test
    fun desenhosDoPortao() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val states = listOf(GateInfo.State.CLOSED, GateInfo.State.OPENING, GateInfo.State.PARTLY, GateInfo.State.OPEN)
        val cw = 400
        val ch = 140
        val sheet = Bitmap.createBitmap(cw * states.size, ch * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(ctx.getColor(R.color.bg))
        for ((row, tilt) in listOf(false, true).withIndex()) {
            for ((col, st) in states.withIndex()) {
                val v = GateView(ctx)
                v.basculante = tilt
                v.show(st)
                v.measure(
                    View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(ch, View.MeasureSpec.EXACTLY),
                )
                v.layout(0, 0, cw, ch)
                canvas.save()
                canvas.translate((col * cw).toFloat(), (row * ch).toFloat())
                v.draw(canvas)
                canvas.restore()
            }
        }
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "12-portao.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A janelinha do carro: motor ligado (com um pneu baixo), desligado e sem leitura. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun janelinhaDoCarro() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val kpa = listOf(248, 255, 241, 207)
        val cases = listOf(
            Triple(kpa, listOf(false, false, false, true), true as Boolean?),
            Triple(kpa, listOf(false, false, false, false), false as Boolean?),
            Triple(List<Int?>(4) { null }, listOf(false, false, false, false), null as Boolean?),
        )
        val rpms = listOf(1520, 0, null)
        val probe = CarBubbleView(ctx)
        probe.measure(0, 0)
        val cw = probe.measuredWidth + 40
        val ch = probe.measuredHeight + 40
        val sheet = Bitmap.createBitmap(cw * cases.size, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(0xFF6E7F73.toInt()) // um "mapa" atrás, para ver a borda
        for ((i, c) in cases.withIndex()) {
            val v = CarBubbleView(ctx)
            v.show(c.first, c.second, c.third, rpms[i])
            v.measure(0, 0)
            v.layout(0, 0, v.measuredWidth, v.measuredHeight)
            canvas.save()
            canvas.translate((i * cw + 20).toFloat(), 20f)
            v.draw(canvas)
            canvas.restore()
        }
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "15-janelinha-carro.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /**
     * A janelinha no tamanho de verdade na tela do King (1920 x 1080 pixels, 240 dpi), no lugar de sempre (direita,
     * meio da altura), com o contorno do tamanho antigo (168 x 232 dp, até a v65) para comparar.
     */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h720dp-land-hdpi")
    fun janelinhaNaTela() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val d = ctx.resources.displayMetrics.density
        val v = CarBubbleView(ctx)
        v.show(listOf(248, 255, 241, 248), listOf(false, false, false, false), true, 1520)
        v.measure(0, 0)
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        check(v.measuredWidth == 186 && v.measuredHeight == 276) { "janelinha: ${v.measuredWidth} x ${v.measuredHeight}" }
        val sheet = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(0xFF6E7F73.toInt()) // um "mapa"
        paint.color = 0xFF8C9A8F.toInt()
        paint.strokeWidth = 46f
        canvas.drawLine(300f, 1080f, 1250f, 84f, paint) // uma "estrada"
        paint.color = 0xFF0B1320.toInt()
        canvas.drawRect(0f, 0f, 1920f, 84f, paint) // barra de cima do carro
        canvas.drawRect(0f, 990f, 1920f, 1080f, paint) // barra de baixo do carro
        val right = 1920f - 16 * d
        // o tamanho antigo, tracejado
        val oldW = 168 * d
        val oldH = 232 * d
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = 0xFFEAF1F8.toInt()
        paint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(14f, 10f), 0f)
        canvas.drawRoundRect(right - oldW, (1080 - oldH) / 2, right, (1080 + oldH) / 2, 18 * d, 18 * d, paint)
        paint.pathEffect = null
        paint.style = android.graphics.Paint.Style.FILL
        canvas.save()
        canvas.translate(right - v.measuredWidth, ((1080 - v.measuredHeight) / 2).toFloat())
        v.draw(canvas)
        canvas.restore()
        paint.textSize = 15 * d
        paint.textAlign = android.graphics.Paint.Align.RIGHT
        canvas.drawText("tracejado: tamanho de antes", right, (1080 + oldH) / 2 + 26 * d, paint)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "16-janelinha-na-tela.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    // v77: o consumo real no meio da linha da velocidade (medindo = ainda sem 5 L)
    private fun popupExemplo(speed: Int?, gear: String?, engineOn: Boolean?, ev: Boolean?, alerts: List<Boolean>, stale: Boolean = false, measuring: Boolean = false, limit: Int? = null) = EstradaData(
        clock = "10:40", outside = 33, speed = speed, stale = stale, gear = gear, engineOn = engineOn,
        rpm = if (engineOn == true) 1850 else 0, ev = ev, fuel = 72, fuelRange = 834, battery = 38, evRange = 22,
        tyres = listOf(241, 234, 241, 207), tyreAlerts = alerts, homeKm = null, range = null, fuelRangeReal = !measuring,
        hevKmL = if (measuring) null else 17.2, overallKmL = if (measuring) null else 21.4, measuredL = if (measuring) 2.4 else 26.4,
        limit = limit, limitSource = limit?.let { "Waze" },
    )

    /** O pop-up da Estrada (v75): HEV com o motor ligado, EV parado em P com um pneu em alerta, e sem leitura. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun popupDaEstrada() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val cases = listOf(
            // v79: acima do limite (plaquinha e velocidade em vermelho) e, no fim, abaixo dele
            popupExemplo(104, "D", true, false, List(4) { false }, limit = 80),
            popupExemplo(0, "P", false, true, listOf(false, false, false, true), measuring = true, limit = 60),
            EstradaData("", null, null, false, null, null, null, null, null, null, null, null, List(4) { null }, List(4) { false }, null, null),
            popupExemplo(87, "R", false, true, List(4) { false }, stale = true, limit = 60),
            popupExemplo(72, "D", false, true, List(4) { false }, limit = 110),
        )
        val probe = EstradaPopupView(ctx)
        probe.measure(0, 0)
        val cw = probe.measuredWidth + 40
        val ch = probe.measuredHeight + 40
        val sheet = Bitmap.createBitmap(cw * cases.size, ch, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(0xFF6E7F73.toInt()) // um "mapa" atrás, para ver a borda
        for ((i, d) in cases.withIndex()) {
            val v = EstradaPopupView(ctx)
            v.show(d)
            v.measure(0, 0)
            v.layout(0, 0, v.measuredWidth, v.measuredHeight)
            canvas.save()
            canvas.translate((i * cw + 20).toFloat(), 20f)
            v.draw(canvas)
            canvas.restore()
        }
        // os botões: diminuir na esquerda, Jarvis na direita, embaixo; no meio, arrastar
        val d = ctx.resources.displayMetrics.density
        val w = probe.measuredWidth.toFloat()
        val h = probe.measuredHeight.toFloat()
        check(probe.actionAt(40 * d, h - 30 * d) == EstradaPopupView.SHRINK) { "diminuir" }
        check(probe.actionAt(w - 40 * d, h - 30 * d) == EstradaPopupView.OPEN_JARVIS) { "Jarvis" }
        check(probe.actionAt(w / 2, h / 2) == EstradaPopupView.NONE) { "meio" }
        check(probe.actionAt(w / 2, 30 * d) == EstradaPopupView.NONE) { "velocidade" }
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "28-popup-estrada.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /**
     * O pop-up no tamanho de verdade na tela do King (1920 x 1080 pixels, 240 dpi), por cima de um "Waze", com a
     * janelinha do radar embaixo (como o Wesley arrumou a pequena em 13/12).
     */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h720dp-land-hdpi")
    fun popupNaTela() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_CarHome)
        val d = ctx.resources.displayMetrics.density
        val v = EstradaPopupView(ctx)
        v.show(popupExemplo(104, "D", true, false, List(4) { false }, limit = 110))
        v.measure(0, 0)
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        check(v.measuredWidth == 348 && v.measuredHeight == 534) { "pop-up: ${v.measuredWidth} x ${v.measuredHeight}" }
        val sheet = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(0xFF6E7F73.toInt()) // um "mapa"
        paint.color = 0xFF8C9A8F.toInt()
        paint.strokeWidth = 46f
        paint.style = android.graphics.Paint.Style.STROKE
        val road = android.graphics.Path().apply {
            moveTo(700f, 1080f)
            cubicTo(760f, 760f, 520f, 560f, 900f, 300f)
            cubicTo(1100f, 170f, 1150f, 120f, 1180f, 84f)
        }
        canvas.drawPath(road, paint) // uma "estrada" com curvas
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = 0xFF0B1320.toInt()
        canvas.drawRect(0f, 0f, 1920f, 84f, paint) // barra de cima do carro
        canvas.drawRect(0f, 990f, 1920f, 1080f, paint) // barra de baixo do carro
        val right = 1920f - 16 * d
        val top = 84f + 16 * d
        canvas.save()
        canvas.translate(right - v.measuredWidth, top)
        v.draw(canvas)
        canvas.restore()
        // a janelinha do radar (comprida e estreita), embaixo
        paint.color = 0xE0202020.toInt()
        val radarTop = top + v.measuredHeight + 12 * d
        canvas.drawRoundRect(right - v.measuredWidth, radarTop, right, radarTop + 90 * d, 12 * d, 12 * d, paint)
        paint.color = 0xFFEAF1F8.toInt()
        paint.textSize = 15 * d
        paint.textAlign = android.graphics.Paint.Align.CENTER
        canvas.drawText("(janelinha do radar)", right - v.measuredWidth / 2f, radarTop + 50 * d, paint)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "29-popup-na-tela.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /**
     * A tela de Configurações de verdade: abre (todos os ids ligados ao código), não mostra mais o que
     * saiu na limpeza da v53 e vira uma imagem inteira, de cima a baixo.
     */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun configuracoes() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        val scroll = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        val content = scroll.getChildAt(0)
        val texts = mutableListOf<String>()
        fun walk(v: View) {
            if (v is android.widget.TextView) texts.add(v.text.toString())
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(content)
        val all = texts.joinToString("\n")
        for (gone in listOf(
            "Opção 1", "app do portão", "Testar o portão agora", "Liberar leitura das respostas",
            "Liberar envio automático", "Diagnóstico do carro (vidros", "Liberar as duas",
        )) {
            org.junit.Assert.assertFalse("ainda aparece em Configurações: $gone", all.contains(gone, ignoreCase = true))
        }
        val w = 1280
        content.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        content.layout(0, 0, w, content.measuredHeight)
        val bmp = Bitmap.createBitmap(w, content.measuredHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(activity.getColor(R.color.bg))
        content.draw(canvas)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "11-configuracoes.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "11-configuracoes.txt").writeText(texts.filter { it.isNotBlank() }.joinToString("\n"))
        println("tela 11-configuracoes: ${w}x${content.measuredHeight}")
        controller.pause().stop().destroy()
    }

    // ---------- abas (v71) ----------

    // v76: a linha de cima com a viagem e o consumo real, e o tanque pelo consumo real (36 L x 17,2 km/l = 619 km)
    // v90: a visão do carro com o ACC ativo em 115, a distância 3 e o carro da frente perto
    // v91: o carro da frente na faixa verde (5) e as duas linhas vistas pela câmera, como no painel
    private fun estradaExemplo(stale: Boolean = false, scene: Cena? = Cena(speed = 104.0, accColor = 4, accSet = 115, accGap = 3, accLead = 5, lanePos = 1, turn = 1, flash = 1, brake = 3, reverse = 2, leftLine = 1, rightLine = 1)) = EstradaData(
        clock = "21:40", outside = 30, speed = 104, stale = stale, gear = "D", engineOn = true, rpm = 1850, ev = false,
        fuel = 75, fuelRange = 619, battery = 42, evRange = 25, tyres = listOf(241, 234, 241, 241),
        tyreAlerts = List(4) { false }, homeKm = 712, range = 644, fuelRangeReal = true,
        tripTime = "9 h 12 min", tripKm = 756, hevKmL = 17.2, overallKmL = 21.4, measuredL = 26.4,
        limit = 110, limitSource = "mapa", scene = scene,
    )

    /** O exemplo com outra cena (e o resto igual). */
    private fun estradaCom(scene: Cena?, limit: Int? = 110, source: String? = "mapa", alerts: List<Boolean> = List(4) { false }, speed: Int = 104): EstradaData {
        val d = estradaExemplo()
        return EstradaData(
            d.clock, d.outside, speed, false, d.gear, d.engineOn, d.rpm, d.ev, d.fuel, d.fuelRange, d.battery, d.evRange,
            listOf(241, 234, 241, if (alerts[3]) 186 else 241), alerts, d.homeKm, d.range, fuelRangeReal = true,
            tripTime = d.tripTime, tripKm = d.tripKm, hevKmL = d.hevKmL, overallKmL = d.overallKmL, measuredL = d.measuredL,
            limit = limit, limitSource = source, scene = scene,
        )
    }

    private fun viagemExemplo(price: Double?) = ViagemData(
        trip = Viagem.Trip(
            startedAt = now - 9 * 60 * minute, lastOnAt = now, startOdo = 41_200, odo = 41_956,
            startFuel = 100, fuel = 75, segStartFuel = 100, fuelUsedPct = 50.0,
            startBattery = 100.0, battery = 42.0, onMs = (9 * 60 + 12) * minute,
            engineMs = 61 * minute, engineKnownMs = 100 * minute, evKm = 212.0, otherKm = 544.0,
            refuels = mutableListOf(Viagem.Refuel(now - 3 * 60 * minute, 50, 100)),
        ),
        subtitle = "Sábado, 12 de dezembro · saída às 5:11",
        title = "Viagem de hoje",
        price = price,
        // v81: o tanque pelo consumo da gasolina medido (36 L a 19,1 km/l) e a casa pela rota: no limite
        homeKm = 650,
        fuelRange = 688,
        evRange = 25,
        refuelTimes = listOf("13:40"),
        homeMeasured = true,
        fuelKmL = 19.1,
        fuelMeasured = true,
    )

    /** A aba Estrada na central deitada (1280 x 720, como o King), com o motor a combustão ligado no HEV. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaEstradaDeitada() = render("18-aba-estrada") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.showTab(Abas.ESTRADA)
        ui.estrada.show(estradaExemplo())
        check(ui.tabs.selected == Abas.ESTRADA)
    }

    /** Em pé, com a leitura parada (velocidade apagada, motor sem leitura) e pouca autonomia para chegar; v90 com o ACC. */
    @Test
    @RoboConfig(qualifiers = "w720dp-h1164dp-port-mdpi")
    fun abaEstradaEmPe() = render("19-aba-estrada-em-pe") { ui ->
        ui.showTab(Abas.ESTRADA)
        val d = estradaExemplo(stale = true)
        ui.estrada.show(
            // ainda medindo o consumo real: a autonomia do tanque é a da BYD
            EstradaData(
                d.clock, d.outside, 84, true, "D", d.engineOn, d.rpm, d.ev, 9, 70, 12, 8,
                listOf(241, 193, 241, 241), listOf(false, true, false, false), homeKm = 712, range = 78,
                tripTime = "47 min", tripKm = 38, measuredL = 2.4, limit = 80, limitSource = "Waze",
                scene = Cena(speed = 84.0, accColor = 4, accSet = 90, accGap = 2, accLead = 4, leftLine = 1, rightLine = 0),
            ),
        )
    }

    /**
     * v79: acima da velocidade máxima (104 numa via de 80): v90, só a plaquinha fica vermelha; o número continua branco.
     * v92: com o ACC desligado e o 6 da central (carro à frente na faixa verde), maior e com contorno.
     */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaEstradaAcimaDoLimite() = render("30-aba-estrada-acima-do-limite") { ui ->
        ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
        ui.showTab(Abas.ESTRADA)
        ui.estrada.show(estradaCom(Cena(speed = 104.0, accColor = 0, accGap = 0, accLead = 6), limit = 80, source = "Waze"))
    }

    /** v90: saindo da faixa pela esquerda (a linha em âmbar), o ACC esperando e nenhum carro à frente. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaEstradaSaindoDaFaixa() = render("31-aba-estrada-saindo-da-faixa") { ui ->
        ui.showTab(Abas.ESTRADA)
        ui.estrada.show(estradaCom(Cena(speed = 98.0, accColor = 1, accSet = 110, accGap = 0, accLead = 2, lanePos = 2, leftLine = 1, rightLine = 0)))
    }

    /** v90: freando com a seta da direita (v91: a de um toque, que só vem pelo pisca), o carro da frente muito perto (faixa vermelha) e um pneu baixo. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaEstradaSetaEFreio() = render("32-aba-estrada-seta-e-freio") { ui ->
        ui.showTab(Abas.ESTRADA)
        ui.estrada.show(
            estradaCom(Cena(speed = 61.0, accColor = 0, accLead = 3, turn = 1, flash = 4, brake = 1, leftLine = 1, rightLine = 1), limit = 60, speed = 61, alerts = listOf(false, false, false, true)),
        )
    }

    /** v90: parado, sem a leitura da cena (a central não respondeu: só a estrada e o carro, sem o ACC) e sem máxima. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaEstradaSemCena() = render("33-aba-estrada-sem-cena") { ui ->
        ui.showTab(Abas.ESTRADA)
        ui.estrada.show(estradaCom(null, limit = null, speed = 0))
    }

    /** A aba Viagem deitada, com o preço do litro preenchido (aparece o custo). */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaViagemDeitada() = render("20-aba-viagem") { ui ->
        ui.showTab(Abas.VIAGEM)
        ui.viagem.show(viagemExemplo(price = 6.39))
    }

    /** Em pé e sem o preço do litro: três cartões, sem o custo. */
    @Test
    @RoboConfig(qualifiers = "w720dp-h1164dp-port-mdpi")
    fun abaViagemEmPe() = render("21-aba-viagem-em-pe") { ui ->
        ui.showTab(Abas.VIAGEM)
        ui.viagem.show(viagemExemplo(price = null))
    }

    /** Nenhuma viagem ainda (app novo): o texto explica quando ela começa. */
    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaViagemVazia() = render("22-aba-viagem-vazia") { ui ->
        ui.showTab(Abas.VIAGEM)
        ui.viagem.show(ViagemData(null, "Começa quando o carro ligar", "Viagem", null, null, null, null, emptyList()))
    }

    // ---------- abas (v72) ----------

    /** Uma hora de exemplo: EV na cidade, HEV na estrada com o motor ligado, uma parada e uns 50 s de leitura parada. */
    private fun ultimaHoraExemplo(): List<UltimaHora.Sample> {
        val out = ArrayList<UltimaHora.Sample>()
        val start = now - 60 * minute
        var bat = 46.0
        for (k in 0 until 360) {
            val t = start + k * 10_000L
            val m = k / 6.0 // minuto
            if (m in 41.0..41.6) continue // leitura parada
            val (v, ev) = when {
                m < 13 -> 35.0 + 10 * kotlin.math.sin(k / 7.0) to true
                m < 31 -> 100.0 + 6 * kotlin.math.sin(k / 5.0) to false
                m < 35 -> 0.0 to true
                m < 49 -> 85.0 + 10 * kotlin.math.sin(k / 6.0) to false
                else -> 45.0 + 8 * kotlin.math.sin(k / 4.0) to true
            }
            bat -= if (ev) 0.02 else 0.004
            out += UltimaHora.Sample(t, v, if (ev) false else true, ev, bat, 70)
        }
        return out
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaUltimaHora() = render("23-aba-ultima-hora") { ui ->
        ui.showTab(Abas.ULTIMA_HORA)
        ui.ultimaHora.show(UltimaHoraData(ultimaHoraExemplo(), now))
    }

    private fun pneusExemplo(): PneusData {
        val day = 24 * 60 * minute
        val hist = (0..13).map { k ->
            val t = now - 7 * day + k * day / 2
            val rr = ((34.0 - 3.0 * k / 13) / 0.145038).toInt()
            PneusLog.Sample(t, listOf(241 + (k % 3) - 1, 234 + (k % 2), 241 - (k % 2), rr))
        }
        return PneusData(listOf(241, 234, 241, 214), List(4) { false }, hist, minPsi = 30, now = now)
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaPneus() = render("24-aba-pneus") { ui ->
        ui.showTab(Abas.PNEUS)
        ui.pneus.show(pneusExemplo())
    }

    @Test
    @RoboConfig(qualifiers = "w720dp-h1164dp-port-mdpi")
    fun abaPneusEmPe() = render("25-aba-pneus-em-pe") { ui ->
        ui.showTab(Abas.PNEUS)
        ui.pneus.show(pneusExemplo())
    }

    @Test
    @RoboConfig(qualifiers = "w1280dp-h604dp-land-mdpi")
    fun abaPortao() = render("26-aba-portao") { ui ->
        ui.showTab(Abas.PORTAO)
        val list = listOf(
            PortaoLog.Entry(now - 26 * 60 * minute, "Abrir", "pergunta ao chegar", "saiu do fechado em 4 s", 1),
            PortaoLog.Entry(now - 25 * 60 * minute, "Fechar", "fechar depois da ré", "o sensor de fechado confirmou 5 min depois", 1),
            PortaoLog.Entry(now - 3 * 60 * minute, "Abrir", "pergunta da ré", "saiu do fechado em 3 s", 1),
            PortaoLog.Entry(now - 3 * 60 * minute + 2 * minute, "Fechar", "voz", "o sensor de fechado não confirmou nem 15 min depois", 2),
            PortaoLog.Entry(now - 2 * 60 * minute, "Marcado fechado", "toque na tela", "só a tela mudou; o portão não foi acionado", 0),
            PortaoLog.Entry(now - 40 * minute, "Abrir", "voz", "não acionei: longe de casa", 2),
            PortaoLog.Entry(now - 12 * minute, "Abrir", "tela", "saiu do fechado em 3 s", 1),
            PortaoLog.Entry(now - 10 * minute, "Fechar", "tela", "o sensor de fechado confirmou em 16 s", 1),
        )
        ui.portao.show(PortaoData(list, now))
    }

    @Test
    @RoboConfig(qualifiers = "w720dp-h1164dp-port-mdpi")
    fun abaUltimaHoraVaziaEmPe() = render("27-aba-ultima-hora-vazia-em-pe") { ui ->
        ui.showTab(Abas.ULTIMA_HORA)
        ui.ultimaHora.show(UltimaHoraData(emptyList(), now))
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
