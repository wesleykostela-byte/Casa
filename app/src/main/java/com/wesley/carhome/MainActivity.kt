package com.wesley.carhome

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Tela principal (modelo B, "voz no centro"): toque no círculo para falar; a última fala e a resposta
 * aparecem grandes; embaixo, a última mensagem do Jarvis do trabalho com o Responder; na lateral, o
 * portão de casa como os sensores dizem que está. A lógica fica em [Brain]; o desenho, em [MainScreen].
 */
class MainActivity : AppCompatActivity() {

    private lateinit var ui: MainScreen
    private lateinit var voice: Voice
    private var voiceWarned = false

    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    /** O que for ouvido vai para o Jarvis do trabalho (Responder), e não para o Jarvis do carro. */
    private var listenForWork = false
    private var resumed = false
    private var firstOpen = true
    private var listenRequested = false

    /** Pedido em andamento: respostas de pedidos anteriores (cancelados) são ignoradas. Lido também fora da tela (v85). */
    @Volatile private var turn = 0
    private var thinking = false
    private var speaking = false
    private var reopenAfter = false

    // o que está na tela, para redesenhar quando a central gira
    private var said: String? = null
    private var answer = ""
    private var answerMuted = false
    private var greetingShown = true
    private var orbMode = OrbView.Mode.IDLE
    private var gate: GateInfo? = null
    /** Botão do portão esperando o segundo toque: false = Abrir, true = Fechar. */
    private var armed: Boolean? = null
    private var gateLoading = false
    private var weatherLoading = false
    private var weatherFailAt = 0L
    private var weatherDialog: android.app.Dialog? = null
    private var carDialog: android.app.Dialog? = null
    private var carPanel: CarPanel? = null
    private var carLoading = false

    /**
     * Leitura nova do carro (vem do vigia ou do painel, fora da tela): atualiza a barra de cima e a janela do carro.
     * A do painel chega a cada meio segundo: essa só redesenha o painel do meio.
     */
    private val carListener: (CarState) -> Unit = { s ->
        handler.post {
            if (resumed) {
                if (s === CarLink.live) renderDash() else refreshChips()
                if (s.hasData && carDialog?.isShowing == true && s === CarLink.full) carPanel?.fill(s)
            }
        }
    }

    /**
     * Sem leitura nova no prazo: redesenha o painel para apagar o número velho. v130: só enquanto a leitura ainda vale; com o
     * carro desligado e a leitura já velha, a conta dava "daqui a menos zero" e a tela se redesenhava sem parar.
     */
    private val staleCheck = Runnable { if (resumed) renderDash() }

    private val handler = Handler(Looper.getMainLooper())
    private val disarm = Runnable { armed = null; renderGate() }

    /**
     * Com a tela aberta, lê o portão conforme a distância de casa (v70; antes era a cada 30 s em qualquer lugar): a cada
     * 3 s enquanto ele anda, 5 s perto de casa com ele fora do fechado (para um fechamento pelo controle aparecer logo),
     * 30 s até 2 km, 2 min até 50 km e 30 min mais longe. O tempo, a cada 30 min ou 20 km.
     */
    private val tick = object : Runnable {
        override fun run() {
            if (!resumed) return
            val every = gateEveryMs()
            val mono = android.os.SystemClock.elapsedRealtime()
            if (gateReadAt == 0L || mono - gateReadAt >= every) refreshGate()
            refreshWeather()
            refreshChips()
            handler.postDelayed(this, every.coerceAtMost(30_000L))
        }
    }

    /** Quando o portão foi lido pela última vez (relógio desde que a central ligou; 0 = ler já). */
    private var gateReadAt = 0L

    /** De quanto em quanto tempo ler o portão agora (veja [tick]). */
    private fun gateEveryMs(): Long {
        if (gate?.moving == true || System.currentTimeMillis() - Brain.lastCommandAt in 0 until 60_000L) return 3_000L
        val d = homeDistanceM() ?: return 30_000L
        return gateEveryMs(d, gate?.state == GateInfo.State.CLOSED)
    }

    /** Distância de casa pela posição mais nova que já se conhece (null = sem casa ou sem posição). */
    private fun homeDistanceM(): Float? {
        val home = Brain.cfg.home() ?: return null
        val fix = CarLocation.lastFix(this) ?: return null
        return CarLocation.distanceM(home.first, home.second, fix.lat, fix.lon)
    }


    private var lastMoveRender = 0L

    /** Posição nova do carro: atualiza a distância de casa na hora (no máximo uma vez por segundo). */
    private val moveListener: () -> Unit = {
        handler.post {
            val now = android.os.SystemClock.elapsedRealtime()
            if (resumed && now - lastMoveRender >= 900L) {
                lastMoveRender = now
                renderGate()
                // v85: a plaquinha da aba Estrada anda com a posição (antes só com a leitura do carro: se ela parava, o
                // limite velho ficava na tela até uns 30 s além do prazo)
                if (Abas.current == Abas.ESTRADA) renderTabs()
            }
        }
    }

    private val gateListener: (GateInfo) -> Unit = { info ->
        handler.post {
            if (resumed) {
                gate = info
                renderGate()
                refreshChips()
            }
        }
    }

    /** Reserva: janela de voz do Google, para centrais sem o reconhecedor embutido. */
    private val speechDialog =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val text = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                if (!text.isNullOrBlank()) heard(text)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Brain.reload(this)
        voice = Voice(
            this,
            onDone = { id -> onSpeechDone(id) },
            onState = { ready, info -> if (!ready) warnNoVoice(info) },
        )
        answer = greeting()
        intent?.getIntExtra(EXTRA_TAB, -1)?.takeIf { it in Abas.LABELS.indices }?.let { Abas.current = it }
        buildUi()
        if (intent?.let { listenAllowed(it) } == true) listenRequested = true

        // quando o Jarvis do trabalho responde: mostra na faixa e fala
        JarvisListener.onReply = { _, line -> onWorkReply(line) }
    }

    /** Monta a tela. Roda de novo quando a central gira: deitada e em pé têm desenhos diferentes. */
    private fun buildUi() {
        setContentView(R.layout.activity_main)
        ui = MainScreen(findViewById(R.id.root))
        ui.orb.setOnClickListener { onOrbTap() }
        ui.btnOpen.setOnClickListener { onGateTap(close = false) }
        ui.btnCamera.setOnClickListener { CameraJanela.open(this, "tela") }
        ui.btnClose.setOnClickListener { onGateTap(close = true) }
        ui.btnRemote.setOnClickListener { onRemoteTap() }
        ui.carDash.setOnClickListener { showCar() }
        ui.btnReply.setOnClickListener { onReplyTap() }
        ui.workBox.setOnClickListener { showWorkMessage() }
        ui.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        ui.btnClear.setOnClickListener { clearConversation() }
        ui.chipWheel.setOnClickListener { onWheelChipTap() }
        ui.chipWeather.setOnClickListener { showWeather() }
        ui.chipCar.setOnClickListener { showCar() }
        ui.onGateStateTap { onGateStateTap() }
        ui.tabs.onSelect = { i -> openTab(i) }
        ui.viagem.onNewTrip = { confirmNewTrip() }
        ui.estrada.onPopup = { onPopupTap() }
        ui.estrada.onPainel = { onPainelTap() }
        ui.chipPainel.setOnClickListener { if (Painel.open()) onPainelTap() }
        ui.estrada.onModo = { mapa -> onModoTap(mapa) }
        ui.estrada.onRota = { o -> onRotaTap(o) }
        ui.showTab(Abas.current)
        ui.tabs.post { logArea() }
        ui.showExchange(said, answer, answerMuted, greetingShown)
        ui.setOrb(orbMode, orbHint())
        renderWork()
        renderGate()
        refreshChips()
        // v94: o Jarvis foi levado para o painel de instrumentos (o botão do Electro): lá aparece a tela própria do painel,
        // no tamanho dele, no lugar das abas e dos cartões da central
        if (Painel.onSecondary(this)) {
            Registro.i("painel", "o Jarvis está na ${Painel.where(this)}: mostrando a tela do painel")
            setContentView(PainelView(this))
            // v117 (segunda auditoria, USO2-07): levado ao painel pelo Electro, segue a mesma trava da janela do Jarvis:
            // fora do P, sem leitura recente ou com o carro desligado, a tela sai do painel
            handler.removeCallbacks(panelGuard)
            handler.postDelayed(panelGuard, PANEL_GUARD_MS)
        }
    }

    private val panelGuard = object : Runnable {
        override fun run() {
            if (isFinishing || !Painel.onSecondary(this@MainActivity)) return
            val why = Painel.whyNotNow()
            if (why != null) {
                Registro.i("painel", "$why: tirei o Jarvis do painel (levado pelo Electro, ele só fica parado em P)")
                finish()
                return
            }
            handler.postDelayed(this, PANEL_GUARD_MS)
        }
    }

    /**
     * v95: o botão Carro/Mapa da aba Estrada. O mapa é a avenida à frente com o trânsito (TomTom); sem a chave, o mapa
     * mostra onde colar.
     */
    private fun onModoTap(mapa: Boolean) {
        val cfg = Config(this)
        if (cfg.estradaMapa == mapa) return
        cfg.estradaMapa = mapa
        Registro.i("mapa", if (mapa) "a aba Estrada mudou para o mapa" + (if (cfg.tomtomKey.isBlank()) " (sem a chave do TomTom)" else "") else "a aba Estrada voltou para o carro")
        ui.estrada.show(estradaData())
    }

    /** v130: os botões da rota aberta no mapa (encerrar em dois toques, Waze, voz, repetir) e o "Nova rota". */
    private fun onRotaTap(o: Int) {
        when (o) {
            EstradaView.ROTA_FIM -> if (Navegador.toqueEncerrar()) showToast("Rota encerrada.")
            EstradaView.ROTA_WAZE -> showToast(Navegador.noWaze(this, "botão"))
            EstradaView.ROTA_VOZ -> Navegador.trocaVoz()
            EstradaView.ROTA_REPETE -> Navegador.repeteNaVoz()
            EstradaView.ROTA_NOVA -> try {
                RotaDialogo.show(this) { alvo -> comecaRota(alvo) }
            } catch (e: Exception) {
                Registro.e("tela", "a escolha da rota não abriu", e)
            }
        }
        renderTabs()
    }

    /** v130: uma rota escolhida na tela: calcula, mostra e fala o resumo. */
    private fun comecaRota(alvo: Navegador.Alvo) {
        showToast("Calculando a rota...")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    Navegador.iniciar(applicationContext, alvo, "tela")
                } catch (e: Exception) {
                    Falhas.anota("rota pela tela", e)
                    Navegador.Resultado(false, "Não consegui calcular a rota agora.")
                }
            }
            showExchange(null, r.frase, muted = false)
            if (!r.ok) showToast(r.frase)
            if (!listening && !thinking) speakPlain(r.frase, flush = true)
        }
    }

    /** v130: a rota andou (meio segundo): a aba Estrada redesenha. */
    private val rotaListener: () -> Unit = {
        handler.post { if (resumed && Abas.current == Abas.ESTRADA) renderTabs() }
    }

    /**
     * v94: o botão "painel" da aba Estrada: mostra a tela do painel no painel de instrumentos, ou tira de lá se já estiver
     * aparecendo. v96: numa janela do Jarvis por cima da tela do painel (rápido, na linha da tela).
     */
    private fun onPainelTap() {
        if (Painel.open()) {
            Painel.close(this)
            showToast("Tirando do painel. O original volta em uns 2 segundos.")
            ui.estrada.invalidate()
            refreshChips()
            return
        }
        val tela = java.lang.ref.WeakReference(this)
        val msg = try {
            Painel.send(this) { r ->
                val a = tela.get()
                if (a != null && !a.isFinishing && !a.isDestroyed) {
                    a.showToast(r)
                    a.ui.estrada.invalidate()
                    a.refreshChips()
                }
            }
        } catch (e: Exception) {
            "Não consegui mandar para o painel."
        }
        showToast(msg)
        ui.estrada.invalidate()
        refreshChips()
    }

    // ---------- abas (v71) ----------

    /**
     * Anota no registro o tamanho de verdade da área do app (v73), uma vez por abertura e por posição da tela: as barras
     * da BYD em cima e embaixo tiram espaço, e as telas eram desenhadas para a tela inteira.
     */
    private fun logArea() {
        val content = findViewById<View>(android.R.id.content) ?: return
        val d = resources.displayMetrics.density
        val w = (content.width / d).roundToInt()
        val h = (content.height / d).roundToInt()
        if (w == 0 || h == 0) return
        val line = "área do app: $w x $h dp (densidade $d); abas com ${(ui.estrada.parent as? View)?.let { (it.height / d).roundToInt() } ?: 0} dp de altura"
        if (line == areaLogged) return
        areaLogged = line
        Registro.i("tela", line)
    }

    /** Toque numa aba: troca à mão (nada troca sozinho, nem pela velocidade). */
    private fun openTab(i: Int) {
        Abas.current = i
        ui.showTab(i)
        Registro.i("tela", "aba ${Abas.LABELS.getOrElse(i) { "$i" }}")
        viagemShownAt = 0L
        renderTabs()
    }

    private var viagemShownAt = 0L

    /** Redesenha a aba aberta, se for uma das desenhadas (a Viagem no máximo a cada 2 s). */
    private fun renderTabs() {
        when (Abas.current) {
            Abas.ESTRADA -> ui.estrada.show(estradaData())
            Abas.VIAGEM, Abas.ULTIMA_HORA, Abas.PNEUS, Abas.PORTAO -> {
                // estas mudam devagar: no máximo a cada 2 s (a leitura do painel chega a cada meio segundo)
                val mono = android.os.SystemClock.elapsedRealtime()
                if (mono - viagemShownAt < 2_000L) return
                viagemShownAt = mono
                val now = System.currentTimeMillis()
                when (Abas.current) {
                    Abas.VIAGEM -> ui.viagem.show(viagemData())
                    Abas.ULTIMA_HORA -> ui.ultimaHora.show(UltimaHoraData(UltimaHora.snapshot(this, now), now))
                    Abas.PNEUS -> {
                        val full = CarLink.full?.takeIf { Brain.cfg.carEnabled && it.hasData && mono - it.gotAt < 30 * 60_000L }
                        ui.pneus.show(
                            PneusData(
                                kpa = List(4) { full?.tyres?.getOrNull(it) },
                                alerts = (0..3).map { full?.tyreAlert(it) == true },
                                history = PneusLog.snapshot(this),
                                minPsi = Brain.cfg.tyreMinPsi.trim().toIntOrNull()?.takeIf { it in 10..80 },
                                now = now,
                            ),
                        )
                    }
                    Abas.PORTAO -> ui.portao.show(PortaoData(PortaoLog.snapshot(this), now))
                }
            }
        }
    }

    /** O histórico do portão mudou (comando, recusa, o sensor confirmou): redesenha a aba, se estiver aberta. */
    private val gateLogListener: () -> Unit = {
        handler.post { if (resumed && Abas.current == Abas.PORTAO) { viagemShownAt = 0L; renderTabs() } }
    }

    /** Distância de casa pela estrada (estimativa), da posição mais nova; null = sem casa salva ou sem posição. */

    private val clockFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale("pt", "BR"))

    private fun estradaData(): EstradaData = estradaNow(this)

    private fun showToast(text: String) {
        try { Toast.makeText(this, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
    }

    /**
     * O botão "pop-up" da aba Estrada: liga o pop-up da Estrada no lugar da janelinha pequena e vai para a tela inicial
     * da central (v76, pedido do Wesley: na v75 abria o Waze, mas por baixo pode ir o YouTube ou outro app qualquer).
     */
    private fun onPopupTap() {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            showToast("Falta liberar a janelinha por cima dos apps: Configurações > Liberar pelo ADB da central.")
            return
        }
        if (!CarBubble.carIsOn) {
            showToast("O pop-up aparece com o carro ligado.")
            return
        }
        CarBubble.popup(this)
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Registro.i("tela", "pop-up: fui para a tela inicial com a Estrada por cima")
        } catch (e: Exception) {
            Registro.w("tela", "pop-up: não consegui ir para a tela inicial: ${e.javaClass.simpleName}")
            moveTaskToBack(true)
        }
    }

    private val tripDay = java.text.SimpleDateFormat("EEEE, d 'de' MMMM", java.util.Locale("pt", "BR"))

    private fun viagemData(): ViagemData {
        val t = Viagem.current(this)
        val full = CarLink.full?.takeIf { Brain.cfg.carEnabled && it.hasData && android.os.SystemClock.elapsedRealtime() - it.gotAt < 10 * 60_000L }
        val now = System.currentTimeMillis()
        val title = when {
            t == null -> "Viagem"
            sameDay(t.startedAt, now) -> "Viagem de hoje"
            sameDay(t.startedAt, now - 24 * 60 * 60_000L) -> "Viagem desde ontem"
            else -> "Viagem desde " + java.text.SimpleDateFormat("d/MM", java.util.Locale("pt", "BR")).format(java.util.Date(t.startedAt))
        }
        val subtitle = t?.let {
            tripDay.format(java.util.Date(it.startedAt)).replaceFirstChar { c -> c.uppercase() } + " · saída às " + clockFormat.format(java.util.Date(it.startedAt))
        } ?: "Começa quando o carro ligar"
        // v81: o tanque pelo consumo só da gasolina (sem medição, o conservador de estrada) e a casa pela rota de verdade
        val auto = Autonomia.calc(this, full?.fuel, full?.evRange, Consumo.real(t))
        return ViagemData(
            trip = t,
            subtitle = subtitle,
            title = title,
            price = Viagem.price(Brain.cfg.fuelPrice),
            homeKm = auto.home?.km,
            fuelRange = auto.tank?.km,
            evRange = full?.evRange,
            refuelTimes = t?.refuels?.map { clockFormat.format(java.util.Date(it.at)) }.orEmpty(),
            homeMeasured = auto.home?.measured == true,
            fuelKmL = auto.tank?.kmL,
            fuelMeasured = auto.tank?.measured == true,
            placar = try { Placar.resumo(this, now) } catch (e: Exception) { null },
        )
    }

    private fun sameDay(a: Long, b: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) && ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }

    /** "Nova viagem": confirma antes de apagar a conta da viagem atual. */
    private fun confirmNewTrip() {
        try {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Começar uma viagem nova?")
                .setMessage("A conta da viagem atual (quilômetros, combustível, EV) é apagada. A nova começa na próxima leitura com o carro ligado.")
                .setPositiveButton("Nova viagem") { _, _ ->
                    Viagem.reset(this)
                    viagemShownAt = 0L
                    renderTabs()
                }
                .setNegativeButton("Cancelar", null)
                .show()
        } catch (e: Exception) {
            Registro.e("tela", "a pergunta da nova viagem não abriu", e)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildUi()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getIntExtra(EXTRA_TAB, -1).takeIf { it in Abas.LABELS.indices }?.let { if (it != Abas.current) openTab(it) else ui.showTab(it) }
        if (listenAllowed(intent)) {
            listenRequested = true
            if (resumed) startRequestedListen()
        }
    }

    private fun startRequestedListen() {
        listenRequested = false
        voice.stop()
        handler.postDelayed({ if (resumed && !listening) listen(forWork = false) }, 350)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        KeepAlive.screenVisible = true
        Painel.logTelasOnce(this)
        CarBubble.screenChanged()
        CarLive.poke(this)
        Brain.reload(this)
        KeepAlive.start(this, "app aberto")
        Brain.gateListener = gateListener
        CarLink.listener = carListener
        CarLocation.onMove = moveListener
        Navegador.aoMudar = rotaListener
        Navegador.telaFalando = orbMode != OrbView.Mode.IDLE
        PortaoLog.listener = gateLogListener
        ui.setGateStyle(Brain.cfg.gateStyle == "basculante")
        if (greetingShown) showExchange(null, greeting(), muted = false, greeting = true)
        renderWork()
        handler.removeCallbacks(tick)
        tick.run()
        if (listenRequested) { firstOpen = false; startRequestedListen() }
        if (firstOpen) {
            firstOpen = false
            if (Brain.cfg.listenOnOpen && Brain.claude != null) handler.postDelayed({
                if (resumed) {
                    listen(forWork = false)
                    openedAlone = listening
                }
            }, 900)
        }
    }

    override fun onPause() {
        resumed = false
        KeepAlive.screenVisible = false
        CarBubble.screenChanged()
        handler.removeCallbacks(tick)
        handler.removeCallbacks(staleCheck)
        if (Brain.gateListener === gateListener) Brain.gateListener = null
        if (CarLink.listener === carListener) CarLink.listener = null
        if (CarLocation.onMove === moveListener) CarLocation.onMove = null
        if (Navegador.aoMudar === rotaListener) Navegador.aoMudar = null
        Navegador.telaFalando = false
        if (PortaoLog.listener === gateLogListener) PortaoLog.listener = null
        if (listening) stopListening()
        holdMusic(false)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(panelGuard)
        try { weatherDialog?.dismiss() } catch (e: Exception) { }
        try { carDialog?.dismiss() } catch (e: Exception) { }
        JarvisListener.onReply = null
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        voice.shutdown()
        holdMusic(false)
        super.onDestroy()
    }

    // ---------- o que aparece no meio da tela ----------

    private fun showExchange(s: String?, a: String, muted: Boolean, greeting: Boolean = false) {
        said = s
        answer = a
        answerMuted = muted
        greetingShown = greeting
        ui.showExchange(s, a, muted, greeting)
    }

    /** Bom dia / boa tarde / boa noite, ou o que falta configurar. */
    private fun greeting(): String {
        val status = Brain.statusLine()
        if (!status.startsWith("Pronto")) return status
        return when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Bom dia."
            in 12..17 -> "Boa tarde."
            else -> "Boa noite."
        }
    }

    private fun clearConversation() {
        Brain.claude?.reset()
        showExchange(null, "Conversa apagada.", muted = true)
    }

    private fun setOrb(mode: OrbView.Mode) {
        orbMode = mode
        // v130: ouvindo, pensando ou falando aqui: a voz da rota espera a vez dela
        Navegador.telaFalando = resumed && mode != OrbView.Mode.IDLE
        ui.setOrb(mode, orbHint())
        holdMusic(mode != OrbView.Mode.IDLE)
    }

    /** v118 (auditoria COD-11): a mesma da janelinha ([MusicHold]). */
    private val music by lazy { MusicHold(this, "tela", "enquanto ouve e responde") }

    /**
     * A música do "ouvindo" até o fim da resposta, como na janelinha: com "pausar", ela para já quando você toca para falar
     * (v114: antes só parava quando o Jarvis começava a responder, e o microfone ouvia a música junto com você); com
     * "baixar" e a voz como navegação, fica baixa (veja [MusicDip]). Volta quando o círculo fica parado.
     */
    private fun holdMusic(on: Boolean) {
        if (on) music.hold() else music.release()
    }

    private fun orbHint(): String = when (orbMode) {
        OrbView.Mode.LISTENING -> when {
            // v127: "Ouvindo" só com o microfone aberto (veja [micOpened])
            !micOpen -> "Abrindo o microfone…\ntoque para parar"
            listenForWork -> "Fale o recado para o\nJarvis do trabalho"
            else -> "Ouvindo…\ntoque para parar"
        }
        OrbView.Mode.THINKING -> "Pensando…\ntoque para cancelar"
        OrbView.Mode.SPEAKING -> "Falando…\ntoque para parar"
        OrbView.Mode.IDLE -> "Toque para falar\nou dois toques no mudo"
    }

    // ---------- barra de cima ----------

    private fun refreshChips() {
        val cfg = Brain.cfg
        when {
            !cfg.wheelWake -> ui.setChip(ui.chipWheel, "Volante desligado", MainScreen.Tone.OFF)
            WhatsAppSender.isRunning() -> ui.setChip(ui.chipWheel, "Volante pronto", MainScreen.Tone.VOICE)
            else -> ui.setChip(ui.chipWheel, "Volante parado", MainScreen.Tone.OFF)
        }
        val g = gate
        when {
            Brain.tuya == null || cfg.gateDeviceId.isBlank() ->
                ui.setChip(ui.chipGate, null, MainScreen.Tone.HOME)
            g == null -> ui.setChip(ui.chipGate, "Portão", MainScreen.Tone.OFF)
            g.state == GateInfo.State.OFFLINE -> ui.setChip(ui.chipGate, "Portão sem conexão", MainScreen.Tone.OFF)
            else -> ui.setChip(ui.chipGate, "Portão conectado", MainScreen.Tone.HOME)
        }
        ui.setChip(ui.chipWeather, Weather.cached()?.let { Weather.chip(it) }, null)
        // em pé não cabe tudo na barra: a cidade sai (ela aparece na previsão do tempo)
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        ui.setChip(ui.chipPlace, if (portrait) null else CarLocation.recent()?.city, null)
        // bateria e tanque (ou um alerta), da última leitura do carro de até 5 minutos atrás
        val car = CarLink.full?.takeIf { cfg.carEnabled && android.os.SystemClock.elapsedRealtime() - it.gotAt < 5 * 60_000L }
        val carChip = car?.chip()
        ui.setCarChip(carChip?.first, carChip?.second == true)
        // v96: com o Jarvis no painel, o botão para tirar de lá fica na barra de cima, em todas as abas
        ui.setChip(ui.chipPainel, if (Painel.open()) "Tirar do painel" else null, null)
        renderDash()
        // em pé, com bateria e tanque na barra, o "Portão conectado" sai (o portão está logo embaixo, na tela)
        if (portrait && carChip != null) ui.setChip(ui.chipGate, null, null)
    }

    // ---------- tempo ----------

    /**
     * Busca o tempo de onde o carro está a cada 30 minutos, ou antes se o carro andou 20 km (e espera 5 se falhar). A
     * previsão fica guardada no aparelho: reabrir o app não busca de novo.
     */
    private fun refreshWeather(force: Boolean = false) {
        if (weatherLoading) return
        val now = System.currentTimeMillis()
        if (!force && now - weatherFailAt < 5 * 60_000L) return
        val here = CarLocation.recent()
        val fix = if (here == null) CarLocation.lastFix(this) else null
        val lat = here?.lat ?: fix?.lat ?: return
        val lon = here?.lon ?: fix?.lon ?: return
        if (!force && Weather.stillGood(Weather.cached(), lat, lon, now)) return
        weatherLoading = true
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                try {
                    Weather.forCar(lat, lon, here?.city)
                } catch (e: Exception) {
                    Registro.w("tempo", "não consegui a previsão: ${e.message}")
                    null
                }
            }
            weatherLoading = false
            if (f == null) weatherFailAt = System.currentTimeMillis()
            refreshChips()
        }
    }

    /** Toque na temperatura: abre a previsão das próximas horas e dias. */
    private fun showWeather() {
        val f = Weather.cached()
        if (f == null) {
            showExchange(null, "Buscando a previsão do tempo…", muted = true)
            refreshWeather(force = true)
            return
        }
        try {
            weatherDialog?.dismiss()
            weatherDialog = WeatherPanel.show(this, f)
        } catch (e: Exception) {
            Registro.e("tela", "previsão do tempo não abriu", e)
        }
        if (System.currentTimeMillis() - f.at > Weather.MAX_AGE_MS) refreshWeather(force = true)
    }

    // ---------- carro ----------

    private val dateFormat = java.text.SimpleDateFormat("EEEE, d 'de' MMMM, HH:mm", java.util.Locale("pt", "BR"))

    /** A data, a marcha e o painel do carro (velocidade, bateria, tanque e pneus) no meio da tela. */
    private fun renderDash() {
        val now = System.currentTimeMillis()
        val cfg = Brain.cfg
        // a idade das leituras vai pelo relógio desde que a central ligou: o horário do carro pode pular
        val mono = android.os.SystemClock.elapsedRealtime()
        val full = CarLink.full?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 5 * 60_000L }
        val quick = CarLink.quick?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
        val live = CarLink.live?.takeIf { cfg.carEnabled && it.hasData && mono - it.gotAt < 60_000L }
        // com o carro ligado e nenhuma leitura nova no prazo, o número fica apagado (em 12/12 ficou preso em 84 km/h)
        val limit = if (CarLive.active) CarLive.STALE_MS else CarLive.STALE_SLOW_MS
        val age = listOfNotNull(CarLink.live, CarLink.quick, CarLink.full).maxOfOrNull { it.gotAt }?.let { mono - it }
        val stale = CarLive.carOn && age != null && age > limit
        handler.removeCallbacks(staleCheck)
        staleCheckIn(age, limit)?.let { handler.postDelayed(staleCheck, it) }
        val date = dateFormat.format(java.util.Date(now)).replaceFirstChar { it.uppercase() }
        ui.showDash(date, full, quick, live, stale)
        renderTabs()
    }

    /** Toque em bateria e tanque: abre os dados do carro e pede uma leitura nova. */
    private fun showCar() {
        try {
            carDialog?.dismiss()
            val (dialog, panel) = CarPanel.show(this, CarLink.full, "Lendo o carro…")
            carDialog = dialog
            carPanel = panel
            panel.btnWindows.setOnClickListener { closeOpenWindows() }
        } catch (e: Exception) {
            Registro.e("tela", "dados do carro não abriram", e)
            return
        }
        readCar()
    }

    private fun readCar() {
        if (carLoading) return
        carLoading = true
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    CarLink.request(applicationContext, "ler")
                    null
                } catch (e: Exception) {
                    e.message ?: "não consegui ler o carro"
                }
            }
            carLoading = false
            if (carDialog?.isShowing == true) {
                val s = CarLink.full
                carPanel?.fill(s, if (error != null) "Sem leitura nova: $error" else null)
            }
            refreshChips()
        }
    }

    /** Botão "Fechar as janelas abertas" da janela do carro. */
    private fun closeOpenWindows() {
        carPanel?.btnWindows?.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    CarVoice.windows(applicationContext, "todas", "fechar", null)
                } catch (e: Exception) {
                    "Não consegui fechar as janelas: ${e.message}"
                }
            }
            carPanel?.btnWindows?.isEnabled = true
            showExchange(null, result, muted = false)
            readCar()
        }
    }

    /** "Volante parado": um toque tenta religar o serviço do volante. */
    private fun onWheelChipTap() {
        if (WhatsAppSender.isRunning() || !Brain.cfg.wheelWake) return
        showExchange(null, "Tentando religar o volante…", muted = true)
        KeepAlive.ensureWheelService(applicationContext, "toque na tela principal")
        handler.postDelayed({ if (resumed) refreshChips() }, 5_000)
        handler.postDelayed({ if (resumed) refreshChips() }, 15_000)
    }

    // ---------- portão ----------

    private fun renderGate() {
        val info = gate ?: GateInfo(GateInfo.State.UNKNOWN, note = "Lendo o portão…")
        val (line, far) = homeLine()
        val left = Brain.remoteLeft()
        if (far && left > 0) {
            // liberado de longe: os botões valem, e a linha diz até quando
            val until = Fmt.clock(Brain.cfg.gateRemoteUntil)
            val prefix = when {
                line?.startsWith("Sem sinal de GPS") == true -> "Sem sinal de GPS."
                line?.startsWith("Sem a casa salva") == true -> "Sem a casa salva."
                line?.startsWith("Posição imprecisa") == true -> "Posição imprecisa."
                else -> line?.substringBefore(" Abre e fecha").orEmpty()
            }
            val unlocked = prefix + " Liberado de longe até $until (${if (left == 1) "1 comando" else "$left comandos"})."
            ui.showGate(info, unlocked.trim(), far = false, armed = armed)
        } else {
            ui.showGate(info, line, far, armed, remoteOffer = far)
        }
    }

    /**
     * "Liberar de longe por 5 minutos": pede o PIN cadastrado em Configurações e libera 2 comandos do
     * portão (abrir e fechar). Sem PIN cadastrado, explica onde cadastrar.
     */
    private fun onRemoteTap() {
        try {
            if (!Brain.cfg.hasGatePin()) {
                AlertDialog.Builder(this)
                    .setTitle("Cadastre um PIN primeiro")
                    .setMessage("Para liberar o portão de longe, cadastre um PIN de 4 a 8 números em Configurações, na parte do portão.")
                    .setPositiveButton("Abrir Configurações") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
                    .setNegativeButton("Cancelar", null)
                    .show()
                return
            }
            val pin = android.widget.EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                hint = "PIN"
                filters = arrayOf(android.text.InputFilter.LengthFilter(8))
                textSize = 26f
            }
            val box = android.widget.FrameLayout(this).apply {
                val pad = (24 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
                addView(pin)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Liberar o portão de longe?")
                .setMessage(
                    "Por 5 minutos, o portão abre e fecha daqui mesmo, longe de casa (dois comandos: abrir e fechar). " +
                        "Depois ele volta a funcionar só perto de casa. Digite o PIN:"
                )
                .setView(box)
                .setPositiveButton("Liberar") { _, _ ->
                    val r = Brain.unlockRemoteGate(pin.text.toString())
                    showExchange(null, r, muted = false)
                    renderGate()
                    // volta a bloquear sozinho: redesenha quando acabar o prazo
                    if (Brain.remoteLeft() > 0) handler.postDelayed({ if (resumed) renderGate() }, Portao.REMOTE_MS + 1000)
                }
                .setNegativeButton("Cancelar", null)
                .create()
            dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            dialog.show()
            pin.requestFocus()
        } catch (e: Exception) {
            Registro.e("tela", "liberar de longe não abriu", e)
        }
    }

    /** "A 320 m de casa." e se está longe demais para acionar. Null quando a casa não está salva. */
    /** A linha da distância de casa e se o portão está travado (v117: a regra é a do [Portao], a mesma da voz). */
    private fun homeLine(): Pair<String?, Boolean> {
        val cfg = Brain.cfg
        // v77/v85: só posição boa do GPS, de até 2 min (ou a guardada com o carro parado desde ela)
        return Portao.screenLine(cfg.home(), CarLocation.gateNow(this), cfg.homeRadius)
    }

    private fun refreshGate() {
        if (gateLoading || Brain.watching) {
            renderGate()
            return
        }
        gateReadAt = android.os.SystemClock.elapsedRealtime()
        gateLoading = true
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                try { Brain.gateInfo() } catch (e: Throwable) { GateInfo(GateInfo.State.OFFLINE, note = "Não consegui ler o portão.") }
            }
            gateLoading = false
            gate = info
            renderGate()
            refreshChips()
        }
    }

    /**
     * Toque no estado ou no desenho do portão: troca à mão entre aberto e fechado, sem acionar o portão. O módulo nem
     * sempre avisa o fim de curso (em 12/12 de manhã a tela ficou "Aberto" com o portão já fechado). Vale até o
     * próximo comando do Jarvis ou até o sensor mudar.
     */
    private fun onGateStateTap() {
        val info = gate ?: return
        val closed = when (info.state) {
            GateInfo.State.CLOSED -> false
            GateInfo.State.OPEN, GateInfo.State.PARTLY, GateInfo.State.OPENING, GateInfo.State.CLOSING, GateInfo.State.UNKNOWN -> true
            else -> return
        }
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try { Brain.markGateByHand(closed) } catch (e: Throwable) { null }
            }
            if (r == null) return@launch
            gate = r
            renderGate()
            showExchange(
                null,
                "Marquei o portão como ${if (closed) "fechado" else "aberto"}. Só corrigi a tela: o portão não foi acionado.",
                muted = true,
            )
        }
    }

    /** Toque de segurança: o primeiro toque arma o botão ("Toque de novo"), o segundo aciona. */
    private fun onGateTap(close: Boolean) {
        if (armed != close) {
            armed = close
            handler.removeCallbacks(disarm)
            handler.postDelayed(disarm, 3000)
            renderGate()
            return
        }
        handler.removeCallbacks(disarm)
        armed = null
        renderGate()
        showExchange(null, if (close) "Fechando o portão…" else "Abrindo o portão…", muted = true)
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    Brain.overlayMode = false
                    Brain.doGate(close, origin = "tela")
                } catch (e: Exception) {
                    Registro.e("tela", "portão pelo botão falhou", e)
                    "Erro no portão: ${e.message}"
                }
            }
            showExchange(null, r, muted = false)
            speak(r, reopen = false)
            handler.removeCallbacks(tick)
            handler.postDelayed(tick, 1500)
        }
    }

    // ---------- Jarvis do trabalho ----------

    private fun renderWork() {
        ui.showWork(JarvisListener.last(this))
    }

    private fun onWorkReply(line: String) {
        if (listening) stopListening()
        renderWork()
        speakPlain(line, flush = false)
    }

    private fun onReplyTap() {
        if (listening) stopListening()
        voice.stop()
        speaking = false
        listen(forWork = true)
    }

    /** A mensagem inteira do Jarvis do trabalho, com a opção de ouvir de novo. */
    private fun showWorkMessage() {
        val m = JarvisListener.last(this) ?: return
        try {
            AlertDialog.Builder(this)
                .setTitle("Jarvis do trabalho, " + Fmt.day(m.at))
                .setMessage(m.text)
                .setPositiveButton("Fechar", null)
                .setNeutralButton("Ouvir") { _, _ -> speakPlain(JarvisListener.SPOKEN_PREFIX + m.text, flush = true) }
                .show()
        } catch (e: Exception) { }
    }

    private fun sendToWork(text: String) {
        val s = "Para o Jarvis do trabalho: $text"
        showExchange(s, "Enviando…", muted = true)
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    Brain.overlayMode = false
                    Brain.doSendJarvis(text)
                } catch (e: Exception) {
                    "Erro: ${e.message}"
                }
            }
            showExchange(s, r, muted = false)
            speak(r, reopen = false)
        }
    }

    // ---------- ouvir ----------

    private fun onOrbTap() {
        // v115 (auditoria USO2-03): o toque encerra a conversa ou começa outra: o recado pendente não passa para ela
        Brain.forgetWorkAsk()
        when {
            listening -> stopListening()
            thinking -> {
                // v85: o toque cancela de verdade: a resposta em andamento é descartada e nenhuma ferramenta roda depois
                // (antes, durante a espera do GPS ou de uma ferramenta, o cancelamento se perdia)
                turn++
                thinking = false
                Brain.claude?.cancel()
                voice.stop()
                speaking = false
                reopenAfter = false
                setOrb(OrbView.Mode.IDLE)
                showExchange(null, "Tudo bem, parei.", muted = true)
            }
            speaking || voice.speaking() -> {
                voice.stop()
                speaking = false
                reopenAfter = false
                setOrb(OrbView.Mode.IDLE)
            }
            else -> listen(forWork = false)
        }
    }

    /** v117: a última resposta terminou perguntando (a despedida fica mais estrita na volta, veja [Conversa.goodbye]). */
    private var lastAskedBack = false

    // v127: a tela principal ouve como a janelinha desde a v126: "Ouvindo" só com o microfone aberto, o que apareceu no meio vale
    // quando o Google não fecha a frase, e ela pede para repetir em vez de encerrar

    /** O Google já abriu o microfone desta vez? */
    private var micOpen = false
    private val micLate = Runnable { micOpened() }
    /** O que o reconhecedor já mostrou enquanto você falava. */
    private var lastPartial = ""
    /** Quantas vezes seguidas ela já pediu para repetir. */
    private var misses = 0
    /** Esta escuta começou sozinha, ao abrir o app: o silêncio a encerra sem falar nada. */
    private var openedAlone = false
    /** A fala que está tocando é o pedido para repetir: depois dela, ouve a mesma vez de novo (com o [continued] de antes). */
    private var retrying = false
    private var retryContinued = false
    /** As medidas desta vez de ouvir, para o registro (veja [OverlayService.micLine]). */
    private var listenAt = 0L
    private var readyAt = 0L
    private var speechAt = 0L
    private var peakDb = -100f

    /** O microfone abriu (o Google avisou, ou já mede a sua voz): agora sim "Ouvindo". */
    private fun micOpened() {
        if (micOpen || !listening) return
        micOpen = true
        handler.removeCallbacks(micLate)
        setOrb(OrbView.Mode.LISTENING)
        Bipe.micOpen(this)
    }

    private fun logMic(how: String) {
        if (listenAt == 0L) return
        Registro.i("tela", OverlayService.micLine(how, listenAt, readyAt, speechAt, peakDb))
        listenAt = 0L
    }

    private fun listen(forWork: Boolean, continuation: Boolean = false) {
        continued = false
        openedAlone = false
        retrying = false
        if (!continuation) misses = 0
        if (!continuation) lastAskedBack = false
        // v115: escuta nova (não a que continua depois de uma resposta) é outra conversa: o recado pendente acaba
        if (!continuation) Brain.forgetWorkAsk()
        voice.stop()
        speaking = false
        listenForWork = forWork
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            listenWithDialog()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(recognitionListener)
            recognizer = it
        }
        try {
            micOpen = false
            lastPartial = ""
            listenAt = android.os.SystemClock.elapsedRealtime()
            readyAt = 0L
            speechAt = 0L
            peakDb = -100f
            // v112 (auditoria COD-11): o texto aparece enquanto a pessoa fala, como na janelinha
            rec.startListening(speechIntent(this).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
            listening = true
            setOrb(OrbView.Mode.LISTENING)
            handler.removeCallbacks(micLate)
            handler.postDelayed(micLate, OverlayService.MIC_LATE_MS)
        } catch (e: Exception) {
            listening = false
            setOrb(OrbView.Mode.IDLE)
            showExchange(null, "Não consegui ligar o microfone: ${e.message}", muted = true)
        }
    }

    private fun stopListening() {
        listening = false
        handler.removeCallbacks(micLate)
        // v115: parar de ouvir (toque, saída da tela, resposta do Jarvis do trabalho chegando) encerra o recado pendente
        Brain.forgetWorkAsk()
        recognizer?.cancel()
        if (orbMode == OrbView.Mode.LISTENING) setOrb(OrbView.Mode.IDLE)
    }

    private fun listenWithDialog() {
        val intent = speechIntent(this).putExtra(RecognizerIntent.EXTRA_PROMPT, "Pode falar")
        try {
            speechDialog.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Esta central não tem reconhecimento de voz. Instale o app Google.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen(listenForWork)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            listening = false
            setOrb(OrbView.Mode.IDLE)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            logMic("entendeu")
            if (!text.isNullOrBlank()) {
                understood(text)
                return
            }
            Registro.i("tela", "reconhecimento de voz: voltou sem texto")
            if (!usedPartial()) notHeard(SpeechRecognizer.ERROR_NO_MATCH)
        }

        override fun onError(error: Int) {
            if (!listening) return   // fui eu que parei
            listening = false
            setOrb(OrbView.Mode.IDLE)
            Registro.i("tela", "reconhecimento de voz: ${OverlayService.errorName(error)}")
            logMic("não entendeu")
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                if (!usedPartial()) notHeard(error)
                return
            }
            // v115 (auditoria USO2-03): a escuta acabou sem fala: a conversa acabou, e o recado pendente junto
            Brain.forgetWorkAsk()
            showExchange(null, speechError(error), muted = true)
        }

        override fun onRmsChanged(rmsdB: Float) {
            micOpened()
            if (rmsdB > peakDb) peakDb = rmsdB
            ui.orb.setLevel(rmsdB)
        }
        override fun onReadyForSpeech(params: Bundle?) {
            readyAt = android.os.SystemClock.elapsedRealtime()
            micOpened()
        }
        override fun onBeginningOfSpeech() {
            speechAt = android.os.SystemClock.elapsedRealtime()
            micOpened()
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {
            if (!listening) return
            val heard = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (!heard.isNullOrBlank()) {
                micOpened()
                lastPartial = heard
                showExchange("Você disse: $heard", "…", muted = true)
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    /** O que foi ouvido (o resultado final, ou o do meio quando o final não veio): despedida ou pedido. */
    private fun understood(text: String) {
        misses = 0
        if (continued && !listenForWork && !Brain.hasQuestion() && Conversa.goodbye(text, lastAskedBack) && !Conversa.bareClose(text)) {
            // v112 (auditoria COD-11): na conversa que continuou sozinha (a resposta perguntou de volta, ou o modo
            // conversa), "tchau", "valeu" ou "pode fechar" encerram, como na janelinha (antes iam para o Claude)
            Registro.i("tela", "despedida: \"$text\"")
            Brain.forgetWorkAsk()
            showExchange("Você disse: $text", "Até mais.", muted = false)
            speak("Até mais.", reopen = false)
        } else {
            Bipe.heard(this)
            heard(text)
        }
        continued = false
    }

    /** O Google não fechou a frase, mas já tinha mostrado o que ouviu no meio: vale isso. */
    private fun usedPartial(): Boolean {
        val p = OverlayService.usablePartial(lastPartial) ?: return false
        Registro.i("tela", "o reconhecedor não fechou a frase; usei o que ouviu no meio: \"$p\"")
        understood(p)
        return true
    }

    /**
     * Não entendeu, ou ninguém falou: pede para repetir e ouve de novo, como a janelinha. A escuta que começou sozinha (ao
     * abrir o app, ou o modo conversa depois de uma resposta que não perguntou nada) acaba calada, como antes.
     */
    private fun notHeard(error: Int) {
        val alone = openedAlone || (continued && !lastAskedBack)
        val prompt = if (alone) null else OverlayService.retryPrompt(error, misses)
        if (prompt == null) {
            // v115 (auditoria USO2-03): a escuta acabou sem fala: a conversa acabou, e o recado pendente junto
            Brain.forgetWorkAsk()
            showExchange(
                null,
                if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "Não ouvi nada. Toque no círculo quando quiser falar."
                else "Não entendi. Toque no círculo para tentar de novo.",
                muted = true,
            )
            continued = false
            return
        }
        misses++
        Registro.i("tela", "pedi para repetir ($misses): \"$prompt\"")
        showExchange(null, prompt, muted = false)
        speak(prompt, reopen = true)
        retrying = true
        retryContinued = continued
        // a central sem voz: ouve de novo assim mesmo
        if (!speaking) handler.postDelayed({ if (retrying) reopen() }, 900)
    }

    /** Volta a ouvir depois de uma fala: a conversa que continua ou, depois do pedido para repetir, a mesma vez de novo. */
    private fun reopen() {
        if (!reopenAfter || !resumed || listening || thinking) return
        reopenAfter = false
        val again = retrying
        val before = retryContinued
        listen(forWork = again && listenForWork, continuation = true)
        continued = listening && (!again || before)
    }

    /** v112: esta escuta é a da conversa que continuou sozinha depois de uma resposta (não um toque no círculo). */
    private var continued = false

    private fun heard(text: String) {
        if (listenForWork) {
            listenForWork = false
            sendToWork(text)
        } else {
            ask(text)
        }
    }

    // ---------- entender e responder ----------

    /** Manda ao Jarvis do carro; mostra e fala a resposta enquanto ela chega, frase a frase. */
    private fun ask(text: String) {
        val myTurn = ++turn
        thinking = true
        reopenAfter = false
        val s = "Você disse: $text"
        showExchange(s, "…", muted = true)
        setOrb(OrbView.Mode.THINKING)
        Brain.overlayMode = false
        var stream: Voice.SpeechStream? = null
        val shown = StringBuilder()
        val feeder = SentenceFeeder { sentence ->
            if (turn != myTurn) return@SentenceFeeder
            if (stream == null) {
                stream = voice.stream(UTT_ANSWER, flush = true)
                if (stream != null) {
                    speaking = true
                    setOrb(OrbView.Mode.SPEAKING)
                }
            }
            stream?.add(sentence)
        }
        lifecycleScope.launch {
            val a = try {
                withContext(Dispatchers.IO) {
                    try {
                        Brain.answer(text, stop = { turn != myTurn || isDestroyed }) { delta ->
                            handler.post {
                                if (turn != myTurn) return@post
                                feeder.add(delta)
                                shown.append(delta)
                                showExchange(s, SentenceFeeder.forScreen(shown.toString()), muted = false)
                            }
                        }
                    } catch (e: Throwable) {
                        Brain.Answer(Brain.friendlyError(e), false)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // v85: a tela fechou no meio (ex.: girou): a fala em fluxo termina, em vez de segurar o som por até 2 minutos
                try { stream?.end() } catch (e2: Exception) { }
                throw e
            }
            if (turn != myTurn) {
                try { stream?.end() } catch (e: Exception) { }
                // v118 (auditoria USO-10): cancelada, mas algo já tinha sido feito (o portão, por exemplo): a tela mostra o quê
                if (a.acted && !isDestroyed) {
                    Registro.i("tela", "a fala foi cancelada depois de uma ação: mostrando o que foi feito")
                    showExchange(s, a.screen, muted = true)
                }
                return@launch
            }
            thinking = false
            // v80: terminou com pergunta ("Qual você quer?"): volta a ouvir, mesmo sem o modo conversa
            // v117 (auditoria USO2-05): a resposta perguntou de volta: "pode fechar" é resposta, não despedida
            lastAskedBack = Brain.asksBack(a.text)
            reopenAfter = !a.leftApp && (Brain.cfg.conversationMode || lastAskedBack)
            showExchange(s, a.screen, muted = false)
            feeder.finish()
            val st = stream
            if (st != null) {
                st.end()
            } else {
                speak(a.text, reopen = reopenAfter)
            }
            if (orbMode == OrbView.Mode.THINKING) setOrb(if (speaking) OrbView.Mode.SPEAKING else OrbView.Mode.IDLE)
        }
    }

    // ---------- falar ----------

    /** Fala uma resposta; no modo conversa, volta a ouvir quando terminar. */
    private fun speak(text: String, reopen: Boolean) {
        reopenAfter = reopen
        retrying = false
        val ok = voice.speak(text, UTT_ANSWER, flush = true)
        if (ok) {
            speaking = true
            setOrb(OrbView.Mode.SPEAKING)
        } else {
            warnNoVoice(voice.info)
        }
    }

    private fun speakPlain(text: String, flush: Boolean) {
        val ok = voice.speak(text, UTT_PLAIN, flush = flush)
        if (ok) {
            speaking = true
            setOrb(OrbView.Mode.SPEAKING)
        } else {
            warnNoVoice(voice.info)
        }
    }

    private fun onSpeechDone(id: String) {
        if (id != UTT_ANSWER && id != UTT_PLAIN) return   // pedaços intermediários da fala em fluxo
        speaking = false
        if (orbMode == OrbView.Mode.SPEAKING) setOrb(OrbView.Mode.IDLE)
        if (id == UTT_ANSWER && voice.ready) reopen()
    }

    /** Avisa uma vez, na tela, que a central não tem voz e o que fazer. */
    private fun warnNoVoice(info: String) {
        if (voiceWarned || voice.ready) return
        voiceWarned = true
        Toast.makeText(this, "Sem voz: $info As respostas ficam só na tela. Veja Configurações > Voz.", Toast.LENGTH_LONG).show()
    }

    companion object {
        /** v117: de quanto em quanto tempo a tela levada ao painel confere a trava do P. */
        const val PANEL_GUARD_MS = 1_000L
        const val EXTRA_LISTEN = "ouvir"
        /**
         * v106 (auditoria SEG-09): a tela é aberta por qualquer app (é a do ícone); o "abrir já ouvindo" só vale com esta
         * senha, sorteada quando o app abre, que só a janelinha do próprio Jarvis conhece. Outro app não abre o microfone.
         */
        const val EXTRA_LISTEN_TOKEN = "ouvir_senha"
        val LISTEN_TOKEN: String = java.util.UUID.randomUUID().toString()

        internal fun listenAllowed(i: Intent): Boolean =
            i.getBooleanExtra(EXTRA_LISTEN, false) && i.getStringExtra(EXTRA_LISTEN_TOKEN) == LISTEN_TOKEN
        /** Abrir já numa aba (v75: o "Jarvis" do pop-up da Estrada abre a aba Estrada). */
        const val EXTRA_TAB = "aba"

        /** Daqui a quantos ms conferir se a leitura do carro, com [age] ms, passou do prazo; null = não precisa. */
        internal fun staleCheckIn(age: Long?, limit: Long): Long? = if (age == null || age > limit) null else limit - age + 200
        private const val REQ_MIC = 7
        private const val UTT_ANSWER = "resposta"
        private const val UTT_PLAIN = "aviso"

        fun speechIntent(ctx: android.content.Context): Intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
                // v126: espera um pouco mais nas pausas antes de encerrar a vez (o Google pode não seguir: não atrapalha)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_MS)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_MS)
            }

        /** v126: o silêncio que encerra a sua vez de falar (as pausas no meio da frase não cortam). */
        const val SILENCE_MS = 1_500L

        /** O último tamanho anotado (para não repetir a cada volta para a tela). */
        @Volatile private var areaLogged: String? = null

        /** O ritmo de leitura do portão pela distância de casa, em metros (fora o portão andando: 3 s). */
        fun gateEveryMs(homeM: Float, closed: Boolean): Long = when {
            homeM <= 300f && !closed -> 5_000L
            homeM <= 2_000f -> 30_000L
            homeM <= 50_000f -> 2 * 60_000L
            else -> 30 * 60_000L
        }

        fun speechError(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "Não ouvi nada. Toque no microfone quando quiser falar."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Sem internet para o reconhecimento de voz."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta a permissão do microfone."
            else -> "O microfone parou (código $error)."
        }
    }
}
