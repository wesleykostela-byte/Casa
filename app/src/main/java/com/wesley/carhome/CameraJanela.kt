package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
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
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.util.VLCVideoLayout
import java.net.InetSocketAddress
import java.net.Socket
import org.videolan.libvlc.MediaPlayer as VlcPlayer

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
 * - O vídeo é tocado pelo Media3 (ExoPlayer, RTSP forçando TCP, sem som); se ele der erro ou não mostrar imagem em 8 s, pela
 *   LibVLC (a do VLC, que já abre essa câmera).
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
    /** Sem imagem do Media3 neste tempo: tenta a LibVLC. */
    const val EXO_FRAME_MS = 8_000L
    /** Sem imagem da LibVLC neste tempo: desiste e fecha. */
    const val VLC_FRAME_MS = 12_000L
    const val SAY_ONLY_HOME = "Câmera disponível só no Wi-Fi de casa"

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
    private var libVlc: LibVLC? = null
    private var vlc: VlcPlayer? = null
    /** Cada abertura tem um número: respostas atrasadas de uma janelinha já fechada são ignoradas. */
    private var session = 0
    private var gotFrame = false
    /** O carro esteve ligado com a janelinha aberta (só então "desligou" fecha: aberta com o carro em espera, fica). */
    private var sawOn = false
    private var armedUntil = 0L
    /** O login e a senha desta abertura, só para tirar das mensagens de erro antes do registro. */
    private var hideLogin = ""
    private var hidePass = ""

    val isOpen: Boolean get() = root != null

    // ---------- o endereço ----------

    internal data class Target(val host: String, val port: Int)

    /** "192.168.1.2" ou "192.168.1.2:554"; vazio = o padrão. Null = não é um endereço. */
    internal fun target(ip: String): Target? {
        val t = ip.trim().ifEmpty { DEFAULT_IP }
        val host = t.substringBefore(':').trim()
        val port = if (t.contains(':')) t.substringAfter(':').trim().toIntOrNull() ?: return null else DEFAULT_PORT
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
        "(?i)\\bc[aâ]mera\\s+(?:d[aeo]\\s+)?garagem\\b|\\bmostr[ae]\\s+(?:a\\s+)?garagem\\b|\\b(?:ver|v[eê])\\s+a\\s+garagem\\b"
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

    private fun openNow(app: Context, from: String) {
        if (root != null) {
            Registro.i(TAG, "pedido ($from) com a janelinha já aberta")
            return
        }
        val cfg = Config(app)
        val login = cfg.cameraLogin
        val senha = cfg.cameraPassword
        val t = target(cfg.cameraIp)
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
        Registro.i(TAG, "abrindo ($from): ${t.host}:${t.port}, imagem leve")
        main.removeCallbacks(guard)
        main.post(guard)
        Thread({
            val ok = reachable(t, CONNECT_MS)
            main.post {
                if (s != session || root == null) return@post
                if (!ok) {
                    val vpn = vpnOn(app)
                    Registro.i(TAG, "a câmera não respondeu em ${CONNECT_MS / 1000} s (${if (vpn) "com uma VPN ligada" else "sem VPN"})")
                    say(if (vpn) "Não consegui falar com a câmera agora, nem pela VPN." else SAY_ONLY_HOME)
                    main.postDelayed({ if (s == session) close("a câmera não respondeu") }, 3_000L)
                    return@post
                }
                startExo(app, s, rtspUrl(t, login, senha))
            }
        }, "camera-conexao").apply { isDaemon = true }.start()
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
        releasePlayers()
        try { wm(r.context).removeView(r) } catch (e: Exception) { }
        r.tag = null
        winRef = null
        hideLogin = ""
        hidePass = ""
        Registro.i(TAG, "fechada ($why)")
    }

    // ---------- os players ----------

    private fun startExo(app: Context, s: Int, url: String) {
        val v = video ?: return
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
                    if (s != session || gotFrame) return
                    gotFrame = true
                    Registro.i(TAG, "imagem ao vivo (Media3)")
                    say(null)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (s != session) return
                    Registro.w(TAG, "o Media3 parou: ${error.errorCodeName}: ${redact(error.message.orEmpty())}${error.cause?.let { "; ${it.javaClass.simpleName}: ${redact(it.message.orEmpty())}" } ?: ""}")
                    // fora deste aviso do player: ele é liberado na troca
                    main.post { if (!gotFrame) startVlc(app, s, url) else lost(s) }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    if (s != session || state != Player.STATE_ENDED) return
                    Registro.w(TAG, "o Media3 chegou ao fim do vídeo (a câmera parou de mandar)")
                    main.post { if (!gotFrame) startVlc(app, s, url) else lost(s) }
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
                if (s == session && !gotFrame && exo != null) {
                    Registro.w(TAG, "o Media3 não mostrou imagem em ${EXO_FRAME_MS / 1000} s: tento pela LibVLC")
                    startVlc(app, s, url)
                }
            }, EXO_FRAME_MS)
        } catch (e: Throwable) {
            Registro.w(TAG, "o Media3 não abriu: ${e.javaClass.simpleName}: ${redact(e.message.orEmpty())}")
            startVlc(app, s, url)
        }
    }

    private fun startVlc(app: Context, s: Int, url: String) {
        if (s != session) return
        releaseExo()
        if (vlc != null) return
        val v = video ?: return
        say("Conectando na câmera…")
        try {
            val lib = LibVLC(app, arrayListOf("--rtsp-tcp", "--network-caching=300", "--no-audio", "--no-stats"))
            libVlc = lib
            val layout = VLCVideoLayout(app)
            v.addView(layout, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val mp = VlcPlayer(lib)
            vlc = mp
            mp.attachViews(layout, null, false, false)
            mp.setEventListener { e ->
                main.post {
                    if (s != session) return@post
                    when (e.type) {
                        VlcPlayer.Event.Vout -> if (e.voutCount > 0 && !gotFrame) {
                            gotFrame = true
                            Registro.i(TAG, "imagem ao vivo (LibVLC)")
                            say(null)
                        }
                        VlcPlayer.Event.EncounteredError -> {
                            Registro.w(TAG, "a LibVLC também não abriu o vídeo")
                            if (gotFrame) lost(s) else fail(s)
                        }
                        VlcPlayer.Event.EndReached -> {
                            Registro.w(TAG, "a LibVLC chegou ao fim do vídeo (a câmera parou de mandar)")
                            if (gotFrame) lost(s) else fail(s)
                        }
                    }
                }
            }
            val m = Media(lib, Uri.parse(url))
            m.setHWDecoderEnabled(true, false)
            m.addOption(":network-caching=300")
            m.addOption(":rtsp-tcp")
            m.addOption(":no-audio")
            mp.media = m
            m.release()
            mp.play()
            main.postDelayed({
                if (s == session && !gotFrame) {
                    Registro.w(TAG, "a LibVLC não mostrou imagem em ${VLC_FRAME_MS / 1000} s")
                    fail(s)
                }
            }, VLC_FRAME_MS)
        } catch (e: Throwable) {
            Registro.w(TAG, "a LibVLC não abriu: ${e.javaClass.simpleName}: ${redact(e.message.orEmpty())}")
            fail(s)
        }
    }

    /** Nenhum dos dois mostrou imagem: avisa e fecha. */
    private fun fail(s: Int) {
        if (s != session) return
        releasePlayers()
        say("Não consegui abrir o vídeo da câmera.")
        main.postDelayed({ if (s == session) close("o vídeo não abriu") }, 4_000L)
    }

    /** A imagem estava vindo e caiu (saiu do alcance do Wi-Fi, por exemplo). */
    private fun lost(s: Int) {
        if (s != session) return
        releasePlayers()
        say("A imagem da câmera caiu.")
        main.postDelayed({ if (s == session) close("a imagem caiu") }, 3_000L)
    }

    private fun releasePlayers() {
        releaseExo()
        releaseVlc()
    }

    private fun releaseExo() {
        val p = exo ?: return
        exo = null
        try {
            p.stop()
            p.release()
        } catch (e: Exception) { }
        video?.let { v -> (0 until v.childCount).map { v.getChildAt(it) }.filterIsInstance<SurfaceView>().forEach { v.removeView(it) } }
    }

    private fun releaseVlc() {
        val mp = vlc
        vlc = null
        if (mp != null) {
            try {
                mp.setEventListener(null)
                mp.stop()
                mp.detachViews()
                mp.release()
            } catch (e: Exception) { }
        }
        libVlc?.let { try { it.release() } catch (e: Exception) { } }
        libVlc = null
        video?.let { v -> (0 until v.childCount).map { v.getChildAt(it) }.filterIsInstance<VLCVideoLayout>().forEach { v.removeView(it) } }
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

    /** A câmera responde nesse endereço? (só abre e fecha a conexão; nada de login) */
    internal fun reachable(t: Target, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(t.host, t.port), timeoutMs) }
        true
    } catch (e: Exception) {
        false
    }

    /** Há uma VPN ligada (é por ela que a câmera responde fora de casa)? */
    @Suppress("DEPRECATION")
    private fun vpnOn(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (e: Exception) {
        false
    }
}
