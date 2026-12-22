package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import java.net.InetSocketAddress
import java.net.Socket

/**
 * v122 (pedido do Wesley em 20/12): a câmera da garagem (iCSee X6E-WEQ) ao vivo numa janelinha por cima dos outros apps,
 * como a do modo voz. Abre pelo botão "Câmera da garagem" da tela principal, pelo "Testar a câmera" das Configurações e pela
 * voz ("câmera da garagem").
 *
 * - O endereço é o mesmo que o VLC abre: rtsp://IP:554/user=LOGIN_password=SENHA&channel=0&stream=1.sdp (stream=1 é a imagem
 *   leve, para não pesar a central). O IP, o login e a senha ficam só no aparelho, digitados em Configurações: nada disso vai
 *   para o código, para o GitHub ou para o registro.
 * - Primeiro confere se a câmera responde (5 s). Não respondeu: "Câmera disponível só no Wi-Fi de casa" e fecha. Fora de
 *   casa ela responde pela VPN de casa (o mesmo IP); com uma VPN ligada e sem resposta, a frase diz isso.
 * - v125: acionou o portão pelo carro (voz, tela, sinal de luz, de longe com o PIN), a câmera abre sozinha, a qualquer
 *   distância, para ver se há alguém ou alguma coisa perto do portão (pedido do Wesley em 20/12). Aberta assim, fecha
 *   sozinha depois de [AUTO_CLOSE_MS] se ninguém mexer nela; de ré, espera sair da ré (até [REVERSE_WAIT_MS]).
 * - v124: numa rede com a mesma faixa da de casa (a Starlink dá 192.168.1.x), o 192.168.1.2 é procurado na rede dela e a
 *   VPN não ajuda. Por isso há a ponte do Fire Stick (o app Casa na TV), no endereço 100.x dele no Tailscale, que nunca
 *   coincide: a câmera direto e a ponte são conferidas ao mesmo tempo, e o direto tem a preferência.
 * - O vídeo é tocado pelo Media3 (ExoPlayer, RTSP forçando TCP, sem som). v123: só ele (no teste do Wesley em 20/12 a imagem
 *   veio pelo ExoPlayer e não pela LibVLC, que saiu do app). Sem imagem em 10 s, tenta mais uma vez; a imagem que cai (o Wi-Fi
 *   piscou) reconecta sozinha até 3 vezes, conferindo antes se a câmera responde (fora de casa: "só no Wi-Fi de casa").
 * - O vídeo só roda com a janelinha aberta: ao fechar, o player é liberado na hora. De ré, a janelinha some (a câmera de ré
 *   fica livre) e volta ao sair da ré; com o carro desligado, fecha.
 * - "Abrir portão": o mesmo comando do botão Abrir da tela principal (a mesma regra de distância de casa), com o mesmo
 *   toque duplo de confirmação. A janelinha pode ser arrastada pelo título.
 */
@OptIn(UnstableApi::class)
object CameraJanela {
    private const val TAG = "câmera"
    const val DEFAULT_IP = "192.168.1.2"
    const val DEFAULT_PORT = 554
    /** A câmera tem este tempo para responder; depois, "Câmera disponível só no Wi-Fi de casa". */
    const val CONNECT_MS = 5_000
    /** Sem imagem do player neste tempo: tenta de novo (ou desiste, depois de [MAX_TRIES]). */
    const val FIRST_FRAME_MS = 10_000L
    /** Tentativas até a primeira imagem. */
    const val MAX_TRIES = 2
    /** Reconexões depois que a imagem já veio (zeram depois de [STABLE_MS] de imagem). */
    const val MAX_RECONNECTS = 3
    const val STABLE_MS = 60_000L
    private const val RETRY_DELAY_MS = 1_000L
    const val SAY_ONLY_HOME = "Câmera disponível só no Wi-Fi de casa"
    /** v124: a porta da ponte do Fire Stick (o app Casa na TV). */
    const val BRIDGE_PORT = 8554
    /** v124: quanto a câmera direto tem para responder antes de a ponte (se já respondeu) ser usada. */
    private const val DIRECT_FIRST_MS = 1_500L
    /** v125: com a VPN desligada, quanto o Tailscale tem para ficar de pé antes de a ponte ser conferida. */
    private const val VPN_WAIT_MS = 6_000L
    /** v125: aberta sozinha pelo portão, fecha depois deste tempo sem ninguém mexer nela. */
    const val AUTO_CLOSE_MS = 90_000L
    /** v125: portão acionado de ré: a câmera espera sair da ré por até este tempo. */
    const val REVERSE_WAIT_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())

    /**
     * A janelinha aberta. Quem a segura é a própria janela (a vista de fora guarda este objeto na tag, e o sistema segura a
     * vista enquanto ela está na tela); aqui fica só uma referência fraca, então nada fica preso depois de fechar.
     */
    private class Win(val root: View, val status: TextView, val video: FrameLayout, val gate: TextView)

    private var winRef: java.lang.ref.WeakReference<Win>? = null
    private val win: Win? get() = winRef?.get()
    private val root: View? get() = win?.root
    private val status: TextView? get() = win?.status
    private val video: FrameLayout? get() = win?.video
    private val gateBtn: TextView? get() = win?.gate
    private var exo: ExoPlayer? = null
    /** Cada player tem um número: avisos e prazos de um player já liberado são ignorados. */
    private var playerToken = 0
    /** Este player já mostrou imagem? ([gotFrame]: alguma imagem nesta abertura) */
    private var playerFrame = false
    private var playingSince = 0L
    private var tries = 0
    private var reconnects = 0
    /** Cada abertura tem um número: respostas atrasadas de uma janelinha já fechada são ignoradas. */
    private var session = 0
    private var gotFrame = false
    /** O carro esteve ligado com a janelinha aberta (só então "desligou" fecha: aberta com o carro em espera, fica). */
    private var sawOn = false
    private var armedUntil = 0L
    /** O login e a senha desta abertura, só para tirar das mensagens de erro antes do registro. */
    private var hideLogin = ""
    private var hidePass = ""
    /** v124: por onde a imagem desta abertura está vindo ("direto" ou "pela ponte do Fire Stick"), para o registro. */
    private var viaNow = ""
    /** v125: aberta sozinha pelo portão e ninguém mexeu nela ainda (fecha em [AUTO_CLOSE_MS]). */
    private var autoArmed = false
    private val autoCloser = Runnable {
        if (autoArmed && root != null) close("aberta sozinha pelo portão: ${AUTO_CLOSE_MS / 1000} s sem mexer nela")
    }

    /** v124: os caminhos desta abertura: a câmera direto e, se configurada, a ponte do Fire Stick. */
    private class Rota(val camera: Target, val bridge: Target?, val login: String, val senha: String)

    val isOpen: Boolean get() = root != null

    // ---------- o endereço ----------

    internal data class Target(val host: String, val port: Int)

    /** "192.168.1.2" ou "192.168.1.2:554"; vazio = o padrão. Null = não é um endereço. */
    internal fun target(ip: String, defaultPort: Int = DEFAULT_PORT): Target? {
        val t = ip.trim().ifEmpty { DEFAULT_IP }
        val host = t.substringBefore(':').trim()
        val port = if (t.contains(':')) t.substringAfter(':').trim().toIntOrNull() ?: return null else defaultPort
        if (host.isEmpty() || port !in 1..65535 || !host.matches(Regex("[A-Za-z0-9.\\-]+"))) return null
        return Target(host, port)
    }

    /** O endereço que o VLC abre (stream=1: a imagem leve). */
    internal fun rtspUrl(t: Target, login: String, senha: String): String =
        "rtsp://${t.host}:${t.port}/user=${login}_password=${senha}&channel=0&stream=1.sdp"

    /** Para o registro: sem o login e sem a senha, nem no endereço nem soltos numa mensagem de erro. */
    internal fun redact(text: String, login: String = hideLogin, senha: String = hidePass): String {
        var s = text.replace(Regex("user=\\S*?_password=[^&\\s]*"), "user=***_password=***")
        if (senha.length >= 3) s = s.replace(senha, "***")
        if (login.length >= 3) s = s.replace(login, "***")
        return s
    }

    /** O pedido de voz: "câmera da garagem", "mostra a garagem", "quero ver a garagem". */
    internal val VOICE = Regex(
        // v126 (registro de 21/12: "imagens da garagem" foi para o Claude, que disse não ter câmera): também "imagem/imagens/
        // vídeo da garagem", "câmera do portão", "mostra o portão", "ver o portão", "abre a câmera"
        "(?i)\\b(?:c[aâ]mera|imagem|imagens|v[ií]deo)\\s+(?:d[aeo]\\s+)?(?:garagem|port[aã]o)\\b" +
            "|\\bmostr(?:[ae]|ar)\\s+(?:a\\s+|o\\s+)?(?:garagem|port[aã]o)\\b" +
            "|\\b(?:ver|v[eê])\\s+(?:a\\s+|o\\s+)?(?:garagem|port[aã]o)\\b" +
            // "abre a câmera" sozinho é a da garagem; "liga a câmera de ré" (e as do carro) não
            "|\\b(?:abr[ae]|abrir|lig[ae]|ligar)\\s+a\\s+c[aâ]mera\\b(?!\\s+(?:de\\s+r[eé]|traseira|frontal|da\\s+frente|360|do\\s+carro|de\\s+tr[aá]s))"
    )

    // ---------- abrir e fechar ----------

    const val SAY_NOT_SET = "A câmera da garagem ainda não está configurada: coloque o IP, o login e a senha em Configurações."
    const val SAY_REVERSE = "De ré, a câmera da garagem não abre por cima da câmera de ré."

    /** Por que não abre agora (para a resposta de voz); null = pode abrir. */
    fun whyNot(ctx: Context): String? {
        val cfg = Config(ctx.applicationContext)
        if (cfg.cameraLogin.isBlank() || cfg.cameraPassword.isBlank() || target(cfg.cameraIp) == null) return SAY_NOT_SET
        if (CarNow.reversing()) return SAY_REVERSE
        return null
    }

    /** Abre a janelinha (de qualquer linha). [from] vai para o registro: "tela", "voz", "configurações". */
    fun open(ctx: Context, from: String) {
        val app = ctx.applicationContext
        main.post { openNow(app, from) }
    }

    /** v125: o que fazer quando o portão é acionado pelo carro. */
    internal enum class GateAuto { SKIP, RENEW, WAIT_REVERSE, OPEN }

    internal fun gateAuto(optionOn: Boolean, configured: Boolean, isOpen: Boolean, reversing: Boolean): GateAuto = when {
        !optionOn || !configured -> GateAuto.SKIP
        isOpen -> GateAuto.RENEW
        reversing -> GateAuto.WAIT_REVERSE
        else -> GateAuto.OPEN
    }

    /**
     * v125: o portão foi acionado pelo carro ([origin]: "voz", "tela", "sinal de luz"...): abre a câmera sozinha, a qualquer
     * distância. Sem a câmera configurada ou com a opção desligada, nada. De qualquer linha.
     */
    fun openForGate(ctx: Context, origin: String) {
        val app = ctx.applicationContext
        main.post {
            val cfg = Config(app)
            val configured = cfg.cameraLogin.isNotBlank() && cfg.cameraPassword.isNotBlank() && target(cfg.cameraIp) != null
            when (gateAuto(cfg.cameraOnGate, configured, root != null, CarNow.reversing())) {
                GateAuto.SKIP -> { }
                // já aberta: se foi aberta sozinha, o prazo para fechar recomeça
                GateAuto.RENEW -> if (autoArmed) {
                    main.removeCallbacks(autoCloser)
                    main.postDelayed(autoCloser, AUTO_CLOSE_MS)
                }
                GateAuto.WAIT_REVERSE -> {
                    Registro.i(TAG, "portão acionado ($origin) de ré: a câmera abre quando sair da ré")
                    waitReverse(app, origin, SystemClock.elapsedRealtime() + REVERSE_WAIT_MS)
                }
                GateAuto.OPEN -> openNow(app, "portão acionado: $origin", auto = true)
            }
        }
    }

    private fun waitReverse(app: Context, origin: String, until: Long) {
        main.postDelayed({
            when {
                root != null -> { }
                !CarNow.reversing() -> openNow(app, "portão acionado: $origin, depois da ré", auto = true)
                SystemClock.elapsedRealtime() < until -> waitReverse(app, origin, until)
                else -> Registro.i(TAG, "continuou de ré por ${REVERSE_WAIT_MS / 1000} s: a câmera do portão não abriu")
            }
        }, 500L)
    }

    /** v125: mexeu na janelinha aberta sozinha: ela fica aberta (sem o prazo de [AUTO_CLOSE_MS]). */
    private fun keepOpen() {
        if (!autoArmed) return
        autoArmed = false
        main.removeCallbacks(autoCloser)
        Registro.i(TAG, "mexeu na janelinha aberta pelo portão: ela fica aberta")
    }

    private fun openNow(app: Context, from: String, auto: Boolean = false) {
        if (root != null) {
            Registro.i(TAG, "pedido ($from) com a janelinha já aberta")
            return
        }
        val cfg = Config(app)
        val login = cfg.cameraLogin
        val senha = cfg.cameraPassword
        val t = target(cfg.cameraIp)
        // v124: a ponte do Fire Stick (vazio = sem ponte)
        val bridge = cfg.cameraBridge.takeIf { it.isNotBlank() }?.let { target(it, BRIDGE_PORT) }
        if (login.isBlank() || senha.isBlank() || t == null) {
            Registro.i(TAG, "pedido ($from), mas a câmera não está configurada")
            toast(app, SAY_NOT_SET)
            return
        }
        if (!Settings.canDrawOverlays(app)) {
            Registro.w(TAG, "pedido ($from), mas sem a permissão de mostrar por cima dos outros apps")
            toast(app, "Falta a permissão de mostrar o Jarvis por cima dos outros apps.")
            return
        }
        if (CarNow.reversing()) {
            Registro.i(TAG, "pedido ($from) de ré: a câmera de ré fica livre")
            toast(app, SAY_REVERSE)
            return
        }
        val s = ++session
        hideLogin = login
        hidePass = senha
        gotFrame = false
        tries = 0
        reconnects = 0
        sawOn = CarNow.fresh(15_000L)?.on == true
        armedUntil = 0L
        try {
            buildWindow(app)
        } catch (e: Exception) {
            Registro.e(TAG, "a janelinha da câmera não abriu", e)
            close("a janelinha não abriu")
            return
        }
        say("Conectando na câmera…")
        // v125: aberta sozinha pelo portão: fecha sozinha se ninguém mexer nela
        autoArmed = auto
        main.removeCallbacks(autoCloser)
        if (auto) main.postDelayed(autoCloser, AUTO_CLOSE_MS)
        Registro.i(TAG, "abrindo ($from): ${t.host}:${t.port}, imagem leve" + (bridge?.let { ", com a ponte do Fire Stick em ${it.host}:${it.port}" } ?: ""))
        main.removeCallbacks(guard)
        main.post(guard)
        connect(app, s, Rota(t, bridge, login, senha))
    }

    /** v124: o resultado de uma tentativa de conexão (com o motivo, para o registro). */
    internal data class Probe(val ok: Boolean, val ms: Long, val why: String)

    /** v124: por onde abrir o vídeo. */
    internal enum class Via { DIRECT, BRIDGE, NONE }

    /** A câmera direto tem a preferência; a ponte entra quando o direto não responde (a Starlink, com a faixa de casa). */
    internal fun via(direct: Probe?, bridge: Probe?): Via = when {
        direct?.ok == true -> Via.DIRECT
        bridge?.ok == true -> Via.BRIDGE
        else -> Via.NONE
    }

    /**
     * Confere a câmera direto e a ponte do Fire Stick ao mesmo tempo (5 s) e abre o player pelo caminho que respondeu (o
     * direto tem 1,5 s de preferência). Nenhum: "só no Wi-Fi de casa" (sem VPN) e fecha.
     */
    private fun connect(app: Context, s: Int, r: Rota) {
        Thread({
            val start = SystemClock.elapsedRealtime()
            // v125: sem a VPN de pé, pede ao Tailscale para conectar; a ponte só responde por ela, então espera um pouco
            val startVpn = !vpnOn(app) && Config(app).tailscaleAuto && TailscaleVpn.installed(app)
            if (startVpn && r.bridge == null) TailscaleVpn.ask(app, "abrindo a câmera")
            val results = java.util.concurrent.atomic.AtomicReferenceArray<Probe>(2)
            val directDone = java.util.concurrent.CountDownLatch(1)
            val bridgeDone = java.util.concurrent.CountDownLatch(if (r.bridge != null) 1 else 0)
            Thread({
                results.set(0, probe(r.camera, CONNECT_MS))
                directDone.countDown()
            }, "camera-direto").apply { isDaemon = true }.start()
            r.bridge?.let { b ->
                Thread({
                    if (startVpn) {
                        main.post { if (s == session && !gotFrame) say("Ligando o Tailscale…") }
                        TailscaleVpn.ensureAndWait(app, VPN_WAIT_MS, "abrindo a câmera")
                        main.post { if (s == session && !gotFrame) say("Conectando na câmera…") }
                    }
                    results.set(1, probe(b, CONNECT_MS))
                    bridgeDone.countDown()
                }, "camera-ponte").apply { isDaemon = true }.start()
            }
            fun left(total: Long) = (total - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0L)
            val ms = java.util.concurrent.TimeUnit.MILLISECONDS
            val limit = CONNECT_MS + 500L + if (startVpn && r.bridge != null) VPN_WAIT_MS else 0L
            directDone.await(DIRECT_FIRST_MS, ms)
            if (results.get(0)?.ok != true) {
                bridgeDone.await(left(limit), ms)
                if (results.get(1)?.ok != true) directDone.await(left(limit), ms)
            }
            val d = results.get(0)
            val b = results.get(1)
            val chosen = via(d, b)
            main.post {
                if (s != session || root == null) return@post
                Registro.i(TAG, describe(r, d, b))
                when (chosen) {
                    Via.DIRECT -> startExo(app, s, r, r.camera, "direto")
                    Via.BRIDGE -> startExo(app, s, r, r.bridge!!, "pela ponte do Fire Stick")
                    Via.NONE -> {
                        val vpn = vpnOn(app)
                        Registro.i(TAG, "a câmera não respondeu em ${CONNECT_MS / 1000} s (${if (vpn) "com uma VPN ligada" else "sem VPN"})")
                        say(
                            when {
                                !vpn -> SAY_ONLY_HOME
                                r.bridge != null -> "Não consegui falar com a câmera agora, nem pela ponte do Fire Stick."
                                else -> "Não consegui falar com a câmera agora, nem pela VPN."
                            },
                        )
                        main.postDelayed({ if (s == session) close("a câmera não respondeu") }, 3_000L)
                    }
                }
            }
        }, "camera-conexao").apply { isDaemon = true }.start()
    }

    /** Para o registro: como cada caminho respondeu (sem login e senha). */
    private fun describe(r: Rota, d: Probe?, b: Probe?): String {
        fun one(p: Probe?) = when {
            p == null -> "sem resposta ainda"
            p.ok -> "respondeu em ${p.ms} ms"
            else -> "${p.why} (${p.ms} ms)"
        }
        return "direto ${r.camera.host}:${r.camera.port}: ${one(d)}" +
            (r.bridge?.let { "; ponte ${it.host}:${it.port}: ${one(b)}" } ?: "; sem ponte configurada")
    }

    /** O que fazer quando o player para ou não mostra imagem. */
    internal enum class Next { RETRY, RECONNECT, GIVE_UP, LOST }

    internal fun next(gotFrame: Boolean, tries: Int, reconnects: Int): Next = when {
        !gotFrame && tries < MAX_TRIES -> Next.RETRY
        !gotFrame -> Next.GIVE_UP
        reconnects < MAX_RECONNECTS -> Next.RECONNECT
        else -> Next.LOST
    }

    private fun problem(app: Context, s: Int, r: Rota) {
        if (s != session) return
        // a imagem estava firme havia um tempo: a queda de agora não conta junto com as antigas
        if (gotFrame && playerFrame && SystemClock.elapsedRealtime() - playingSince >= STABLE_MS) reconnects = 0
        releaseExo()
        when (next(gotFrame, tries, reconnects)) {
            Next.RETRY -> {
                Registro.i(TAG, "tento abrir o vídeo de novo")
                say("Conectando na câmera…")
                main.postDelayed({ if (s == session) connect(app, s, r) }, RETRY_DELAY_MS)
            }
            Next.RECONNECT -> {
                reconnects++
                Registro.i(TAG, "a imagem caiu: reconectando ($reconnects de $MAX_RECONNECTS)")
                say("Reconectando na câmera…")
                main.postDelayed({ if (s == session) connect(app, s, r) }, RETRY_DELAY_MS)
            }
            Next.GIVE_UP -> fail(s)
            Next.LOST -> lost(s)
        }
    }

    /** Fecha a janelinha e libera o player na hora (de qualquer linha). */
    fun close(why: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { close(why) }
            return
        }
        val r = root ?: return
        session++
        main.removeCallbacks(guard)
        main.removeCallbacks(autoCloser)
        autoArmed = false
        releaseExo()
        try { wm(r.context).removeView(r) } catch (e: Exception) { }
        r.tag = null
        winRef = null
        hideLogin = ""
        hidePass = ""
        viaNow = ""
        Registro.i(TAG, "fechada ($why)")
    }

    // ---------- os players ----------

    private fun startExo(app: Context, s: Int, r: Rota, t: Target, how: String) {
        if (s != session) return
        val v = video ?: return
        viaNow = how
        val url = rtspUrl(t, r.login, r.senha)
        releaseExo()
        if (!gotFrame) tries++
        val token = ++playerToken
        playerFrame = false
        try {
            val surface = SurfaceView(app)
            v.addView(surface, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            // pouco buffer: é ao vivo, e o atraso da imagem é o tamanho dele
            val p = ExoPlayer.Builder(app)
                .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(500, 2_000, 250, 500).build())
                .build()
            exo = p
            // sem som: a música do carro não é interrompida
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            p.setVideoSurfaceView(surface)
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (s != session || token != playerToken) return
                    if (!playerFrame) {
                        playerFrame = true
                        playingSince = SystemClock.elapsedRealtime()
                        val fmt = p.videoFormat?.let { " (${it.sampleMimeType?.substringAfter('/') ?: "?"} ${it.width}x${it.height})" }.orEmpty()
                        Registro.i(TAG, (if (gotFrame) "imagem de volta" else "imagem ao vivo") + " $viaNow" + fmt)
                        gotFrame = true
                    }
                    say(null)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (s != session || token != playerToken) return
                    Registro.w(TAG, "o player parou: ${error.errorCodeName}: ${redact(error.message.orEmpty())}${error.cause?.let { "; ${it.javaClass.simpleName}: ${redact(it.message.orEmpty())}" } ?: ""}")
                    // fora deste aviso do player: ele é liberado no problem()
                    main.post { if (s == session && token == playerToken) problem(app, s, r) }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (s != session || token != playerToken || state != Player.STATE_ENDED) return
                    Registro.w(TAG, "o vídeo acabou (a câmera parou de mandar)")
                    main.post { if (s == session && token == playerToken) problem(app, s, r) }
                }
            })
            val source = RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .setTimeoutMs(CONNECT_MS.toLong())
                .createMediaSource(MediaItem.fromUri(url))
            p.setMediaSource(source)
            p.playWhenReady = true
            p.prepare()
            main.postDelayed({
                if (s == session && token == playerToken && !playerFrame) {
                    Registro.w(TAG, "sem imagem em ${FIRST_FRAME_MS / 1000} s")
                    problem(app, s, r)
                }
            }, FIRST_FRAME_MS)
        } catch (e: Throwable) {
            Registro.w(TAG, "o player não abriu: ${e.javaClass.simpleName}: ${redact(e.message.orEmpty())}")
            problem(app, s, r)
        }
    }

    /** Não veio imagem nenhuma: avisa e fecha. */
    private fun fail(s: Int) {
        if (s != session) return
        releaseExo()
        say("Não consegui abrir o vídeo da câmera.")
        main.postDelayed({ if (s == session) close("o vídeo não abriu") }, 4_000L)
    }

    /** A imagem estava vindo, caiu e não voltou. */
    private fun lost(s: Int) {
        if (s != session) return
        releaseExo()
        say("A imagem da câmera caiu.")
        main.postDelayed({ if (s == session) close("a imagem caiu") }, 3_000L)
    }

    /** Libera o player na hora (e invalida os avisos e prazos dele). */
    private fun releaseExo() {
        playerToken++
        val p = exo ?: return
        exo = null
        try {
            p.stop()
            p.release()
        } catch (e: Exception) { }
        video?.let { v -> (0 until v.childCount).map { v.getChildAt(it) }.filterIsInstance<SurfaceView>().forEach { v.removeView(it) } }
    }

    // ---------- a janelinha ----------

    /**
     * De ré, some (a câmera de ré fica livre); se o carro desligar com ela aberta, fecha. Aberta com o carro em espera
     * (a central ligada, o carro não), fica: só o ligado → desligado fecha. Confere a cada 0,3 s.
     */
    private val guard = object : Runnable {
        override fun run() {
            val r = root ?: return
            val rev = CarNow.reversing()
            val want = if (rev) View.INVISIBLE else View.VISIBLE
            if (r.visibility != want) {
                r.visibility = want
                if (rev) Registro.i(TAG, "de ré: a janelinha some (a câmera de ré fica livre) e volta ao sair da ré")
            }
            val on = CarNow.fresh(15_000L)?.on
            if (on == true) sawOn = true
            if (on == false && sawOn) {
                close("o carro desligou")
                return
            }
            main.postDelayed(this, 300L)
        }
    }

    private fun say(text: String?) {
        val st = status ?: return
        st.text = text.orEmpty()
        st.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun onGate(app: Context) {
        keepOpen()
        val b = gateBtn ?: return
        val now = SystemClock.elapsedRealtime()
        // o mesmo toque duplo do botão Abrir da tela principal: um toque sem querer não mexe no portão
        if (now > armedUntil) {
            armedUntil = now + 3_000L
            b.text = "Toque de novo para abrir"
            main.postDelayed({ if (SystemClock.elapsedRealtime() >= armedUntil) gateBtn?.text = "Abrir portão" }, 3_100L)
            return
        }
        armedUntil = 0L
        b.text = "Abrindo o portão…"
        b.isEnabled = false
        val s = session
        Thread({
            val r = try {
                Brain.ensure(app)
                Brain.doGate(false, origin = "câmera")
            } catch (e: Exception) {
                Registro.e(TAG, "portão pela janelinha da câmera falhou", e)
                "Erro no portão: ${e.message}"
            }
            main.post {
                if (s != session) return@post
                gateBtn?.apply {
                    text = "Abrir portão"
                    isEnabled = true
                }
                say(r)
                main.postDelayed({ if (s == session && gotFrame) say(null) }, 5_000L)
            }
        }, "camera-portao").start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildWindow(app: Context) {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), app.resources.displayMetrics).toInt()
        val dm = app.resources.displayMetrics
        val videoW = (dm.widthPixels * 0.42f).toInt().coerceAtLeast(dp(360))
        val videoH = videoW * 9 / 16
        val title = TextView(app).apply {
            text = "Câmera da garagem"
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        val closeBtn = TextView(app).apply {
            text = "✕"
            textSize = 24f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            contentDescription = "Fechar a câmera"
            setPadding(dp(18), dp(2), dp(10), dp(2))
            setOnClickListener { close("botão fechar") }
        }
        val header = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        }
        val st = TextView(app).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor(0x99000000.toInt())
        }
        val vid = FrameLayout(app).apply {
            setBackgroundColor(Color.BLACK)
            addView(st, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val gate = TextView(app).apply {
            text = "Abrir portão"
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF1565C0.toInt())
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onGate(app) }
        }
        val box = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(0xF00D1620.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), 0xFF29B6F6.toInt())
            }
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(vid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, videoH))
            addView(gate, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(8) })
        }
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val w = videoW + dp(20)
        val p = WindowManager.LayoutParams(
            w,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - w - dp(24)).coerceAtLeast(0)
            y = dp(24)
        }
        // arrastar pelo título
        header.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f
            var sy = 0f
            var px = 0
            var py = 0
            override fun onTouch(view: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        keepOpen()
                        sx = e.rawX
                        sy = e.rawY
                        px = p.x
                        py = p.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = (px + (e.rawX - sx).toInt()).coerceIn(0, (dm.widthPixels - dp(80)).coerceAtLeast(0))
                        p.y = (py + (e.rawY - sy).toInt()).coerceIn(0, (dm.heightPixels - dp(80)).coerceAtLeast(0))
                        try { wm(view.context).updateViewLayout(box, p) } catch (x: Exception) { }
                    }
                }
                return true
            }
        })
        // v125: um toque na imagem também conta como "mexeu" (a janelinha aberta pelo portão fica aberta)
        box.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) keepOpen()
            false
        }
        val held = Win(box, st, vid, gate)
        box.tag = held
        wm(app).addView(box, p)
        winRef = java.lang.ref.WeakReference(held)
    }

    // ---------- auxiliares ----------

    private fun wm(ctx: Context) = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun toast(ctx: Context, text: String) {
        try { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() } catch (e: Exception) { }
    }

    /**
     * A câmera (ou a ponte) responde nesse endereço? Só abre e fecha a conexão, nada de login. v124: com o tempo e o motivo
     * (ex.: "No route to host" na Starlink, onde 192.168.1.2 é procurado na rede dela), para o registro.
     */
    internal fun probe(t: Target, timeoutMs: Int): Probe {
        val start = SystemClock.elapsedRealtime()
        return try {
            Socket().use { it.connect(InetSocketAddress(t.host, t.port), timeoutMs) }
            Probe(true, SystemClock.elapsedRealtime() - start, "ok")
        } catch (e: java.net.SocketTimeoutException) {
            Probe(false, SystemClock.elapsedRealtime() - start, "sem resposta")
        } catch (e: Exception) {
            Probe(false, SystemClock.elapsedRealtime() - start, (e.message ?: e.javaClass.simpleName).substringAfterLast(": ").take(80))
        }
    }

    /** Há uma VPN ligada (é por ela que a câmera responde fora de casa)? */
    private fun vpnOn(ctx: Context): Boolean = TailscaleVpn.vpnOn(ctx)
}
