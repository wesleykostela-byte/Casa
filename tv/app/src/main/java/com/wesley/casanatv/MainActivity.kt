package com.wesley.casanatv

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import com.wesley.nuvem.PortaoFio
import org.videolan.libvlc.util.VLCVideoLayout
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Casa na TV: o app do Fire TV de casa. Telas: Início (portão, câmera e carro), Portão, Câmera da garagem ao vivo, BYD
 * King e Configurar (pelo celular). Tudo pelo controle: setas e OK; ⏯ aciona o portão de qualquer tela, ⏪ abre a câmera,
 * ⏩ o carro, ≡ a configuração (na câmera, ≡ troca a qualidade da imagem) e Voltar volta ao Início.
 */
class MainActivity : Activity() {
    private enum class Tela { INICIO, PORTAO, CAMERA, CARRO, CONFIGURAR }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private lateinit var aj: Ajustes
    private lateinit var ui: Ui
    private lateinit var portao: Portao
    private lateinit var carro: Carro
    private lateinit var conteudo: FrameLayout
    private lateinit var aviso: TextView

    private var tela = Tela.INICIO
    private var ativo = false
    /** Refaz os textos da tela aberta com os dados mais novos. */
    private var atualizar: (() -> Unit)? = null

    @Volatile private var gate: Portao.Info? = null
    /** O que a TV mandou o portão fazer (para mostrar "Abrindo…" até o sensor confirmar). */
    private var gateEsperado: Portao.Pos? = null
    /** v14: a última tecla do controle e a última leitura do portão (relógio desde que o aparelho ligou). */
    private var ultimaTecla = 0L
    private var ultimaLeituraPortao = 0L
    private var estado: EstadoCarro? = null
    private var carroErro: String? = null
    private var ultimaLeituraCarro = 0L

    private var camera: MotorCamera? = null
    /** v12: a tela da câmera de duas lentes (null = outra tela, ou o VLC). */
    private var lentes: TelaLentes? = null
    private var servidor: Servidor? = null
    @Volatile private var codigo = ""

    private val tique = object : Runnable {
        override fun run() {
            // o vigia também lê o portão: vale a leitura mais nova
            Portao.ultima?.let { if (it.em > (gate?.em ?: 0L)) gate = it }
            atualizar?.invoke()
            val agora = SystemClock.elapsedRealtime()
            if (mostraPortao()) {
                // direto pela rede de casa não gasta nada; pela nuvem, conforme a cota
                val cada = if (portao.temDireto()) Cota.RAPIDO_MS else Cota.intervalo(agora - ultimaTecla, aj.tuyaUsadas)
                if (cada != null && agora - ultimaLeituraPortao >= cada - 1_000L) lerPortao()
            }
            if ((tela == Tela.INICIO || tela == Tela.CARRO) && aj.carroPronto && System.currentTimeMillis() - ultimaLeituraCarro > 30_000L) lerCarro()
            cameraEsquecida(agora - ultimaTecla)
            main.postDelayed(this, 15_000L)
        }
    }

    private val esconderAviso = Runnable { aviso.visibility = View.GONE }

    /** v15: com a ligação direta, a tela muda na hora em que o portão muda. */
    private val portaoMudou: () -> Unit = { main.post { if (ativo) { if (mostraPortao() && portao.temDireto()) lerPortao() else atualizar?.invoke() } } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        aj = Ajustes(this)
        ui = Ui(this)
        portao = Portao(aj)
        carro = Carro(aj)
        estado = carro.ultimo()

        val raiz = FrameLayout(this).apply { setBackgroundColor(Cor.FUNDO) }
        conteudo = FrameLayout(this)
        raiz.addView(conteudo, FrameLayout.LayoutParams(-1, -1))
        aviso = ui.texto("", 18f, Cor.TEXTO, negrito = true).apply {
            background = ui.fundo(Cor.VIDRO, 18f, 1f, Cor.BORDA)
            setPadding(ui.dp(24), ui.dp(14), ui.dp(24), ui.dp(14))
            gravity = Gravity.CENTER
            visibility = View.GONE
            elevation = ui.dp(16).toFloat()
        }
        raiz.addView(aviso, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = ui.dp(26) })
        setContentView(raiz)
        Vigia.ligar(this)
        abrir(if (aj.algoPronto) Tela.INICIO else Tela.CONFIGURAR)
    }

    override fun onResume() {
        super.onResume()
        ativo = true
        ultimaTecla = SystemClock.elapsedRealtime()
        Direto.ouvir(portaoMudou)
        lentes?.onResume()
        aoMostrar()
        main.removeCallbacks(tique)
        main.postDelayed(tique, 15_000L)
    }

    override fun onPause() {
        ativo = false
        Direto.naoOuvir(portaoMudou)
        main.removeCallbacks(tique)
        pararTela()
        lentes?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        pararTela()
        io.shutdownNow()
        super.onDestroy()
    }

    // ---------- navegação ----------

    private fun abrir(t: Tela) {
        pararTela()
        camera = null
        lentes = null
        tela = t
        atualizar = null
        conteudo.removeAllViews()
        val v = when (t) {
            Tela.INICIO -> telaInicio()
            Tela.PORTAO -> telaPortao()
            Tela.CAMERA -> telaCamera()
            Tela.CARRO -> telaCarro()
            Tela.CONFIGURAR -> telaConfigurar()
        }
        conteudo.addView(v, FrameLayout.LayoutParams(-1, -1))
        atualizar?.invoke()
        if (ativo) aoMostrar()
    }

    /** O que cada tela liga ao aparecer (a câmera, a página de configurar) e a primeira leitura dos dados. */
    private fun aoMostrar() {
        when (tela) {
            Tela.CAMERA -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                // v6: o vigia solta a câmera enquanto ela está aberta aqui (volta sozinho ao sair)
                Visao.telaDaCamera = true
                aj.camUrl()?.let { url -> camera?.tocar(url) }
            }
            Tela.CONFIGURAR -> iniciarServidor()
            else -> {}
        }
        if (mostraPortao()) lerPortao()
        if ((tela == Tela.INICIO || tela == Tela.CARRO) && aj.carroPronto) lerCarro()
    }

    /** A tela aberta mostra o portão (e ele está configurado). */
    private fun mostraPortao(): Boolean = tela != Tela.CONFIGURAR && tela != Tela.CARRO && aj.portaoPronto

    /** v14: cada tecla do controle, antes de ela valer. Voltando a mexer depois de um tempo, o portão da tela é lido na hora. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        val agora = SystemClock.elapsedRealtime()
        ultimaTecla = agora
        if (ativo && mostraPortao() && agora - ultimaLeituraPortao > 20_000L) lerPortao()
    }

    /**
     * v14: com a tela da câmera aberta, o vigia solta a câmera. O Fire Stick fica ligado 24 h: desligando só a TV com a
     * câmera na tela, ninguém vigiava a garagem até alguém voltar ao Início. Agora, 15 minutos sem tecla nenhuma e ela fecha.
     */
    private fun cameraEsquecida(semMexer: Long) {
        if (tela != Tela.CAMERA || !aj.olhoPronto) return
        when {
            semMexer >= CAMERA_ABERTA_MS -> {
                abrir(Tela.INICIO)
                mostrarAviso("Fechei a câmera para o vigia voltar a olhar a garagem.")
            }
            semMexer >= CAMERA_ABERTA_MS - 45_000L -> mostrarAviso("A câmera vai fechar para o vigia voltar. Aperte ◀ para continuar.")
        }
    }

    /** Desliga o que a tela aberta estava usando (a câmera para na hora, para não pesar o Fire TV). */
    private fun pararTela() {
        camera?.parar()
        Visao.telaDaCamera = false
        servidor?.parar()
        servidor = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount > 0 && keyCode in TECLAS_NOSSAS) return true
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (tela != Tela.CONFIGURAR) acionarPortao()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                abrir(Tela.CAMERA)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                abrir(Tela.CARRO)
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (tela == Tela.CAMERA && aj.cameraPronta) trocarQualidade() else abrir(Tela.CONFIGURAR)
                return true
            }
            // v12: na câmera de duas lentes, para cima e para baixo trocam a visão
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.repeatCount == 0 && trocarVisao(if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1)) return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tela != Tela.INICIO && aj.algoPronto) abrir(Tela.INICIO) else super.onBackPressed()
    }

    // ---------- dados ----------

    private fun emFundo(bloco: () -> Unit) {
        if (io.isShutdown) return
        try {
            io.execute(bloco)
        } catch (e: RejectedExecutionException) { }
    }

    private fun lerPortao() {
        ultimaLeituraPortao = SystemClock.elapsedRealtime()
        emFundo {
            val i = try { portao.ler() } catch (e: Exception) { Portao.Info(Portao.Pos.DESCONHECIDO, Portao.motivo(e)) }
            main.post {
                gate = i
                if (i.pos == gateEsperado) gateEsperado = null
                atualizar?.invoke()
            }
        }
    }

    private fun lerCarro() {
        ultimaLeituraCarro = System.currentTimeMillis()
        emFundo {
            try {
                val e = carro.ler()
                main.post {
                    if (e != null) estado = e
                    carroErro = null
                    atualizar?.invoke()
                }
            } catch (x: Exception) {
                main.post {
                    carroErro = x.message ?: x.javaClass.simpleName
                    atualizar?.invoke()
                }
            }
        }
    }

    private fun acionarPortao() {
        if (!aj.portaoPronto) {
            mostrarAviso("O portão ainda não foi configurado. Aperte ≡ para configurar.")
            return
        }
        mostrarAviso("Acionando o portão…")
        // v14: o que a tela diz agora (andando, por comando da TV, não conta: apertar de novo é para parar)
        val andando = gateEsperado != null && System.currentTimeMillis() - Portao.ultimoComando in 0 until Portao.ANDAR_MS
        val mostrado = if (andando) null else gate?.pos
        emFundo {
            val msg = portao.acionar(mostrado)
            main.post {
                Portao.ultima?.let { if (it.em > (gate?.em ?: 0L)) gate = it }
                atualizar?.invoke()
                mostrarAviso(msg)
                val esperado = when {
                    msg.startsWith("Abrindo") -> Portao.Pos.ABERTO
                    msg.startsWith("Fechando") -> Portao.Pos.FECHADO
                    else -> null
                }
                val acionou = esperado != null || msg.startsWith("Acionei") || msg.startsWith("Mandei")
                if (acionou) {
                    aj.anotar(
                        when (esperado) {
                            Portao.Pos.ABERTO -> "Aberto pela TV"
                            Portao.Pos.FECHADO -> "Fechado pela TV"
                            else -> "Acionado pela TV"
                        },
                    )
                    gateEsperado = esperado
                    atualizar?.invoke()
                    for (s in listOf(3, 8, 15, 25, 35)) main.postDelayed({ if (ativo) lerPortao() }, s * 1000L)
                }
            }
        }
    }

    /** O portão como a tela mostra: o texto e se está aberto (null = não sei). */
    private fun estadoPortao(): Pair<String, Boolean?> {
        val esperado = gateEsperado
        if (esperado != null && System.currentTimeMillis() - Portao.ultimoComando in 0 until Portao.ANDAR_MS) {
            return if (esperado == Portao.Pos.ABERTO) "Abrindo…" to true else "Fechando…" to false
        }
        if (!aj.portaoPronto) return "Não configurado" to null
        val i = gate ?: return "Lendo…" to null
        return when (i.pos) {
            Portao.Pos.FECHADO -> "Fechado" to false
            Portao.Pos.ABERTO -> "Aberto" to true
            Portao.Pos.ANDANDO -> "Em movimento" to true
            Portao.Pos.DESCONHECIDO -> (if (i.erro != null) "Sem leitura" else "Sem sensor") to null
        }
    }

    /** v14: sem ninguém mexer no controle, a leitura fica espaçada: a tela diz de quando ela é (null = de agora). */
    private fun idadePortao(): String? {
        val i = gate ?: return null
        return if (aj.portaoPronto && i.erro == null && System.currentTimeMillis() - i.em > 2 * 60_000L) tempoDesde(i.em) else null
    }

    /** v17: por onde a TV fala com o portão agora (o texto dizia sempre "pela nuvem"). */
    private fun caminhoDoPortao(): String = if (portao.temDireto()) "pela rede de casa" else "pela nuvem da Tuya"

    private fun acaoPortao(aberto: Boolean?): String = when (aberto) {
        false -> "Abrir portão"
        true -> "Fechar portão"
        null -> "Acionar portão"
    }

    /** As cores do texto e do fundo do selo do portão. */
    private fun coresPortao(aberto: Boolean?): Pair<Int, Int> = when (aberto) {
        false -> Cor.AZUL_TXT to Cor.AZUL_CHIP
        true -> Cor.LARANJA_TXT to Cor.LARANJA_CHIP
        null -> Cor.SUAVE to 0x22FFFFFF
    }

    private fun mostrarAviso(texto: String) {
        aviso.text = texto
        aviso.visibility = View.VISIBLE
        main.removeCallbacks(esconderAviso)
        main.postDelayed(esconderAviso, 5_000L)
    }

    // ---------- formatos ----------

    private val ptBR = Locale("pt", "BR")

    private fun hora(): String = SimpleDateFormat("HH:mm", ptBR).format(Date())

    private fun dataHoje(): String = SimpleDateFormat("EEEE, d 'de' MMMM", ptBR).format(Date())

    private fun saudacao(): String {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            h < 12 -> "Bom dia, Wesley"
            h < 18 -> "Boa tarde, Wesley"
            else -> "Boa noite, Wesley"
        }
    }

    private fun tempoDesde(ms: Long): String {
        val d = (System.currentTimeMillis() - ms).coerceAtLeast(0L) / 1000L
        return when {
            d < 60 -> "agora há pouco"
            d < 3600 -> "há ${d / 60} min"
            d < 86_400 -> "há ${d / 3600} h"
            else -> "há ${d / 86_400} dias"
        }
    }

    private fun distancia(e: EstadoCarro): Pair<String, String> {
        val m = e.casaM
        return when {
            e.emCasa -> "Em casa" to "na garagem"
            m == null -> (e.lugar ?: "Fora de casa") to "sem a distância de casa"
            m < 1000 -> (e.lugar ?: "Perto de casa") to "a $m m de casa"
            else -> (e.lugar ?: "Fora de casa") to "a ${m / 1000} km de casa"
        }
    }

    // ---------- pedaços comuns ----------

    private fun espaco(peso: Float): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, peso) }

    private fun botaoVoltar(): View {
        val b = ui.linha(ui.icone(Icones.VOLTAR, Cor.TECLA, 16, 2.4f), ui.texto("Início", 15f, Cor.TECLA, negrito = true), espaco = 6)
        b.setPadding(ui.dp(14), ui.dp(8), ui.dp(18), ui.dp(8))
        ui.focavel(b, Cor.CARTAO, 99f) { abrir(Tela.INICIO) }
        return b
    }

    /** O topo das telas de dentro: o botão Início e a hora. */
    private fun topo(relogio: TextView, comVoltar: Boolean = true): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (comVoltar) addView(botaoVoltar())
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(relogio)
        }

    private fun rodape(vararg teclas: Pair<String, String>, direita: View? = null): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            teclas.forEachIndexed { i, (t, o) ->
                addView(ui.tecla(t, o), LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = ui.dp(22) })
            }
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            if (direita != null) addView(direita)
        }

    private fun coluna(padTopo: Int = 30): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(48), ui.dp(padTopo), ui.dp(48), ui.dp(24))
    }

    private fun textoAoVivo(extra: String?): CharSequence {
        val s = SpannableStringBuilder("●  AO VIVO")
        s.setSpan(ForegroundColorSpan(Cor.LARANJA), 0, 1, 0)
        if (extra != null) s.append("    ").append(extra)
        return s
    }

    private fun aoVivo(extra: String? = null): TextView =
        ui.texto(textoAoVivo(extra), 13f, Cor.TEXTO, negrito = true).apply {
            background = ui.fundo(Cor.VIDRO, 99f)
            setPadding(ui.dp(12), ui.dp(6), ui.dp(14), ui.dp(6))
        }

    private fun botaoPrincipal(texto: String, acao: () -> Unit): TextView =
        ui.texto(texto, 20f, Cor.FUNDO, negrito = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(28), 0, ui.dp(28), 0)
            ui.focavel(this, Cor.DESTAQUE, 15f, crescer = 1.02f, acao = acao)
        }

    private fun botaoSecundario(texto: String, acao: () -> Unit): TextView =
        ui.texto(texto, 17f, Cor.TEXTO, negrito = true).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(24), 0, ui.dp(24), 0)
            ui.focavel(this, Cor.FUNDO, 15f, borda = 1.5f, corBorda = Cor.BORDA, crescer = 1.02f, acao = acao)
        }

    // ---------- Início ----------

    private fun telaInicio(): View {
        val col = coluna()
        val relogio = ui.texto("", 46f, Cor.TEXTO, titulo = true)
        val data = ui.texto("", 15f, Cor.SUAVE)
        val saud = ui.texto("", 15f, Cor.SUAVE)
        val esquerda = ui.linha(
            ui.tile(Icones.CASA, 42, Cor.DESTAQUE, Cor.FUNDO),
            ui.coluna(ui.texto("Casa", 30f, Cor.TEXTO, titulo = true), saud, espaco = 5),
            espaco = 12,
        )
        val direita = ui.coluna(relogio, data, espaco = 5).apply { gravity = Gravity.END }
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(esquerda)
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(direita)
        })

        val cartoes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(cartoes, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = ui.dp(22); bottomMargin = ui.dp(20) })

        // portão
        val pStatus = ui.texto("", 40f, Cor.TEXTO, titulo = true)
        val pSub = ui.texto("", 14f, Cor.SUAVE)
        val pAcao = ui.texto("", 14f, Cor.TEXTO, negrito = true)
        val ok = ui.texto("⏯", 12f, Cor.FUNDO, negrito = true).apply {
            background = ui.fundo(Cor.DESTAQUE, 6f)
            setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2))
        }
        val cPortao = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(22))
            addView(ui.tile(Icones.PORTAO, 52))
            addView(espaco(1f))
            addView(ui.texto("Portão da garagem", 16f, Cor.SUAVE))
            addView(pStatus, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(8) })
            addView(pSub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(8) })
            addView(espaco(0.6f))
            addView(ui.linha(ok, pAcao, espaco = 8))
        }
        ui.focavel(cPortao, Cor.CARTAO, 16f) { abrir(Tela.PORTAO) }

        // câmera
        val caixa = FrameLayout(this).apply { background = ui.fundo(0xFF232C38.toInt(), 11f) }
        caixa.addView(ui.icone(Icones.CAMERA, Cor.SUAVE, 46, 1.6f), FrameLayout.LayoutParams(ui.dp(46), ui.dp(46), Gravity.CENTER))
        caixa.addView(aoVivo(), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(ui.dp(10), ui.dp(10), 0, 0) })
        val cSub = ui.texto("", 14f, Cor.SUAVE)
        val cCamera = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(22))
            addView(caixa, LinearLayout.LayoutParams(-1, ui.dp(132)))
            addView(espaco(1f))
            addView(ui.texto("Câmera", 16f, Cor.SUAVE), LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8) })
            addView(ui.texto("Garagem", 30f, Cor.TEXTO, titulo = true), LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8); topMargin = ui.dp(8) })
            addView(cSub, LinearLayout.LayoutParams(-2, -2).apply { marginStart = ui.dp(8); topMargin = ui.dp(8) })
        }
        ui.focavel(cCamera, Cor.CARTAO, 16f) { abrir(Tela.CAMERA) }

        // carro
        val local = ui.chip("", Cor.AZUL_TXT, Cor.AZUL_CHIP, ponto = false)
        val bat = ui.texto("", 46f, Cor.TEXTO, titulo = true)
        val barra = ui.barra(Cor.DESTAQUE, 8)
        val autonomia = ui.texto("", 14f, Cor.SUAVE)
        val quando = ui.texto("", 13f, Cor.DICA)
        val cCarro = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(22))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(ui.tile(Icones.CARRO, 52))
                addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(local)
            })
            addView(espaco(1f))
            addView(ui.texto("BYD King · bateria", 16f, Cor.SUAVE))
            addView(bat, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            addView(barra, LinearLayout.LayoutParams(-1, ui.dp(8)).apply { topMargin = ui.dp(12) })
            addView(autonomia, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(9) })
            addView(espaco(0.6f))
            addView(quando)
        }
        ui.focavel(cCarro, Cor.CARTAO, 16f) { abrir(Tela.CARRO) }

        for ((i, c) in listOf(cPortao, cCamera, cCarro).withIndex()) {
            cartoes.addView(c, LinearLayout.LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = ui.dp(22) })
        }

        val status = ui.texto("", 13f, Cor.DICA)
        col.addView(rodape("◀ ▶" to "escolher", "OK" to "abrir", "⏯" to "portão", "⏪" to "câmera", "⏩" to "carro", "≡" to "configurar", direita = status))

        atualizar = {
            relogio.text = hora()
            data.text = dataHoje()
            saud.text = saudacao()
            val (texto, aberto) = estadoPortao()
            pStatus.text = texto
            pSub.text = when {
                !aj.portaoPronto -> "Aperte ≡ para configurar"
                gate?.erro != null -> gate?.erro
                idadePortao() != null -> "visto ${idadePortao()}"
                else -> aj.historico().firstOrNull()?.let { "${it.second} · ${tempoDesde(it.first)}" } ?: caminhoDoPortao()
            }
            pAcao.text = acaoPortao(aberto)
            cSub.text = if (aj.cameraPronta) "imagem ao vivo do iCSee" else "Aperte ≡ para configurar"
            val e = estado
            if (e == null) {
                bat.text = "—"
                barra.valor(0)
                autonomia.text = if (aj.carroPronto) (carroErro ?: "esperando o carro") else "Aperte ≡ para configurar"
                quando.text = ""
                local.visibility = View.GONE
            } else {
                bat.text = e.bateria?.let { "$it%" } ?: "—"
                barra.valor(e.bateria)
                autonomia.text = e.autonomiaEletrica?.let { "≈ $it km elétricos" } ?: (e.autonomiaTotal?.let { "≈ $it km de autonomia" } ?: "")
                quando.text = carroErro?.let { "Sem atualizar: $it" } ?: "Atualizado ${tempoDesde(e.em)}"
                local.visibility = View.VISIBLE
                local.text = if (e.emCasa) "Em casa" else (e.casaM?.let { if (it < 1000) "a $it m" else "a ${it / 1000} km" } ?: "Fora")
            }
            val partes = listOfNotNull(
                if (aj.portaoPronto) "portão" else null,
                if (aj.cameraPronta) "câmera" else null,
                if (aj.carroPronto) "carro" else null,
            )
            status.text = if (partes.isEmpty()) "Nada configurado ainda" else "Conectado: " + partes.joinToString(", ")
        }
        cPortao.post { cPortao.requestFocus() }
        return col
    }

    // ---------- Portão ----------

    private fun telaPortao(): View {
        val col = coluna()
        val relogio = ui.texto("", 28f, Cor.TEXTO, titulo = true)
        col.addView(topo(relogio))

        val corpo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(corpo, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = ui.dp(20); bottomMargin = ui.dp(18) })

        val desenho = DesenhoPortao(this)
        val caminho = ui.texto("", 13f, Cor.DICA)
        val painel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ui.fundo(Cor.CARTAO, 18f)
            addView(desenho, LinearLayout.LayoutParams(ui.dp(310), ui.dp(235)))
            addView(caminho, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(16) })
        }
        corpo.addView(painel, LinearLayout.LayoutParams(0, -1, 1f))

        val chip = ui.chip("", Cor.AZUL_TXT, Cor.AZUL_CHIP)
        val sub = ui.texto("", 14f, Cor.SUAVE)
        val acao = botaoPrincipal("") { acionarPortao() }
        val verCamera = botaoSecundario("Ver câmera da garagem") { abrir(Tela.CAMERA) }
        val lista = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val direita = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.texto("Portão da garagem", 36f, Cor.TEXTO, titulo = true))
            addView(ui.linha(chip, sub, espaco = 10), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(12) })
            addView(acao, LinearLayout.LayoutParams(ui.dp(320), ui.dp(62)).apply { topMargin = ui.dp(24) })
            addView(verCamera, LinearLayout.LayoutParams(ui.dp(320), ui.dp(52)).apply { topMargin = ui.dp(14) })
            addView(ui.texto("ÚLTIMAS AÇÕES", 13f, Cor.DICA, negrito = true), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(24) })
            addView(lista, LinearLayout.LayoutParams(ui.dp(320), -2).apply { topMargin = ui.dp(6) })
        }
        corpo.addView(direita, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = ui.dp(32) })

        col.addView(rodape("OK" to "aciona", "⏯" to "abre / fecha", "⏪" to "câmera", "Voltar" to "Início"))

        var primeira = true
        atualizar = {
            relogio.text = hora()
            val (texto, aberto) = estadoPortao()
            val (corTxt, corFundo) = coresPortao(aberto)
            chip.text = "●  $texto"
            chip.setTextColor(corTxt)
            chip.background = ui.fundo(corFundo, 99f)
            sub.text = gate?.erro ?: (if (aj.portaoPronto) idadePortao()?.let { "visto $it" }.orEmpty() else "Aperte ≡ para configurar")
            acao.text = "⏯   " + acaoPortao(aberto)
            caminho.text = "Abre para cima · ${caminhoDoPortao()}"
            desenho.mostrar(if (aberto == true) 1f else 0f, animar = !primeira)
            primeira = false
            lista.removeAllViews()
            val h = aj.historico().take(3)
            if (h.isEmpty()) lista.addView(ui.texto("Nenhuma ainda.", 14f, Cor.SUAVE), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            for ((quando, oQue) in h) {
                lista.addView(
                    ui.linha(
                        ui.texto(SimpleDateFormat("dd/MM HH:mm", ptBR).format(Date(quando)), 14f, Cor.SUAVE).apply { minWidth = ui.dp(96) },
                        ui.texto(oQue, 14f, Cor.TEXTO),
                        espaco = 10,
                    ).apply { setPadding(0, ui.dp(7), 0, ui.dp(7)) },
                )
            }
        }
        acao.post { acao.requestFocus() }
        return col
    }

    // ---------- Câmera ----------

    private fun telaCamera(): View {
        val f = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val msg = ui.texto("", 18f, Cor.SUAVE).apply { gravity = Gravity.CENTER }
        // v12: no ExoPlayer, cada lente na proporção certa; o VLC mostra a imagem inteira sozinho, sem esticar
        val lt = if (aj.camMotor == "exo") {
            TelaLentes(this) { e -> msg.text = "A TV não conseguiu desenhar a imagem ($e). Aperte ≡ para tentar outro jeito." }
        } else {
            null
        }
        lentes = lt
        val video: View = lt ?: VLCVideoLayout(this)
        f.addView(video, FrameLayout.LayoutParams(-1, -1))
        val diag = ui.texto("", 12f, Cor.DICA).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.START
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            background = ui.fundo(Cor.VIDRO, 10f)
            visibility = View.GONE
        }
        val meio = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ui.dp(90), ui.dp(70), ui.dp(90), ui.dp(110))
            addView(msg, LinearLayout.LayoutParams(-1, -2))
            addView(diag, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(14) })
        }
        f.addView(meio, FrameLayout.LayoutParams(-1, -1))

        val etiqueta = aoVivo("Câmera da garagem")
        f.addView(etiqueta, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(ui.dp(32), ui.dp(24), 0, 0) })
        // o nome da lente que está na janelinha, com a tecla que troca
        val rotulo = ui.texto("", 12f, Cor.TEXTO, negrito = true).apply {
            background = ui.fundo(Cor.VIDRO, 99f)
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            visibility = View.GONE
        }
        f.addView(rotulo, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        val relogio = ui.texto("", 17f, Cor.TEXTO, negrito = true).apply {
            background = ui.fundo(Cor.VIDRO, 99f)
            setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6))
        }
        f.addView(relogio, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, ui.dp(24), ui.dp(32), 0) })

        val acao = botaoPrincipal("") { acionarPortao() }
        val voltar = botaoSecundario("Voltar ao Início") { abrir(Tela.INICIO) }
        val estadoTxt = ui.texto("", 18f, Cor.AZUL_TXT, negrito = true)
        val nomePortao = ui.texto("Portão", 13f, Cor.SUAVE)
        val qualidade = ui.texto("", 12f, Cor.DICA)
        val barra = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ui.fundo(Cor.VIDRO, 18f)
            setPadding(ui.dp(18), ui.dp(14), ui.dp(22), ui.dp(14))
            addView(acao, LinearLayout.LayoutParams(-2, ui.dp(52)))
            addView(voltar, LinearLayout.LayoutParams(-2, ui.dp(52)).apply { marginStart = ui.dp(14) })
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(ui.coluna(nomePortao, estadoTxt, qualidade, espaco = 3).apply { gravity = Gravity.END })
        }
        f.addView(barra, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(ui.dp(32), 0, ui.dp(32), ui.dp(24)) })
        if (lt != null) {
            lt.margem = ui.dp(32).toFloat()
            lt.topo = ui.dp(66).toFloat()
            lt.rodape = ui.dp(24 + 80 + 14).toFloat()
            lt.modo = aj.camVisao
            // a janelinha fica logo acima da barra, do tamanho que a barra tiver
            barra.addOnLayoutChangeListener { _, _, alto, _, _, _, _, _, _ ->
                val r = (f.height - alto + ui.dp(14)).toFloat()
                if (f.height > 0 && r != lt.rodape) lt.rodape = r
            }
            lt.aoMudarArranjo = {
                val j = lt.arranjo().firstOrNull { it.janelinha }
                rotulo.visibility = if (j == null) View.GONE else View.VISIBLE
                if (j != null) {
                    rotulo.text = "▲▼  " + if (lt.modo == Lentes.Modo.RUA) "Garagem" else "Rua"
                    rotulo.translationX = j.x + ui.dp(8)
                    rotulo.translationY = j.y + ui.dp(8)
                }
                etiqueta.text = textoAoVivo(if (lt.modo == Lentes.Modo.RUA && Lentes.duas(lt.proporcao)) "Rua" else "Câmera da garagem")
                atualizar?.invoke()
            }
        }

        if (aj.cameraPronta) {
            val cb: AvisoCamera = { texto, _, d ->
                msg.text = texto.orEmpty()
                meio.visibility = if (texto == null) View.GONE else View.VISIBLE
                diag.text = d.orEmpty()
                diag.visibility = if (d.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            camera = if (lt != null) CameraExo(this, lt, cb) else Camera(this, video as VLCVideoLayout, cb)
        } else {
            camera = null
            msg.text = "A câmera ainda não foi configurada. Aperte ≡ para configurar."
        }

        atualizar = {
            relogio.text = SimpleDateFormat("HH:mm:ss", ptBR).format(Date())
            val (texto, aberto) = estadoPortao()
            nomePortao.text = "Portão" + (idadePortao()?.let { " · $it" } ?: "")
            estadoTxt.text = "●  $texto"
            estadoTxt.setTextColor(coresPortao(aberto).first)
            acao.text = "⏯   " + acaoPortao(aberto)
            qualidade.text = (if (lt != null && Lentes.duas(lt.proporcao)) "▲▼  visão     " else "") + "≡  " + nomeCamera()
        }
        acao.post { acao.requestFocus() }
        return f
    }

    private fun nomeCamera(): String =
        (if (aj.camMotor == "exo") "ExoPlayer" else "VLC") + " · imagem " + (if (aj.camQualidade == "alta") "alta" else "leve")

    /** v12: garagem grande → rua grande → as duas lado a lado (fica guardado). false = não há duas lentes na tela. */
    private fun trocarVisao(passo: Int): Boolean {
        val lt = lentes ?: return false
        if (tela != Tela.CAMERA || !Lentes.duas(lt.proporcao)) return false
        lt.modo = lt.modo.outro(passo)
        aj.camVisao = lt.modo
        return true
    }

    /** v3: o ≡ da câmera passa pelos 4 jeitos: VLC leve → ExoPlayer leve → VLC alta → ExoPlayer alta. */
    private fun trocarQualidade() {
        val alta = aj.camQualidade == "alta"
        if (aj.camMotor == "exo") {
            aj.camMotor = "vlc"
            aj.camQualidade = if (alta) "leve" else "alta"
        } else {
            aj.camMotor = "exo"
        }
        mostrarAviso("Câmera: " + nomeCamera())
        abrir(Tela.CAMERA)
    }

    // ---------- Carro ----------

    private fun telaCarro(): View {
        val col = coluna()
        val relogio = ui.texto("", 28f, Cor.TEXTO, titulo = true)
        col.addView(topo(relogio))

        val sub = ui.texto("", 14f, Cor.SUAVE)
        val trava = ui.chip("", Cor.AZUL_TXT, Cor.AZUL_CHIP, ponto = false)
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(ui.coluna(ui.texto("BYD King", 38f, Cor.TEXTO, titulo = true), sub, espaco = 7))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(trava)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16) })

        val corpo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(corpo, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = ui.dp(18); bottomMargin = ui.dp(18) })

        val bat = ui.texto("", 76f, Cor.TEXTO, titulo = true)
        val barra = ui.barra(Cor.DESTAQUE, 12)
        val autEle = ui.texto("", 15f, Cor.TECLA)
        val tanque = ui.texto("", 17f, Cor.TEXTO, negrito = true)
        val autTotal = ui.texto("", 17f, Cor.TEXTO, negrito = true)
        val esquerda = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.fundo(Cor.CARTAO, 18f)
            setPadding(ui.dp(28), ui.dp(24), ui.dp(28), ui.dp(22))
            addView(ui.linha(ui.icone(Icones.BATERIA, Cor.SUAVE, 18), ui.texto("Bateria", 15f, Cor.SUAVE), espaco = 8))
            addView(bat, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            addView(barra, LinearLayout.LayoutParams(-1, ui.dp(12)).apply { topMargin = ui.dp(14) })
            addView(autEle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(10) })
            addView(espaco(1f))
            addView(View(this@MainActivity).apply { setBackgroundColor(Cor.LINHA) }, LinearLayout.LayoutParams(-1, ui.dp(1)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(ui.coluna(ui.texto("Tanque", 12f, Cor.DICA), tanque, espaco = 3), LinearLayout.LayoutParams(0, -2, 1f))
                addView(ui.coluna(ui.texto("Autonomia total", 12f, Cor.DICA), autTotal, espaco = 3), LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(14) })
        }
        corpo.addView(esquerda, LinearLayout.LayoutParams(0, -1, 1f))

        val lugar = ui.texto("", 30f, Cor.TEXTO, titulo = true).apply { gravity = Gravity.CENTER }
        val dist = ui.texto("", 14f, Cor.SUAVE).apply { gravity = Gravity.CENTER }
        val ligado = ui.texto("", 15f, Cor.TECLA).apply { gravity = Gravity.CENTER }
        val direita = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ui.fundo(0xFF121922.toInt(), 18f)
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
            addView(ui.icone(Icones.LOCAL, Cor.AZUL_TXT, 56, 1.8f))
            addView(lugar, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(14) })
            addView(dist, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            addView(ligado, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(18) })
        }
        corpo.addView(direita, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = ui.dp(22) })

        col.addView(rodape("⏯" to "portão", "⏪" to "câmera", "Voltar" to "Início"))

        atualizar = {
            relogio.text = hora()
            val e = estado
            if (e == null) {
                sub.text = if (aj.carroPronto) (carroErro ?: "esperando o carro mandar o primeiro estado") else "Aperte ≡ para configurar o Firebase"
                bat.text = "—"
                barra.valor(0)
                autEle.text = ""
                tanque.text = "—"
                autTotal.text = "—"
                lugar.text = "—"
                dist.text = ""
                ligado.text = ""
                trava.visibility = View.GONE
            } else {
                sub.text = (carroErro?.let { "Sem atualizar ($it) · " } ?: "") + "Atualizado ${tempoDesde(e.em)} · dados do app do carro"
                bat.text = e.bateria?.let { "$it%" } ?: "—"
                barra.valor(e.bateria)
                autEle.text = e.autonomiaEletrica?.let { "≈ $it km de autonomia elétrica" } ?: ""
                tanque.text = e.tanque?.let { "$it%" } ?: "—"
                autTotal.text = e.autonomiaTotal?.let { "$it km" } ?: "—"
                val (l, d) = distancia(e)
                lugar.text = l
                dist.text = d
                ligado.text = when {
                    e.ligado == true -> "Ligado agora"
                    e.carregando == true -> "Carregando na tomada"
                    e.desligadoEm != null -> "Desligado ${tempoDesde(e.desligadoEm ?: 0L)}"
                    else -> ""
                }
                val conhecidas = e.travas.any { it != null }
                trava.visibility = if (conhecidas) View.VISIBLE else View.GONE
                if (e.destravadas.isEmpty()) {
                    trava.text = "Travado"
                    trava.setTextColor(Cor.AZUL_TXT)
                    trava.background = ui.fundo(Cor.AZUL_CHIP, 99f)
                } else {
                    trava.text = "Destravado"
                    trava.setTextColor(Cor.LARANJA_TXT)
                    trava.background = ui.fundo(Cor.LARANJA_CHIP, 99f)
                }
            }
        }
        col.post { col.findFocus() ?: (col.getChildAt(0) as? LinearLayout)?.getChildAt(0)?.requestFocus() }
        return col
    }

    // ---------- Configurar ----------

    private fun telaConfigurar(): View {
        codigo = (100000 + SecureRandom().nextInt(900000)).toString()
        val col = coluna()
        val relogio = ui.texto("", 28f, Cor.TEXTO, titulo = true)
        col.addView(topo(relogio, comVoltar = aj.algoPronto))
        col.addView(ui.texto("Configurar pelo celular", 34f, Cor.TEXTO, titulo = true), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(14) })

        val corpo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        col.addView(corpo, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = ui.dp(16); bottomMargin = ui.dp(14) })

        val ip = Servidor.ipLocal()
        val endereco = ip?.let { "http://$it:${Servidor.PORTA}" }
        val qrView = ImageView(this).apply {
            background = ui.fundo(Color.WHITE, 14f)
            setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10))
            contentDescription = "Código QR da página de configuração"
            if (endereco != null) setImageBitmap(gerarQr("$endereco/?c=$codigo", ui.dp(210)))
        }
        corpo.addView(qrView, LinearLayout.LayoutParams(ui.dp(230), ui.dp(230)))

        val status = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val versao = ui.texto("", 13f, Cor.DICA)
        val atualizarApp = botaoSecundario("Procurar atualização do app") { procurarAtualizacao() }
        val passos = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ui.texto("1. Conecte o celular no mesmo Wi-Fi da TV.", 15f, Cor.TEXTO))
            addView(ui.texto("2. Aponte a câmera do celular para o código ao lado, ou abra:", 15f, Cor.TEXTO), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            addView(ui.texto(endereco ?: "A TV não está conectada ao Wi-Fi.", 19f, Cor.DESTAQUE, negrito = true), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(4) })
            addView(ui.linha(ui.texto("3. Código para salvar:", 15f, Cor.TEXTO), ui.texto(codigo.chunked(3).joinToString(" "), 28f, Cor.TEXTO, titulo = true), espaco = 12), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6) })
            addView(status, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(10) })
        }
        atualizarApp.layoutParams = LinearLayout.LayoutParams(-2, ui.dp(36))
        atualizarApp.textSize = 14f
        corpo.addView(passos, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(36) })

        // v5: a versão e o botão de atualizar no rodapé (a coluna de cima ganhou a ponte e o vigia)
        col.addView(rodape("Voltar" to "Início", direita = ui.linha(versao, atualizarApp, espaco = 14)))

        atualizar = {
            relogio.text = hora()
            status.removeAllViews()
            val linhas = listOf(
                aj.portaoPronto to (if (aj.portaoPronto) "Portão: ${Direto.texto(portao.temDireto())}" else "Portão: falta configurar a Tuya"),
                aj.cameraPronta to (if (aj.cameraPronta) "Câmera: ${aj.camIp}" else "Câmera: falta o login e a senha"),
                aj.carroPronto to (if (aj.carroPronto) "Carro: entrou como ${aj.fbEmail.ifBlank { "o seu login" }}" else "Carro: falta entrar no Firebase"),
            )
            for ((ok, t) in linhas) {
                status.addView(ui.texto((if (ok) "✓  " else "•  ") + t, 15f, if (ok) Cor.VERDE_TXT else Cor.SUAVE), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(4) })
            }
            // v5: a ponte da câmera para o carro (vinda do Casa na TV)
            val ts = Rede.tailscaleIp(this)
            status.addView(
                ui.texto(
                    "Ponte do carro: " + (if (Estado.ligada) "ligada na porta ${Ponte.DEFAULT_PORT}" else "desligada") +
                        " · Tailscale " + (ts ?: "desconectado") +
                        (if (Estado.conexoes > 0) " · ${Estado.conexoes} conexão(ões) agora" else "") +
                        (if (Estado.ultima.isNotBlank()) " · última: ${Estado.ultima}" else ""),
                    13f, if (Estado.ligada && ts != null) Cor.VERDE_TXT else Cor.LARANJA_TXT,
                ),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(12) },
            )
            // v17: o carro no portão, pelo mesmo Tailscale
            val doCarro = Estado.portaoDoCarro == "esperando" && ts != null && portao.temDireto()
            status.addView(
                ui.texto(
                    "Portão pelo carro: " + when {
                        !aj.portaoPronto -> "falta configurar a Tuya"
                        Estado.portaoDoCarro == "erro" -> "a porta ${PortaoFio.PORTA} está ocupada"
                        !portao.temDireto() -> "esperando a ligação direta com o portão"
                        ts == null -> "esperando o Tailscale"
                        Estado.carrosNoPortao > 0 -> "o carro está ligado agora"
                        else -> "pronto" + (if (Estado.ultimoCarroNoPortao.isNotBlank()) " · o carro se ligou por último ${Estado.ultimoCarroNoPortao}" else " · o carro ainda não se ligou")
                    },
                    13f, if (doCarro) Cor.VERDE_TXT else Cor.LARANJA_TXT,
                ),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(4) },
            )
            // v6: o vigia da câmera e o site
            status.addView(
                ui.texto(linhaDoSite(), 13f, if (Visao.vendo) Cor.VERDE_TXT else Cor.LARANJA_TXT),
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(4) },
            )
            // v4: o resultado do vigia da madrugada (as duas primeiras linhas)
            for ((i, t) in Diario.resumo(aj).take(2).withIndex()) {
                status.addView(ui.texto(t, 13f, if (i == 0) Cor.AZUL_TXT else Cor.TECLA), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(if (i == 0) 8 else 2) })
            }
            versao.text = "Casa na TV v${versaoInstalada()}"
        }
        col.post { atualizarApp.requestFocus() }
        return col
    }

    /** v6: uma linha sobre o vigia da câmera, o Claude e o site. */
    private fun linhaDoSite(): String {
        val partes = ArrayList<String>()
        partes += "Site das câmeras: " + when {
            !aj.olhoLigado -> "vigia desligado"
            Visao.vendo -> "vigiando" + (if (Visao.quadrosPorSegundo > 0f) " (${String.format(ptBR, "%.1f", Visao.quadrosPorSegundo)} imagens/s, ${Visao.motor})" else "") +
                // v18: o vídeo atrasado aparece aqui também
                (if (Visao.atrasoMs >= 2_000L) ", vídeo ${Visao.atrasoMs / 1000} s atrasado" else "")
            else -> Visao.estado
        }
        if (Visao.ultimoEvento.isNotBlank()) partes += "último: ${Visao.ultimoEvento}"
        partes += when {
            aj.claudeChave.isBlank() -> "falta a chave do Claude"
            Visao.claude.isNotBlank() -> "Claude: ${Visao.claude}"
            else -> "Claude ok"
        }
        if (Visao.nuvem.isNotBlank()) partes += "Firebase: ${Visao.nuvem}"
        return partes.joinToString(" · ")
    }

    private fun gerarQr(texto: String, tam: Int): Bitmap {
        val m = QRCodeWriter().encode(texto, BarcodeFormat.QR_CODE, tam, tam, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(tam * tam)
        for (y in 0 until tam) for (x in 0 until tam) px[y * tam + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
        return Bitmap.createBitmap(px, tam, tam, Bitmap.Config.ARGB_8888)
    }

    private fun versaoInstalada(): Int = try {
        packageManager.getPackageInfo(packageName, 0).versionName?.toIntOrNull() ?: 0
    } catch (e: Exception) {
        0
    }

    private fun procurarAtualizacao() {
        mostrarAviso("Procurando atualização…")
        emFundo {
            try {
                val pub = Atualizador.versaoPublicada()
                val minha = versaoInstalada()
                when {
                    pub == null -> main.post { mostrarAviso("Não consegui ver a versão publicada agora.") }
                    pub <= minha -> main.post { mostrarAviso("O app já está na versão mais nova (v$minha).") }
                    else -> {
                        main.post { mostrarAviso("Baixando a v$pub…") }
                        val apk = Atualizador.baixar(this)
                        main.post {
                            try {
                                Atualizador.instalar(this, apk)
                            } catch (e: Exception) {
                                mostrarAviso("Não consegui abrir o instalador: ${e.message}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                main.post { mostrarAviso("Não consegui atualizar: ${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    // ---------- a página de configuração (servida pela TV) ----------

    private fun iniciarServidor() {
        if (servidor != null) return
        val s = Servidor(Servidor.PORTA) { metodo, caminho, corpo -> tratarPedido(metodo, caminho, corpo) }
        try {
            s.iniciar()
            servidor = s
        } catch (e: Exception) {
            mostrarAviso("Não consegui abrir a página de configuração: ${e.message}")
        }
    }

    /** Roda na thread do servidor. */
    private fun tratarPedido(metodo: String, caminho: String, corpo: String): Pair<Int, String> {
        if (metodo == "GET" && (caminho == "/" || caminho.startsWith("/?"))) {
            return 200 to Pagina.formulario(aj, Pagina.codigoDoEndereco(caminho))
        }
        if (metodo == "POST" && caminho.startsWith("/salvar")) {
            val f = Pagina.campos(corpo)
            if (f["codigo"]?.filter { it.isDigit() } != codigo) {
                return 403 to Pagina.mensagem("Código errado", "Confira o código de 6 números que aparece na TV e mande de novo.")
            }
            val r = aplicar(f)
            main.post {
                if (tela == Tela.CONFIGURAR) atualizar?.invoke()
                mostrarAviso("Configuração recebida do celular.")
            }
            return 200 to Pagina.resultado(r, aj.linkDoSite())
        }
        return 404 to Pagina.mensagem("Não encontrado", "Abra o endereço que aparece na TV.")
    }

    /** Guarda o que veio do celular e testa cada parte. Roda na thread do servidor. */
    private fun aplicar(f: Map<String, String>): List<Pair<Boolean, String>> {
        val t = Pagina.textoDoCarro(f["texto"].orEmpty())
        fun v(campo: String, chave: String? = null): String =
            f[campo]?.trim().orEmpty().ifBlank { chave?.let { t[it] }.orEmpty() }
        val out = mutableListOf<Pair<Boolean, String>>()

        // portão
        var mudouTuya = false
        val reg = (t["tuya_regiao"] ?: f["tuya_regiao"])?.takeIf { it.isNotBlank() }?.let { Ajustes.regiao(it) }
        if (reg != null && reg != aj.tuyaUrl) { aj.tuyaUrl = reg; mudouTuya = true }
        v("tuya_id", "tuya_client_id").takeIf { it.isNotBlank() }?.let { aj.tuyaId = it; mudouTuya = true }
        v("tuya_secret", "tuya_secret").takeIf { it.isNotBlank() }?.let { aj.tuyaSecret = it; mudouTuya = true }
        v("portao_id", "portao_id").takeIf { it.isNotBlank() }?.let { aj.portaoId = it; mudouTuya = true }
        t["portao_codigo"]?.let { aj.portaoCodigo = it; mudouTuya = true }
        t["portao_modo"]?.let { aj.portaoModo = it }
        t["portao_sensor"]?.let { aj.portaoSensor = it }
        if (mudouTuya) {
            portao.recomecar()
            Direto.recomecar()
            Direto.ligar(this)
        }
        if (aj.portaoPronto) {
            try {
                portao.testar()
                val i = portao.ler()
                gate = i
                val onde = when (i.pos) {
                    Portao.Pos.FECHADO -> "fechado agora"
                    Portao.Pos.ABERTO -> "aberto agora"
                    Portao.Pos.ANDANDO -> "em movimento"
                    Portao.Pos.DESCONHECIDO -> i.erro ?: "sem leitura do sensor"
                }
                out += (i.erro == null) to "Portão: conectado à Tuya ($onde)."
            } catch (e: Exception) {
                out += false to "Portão: ${Portao.motivo(e)}"
            }
        } else {
            out += false to "Portão: faltam o Access ID, o Access Secret ou o ID do portão."
        }

        // câmera
        f["cam_ip"]?.trim()?.takeIf { Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(it) }?.let { aj.camIp = it }
        f["cam_login"]?.trim()?.takeIf { it.isNotBlank() }?.let { aj.camLogin = it }
        f["cam_senha"]?.takeIf { it.isNotBlank() }?.let { aj.camSenha = it }
        f["cam_qualidade"]?.takeIf { it == "alta" || it == "leve" }?.let { aj.camQualidade = it }
        if (aj.cameraPronta) {
            out += try {
                Socket().use { it.connect(InetSocketAddress(aj.camIp, 554), 3000) }
                true to "Câmera: respondeu no IP ${aj.camIp}."
            } catch (e: Exception) {
                false to "Câmera: não respondeu no IP ${aj.camIp} (está ligada e no Wi-Fi de casa?)."
            }
        } else {
            out += false to "Câmera: faltam o login e a senha da câmera."
        }

        // carro
        v("fb_url", "firebase_url").takeIf { it.isNotBlank() }?.let {
            if (Firebase.urlOk(it)) aj.fbUrl = Firebase.normalizeUrl(it)
            else out += false to "Carro: o endereço do banco não parece do Firebase (…firebaseio.com)."
        }
        v("fb_chave", "firebase_chave").takeIf { it.isNotBlank() }?.let { aj.fbKey = it }
        val email = v("fb_email", "firebase_email").ifBlank { aj.fbEmail }
        val senha = f["fb_senha"].orEmpty()
        if (senha.isNotBlank()) {
            try {
                carro.entrar(email, senha)
                out += true to "Carro: entrou no Firebase como $email."
            } catch (e: Exception) {
                out += false to "Carro: ${e.message ?: "não consegui entrar"}"
            }
        }
        if (aj.carroPronto) {
            try {
                val e = carro.ler()
                main.post { if (e != null) estado = e }
                out += true to (if (e == null) "Carro: conectado, mas o carro ainda não mandou nada." else "Carro: último estado ${tempoDesde(e.em)}, bateria ${e.bateria ?: "?"}%.")
            } catch (x: Exception) {
                out += false to "Carro: ${x.message ?: x.javaClass.simpleName}"
            }
        } else if (senha.isBlank()) {
            out += false to "Carro: preencha o endereço do banco, a chave, o e-mail e a senha para entrar."
        }

        // v6: as câmeras no site (o vigia, o Claude e os avisos)
        f["claude_chave"]?.trim()?.takeIf { it.isNotBlank() }?.let { aj.claudeChave = it }
        if (f["olho_campo"] == "1") aj.olhoLigado = f["olho"] == "1"
        if (aj.claudeChave.isNotBlank()) {
            out += try {
                Claude.testar(aj.claudeChave)
                Visao.claude = ""
                true to "Claude: a chave funcionou."
            } catch (e: Exception) {
                false to "Claude: " + ((e as? Claude.Erro)?.motivo ?: e.message ?: "não respondeu")
            }
        } else {
            out += false to "Claude: falta a chave da API (os movimentos ficam sem análise)."
        }
        out += aj.olhoPronto to when {
            aj.olhoPronto -> "Vigia da câmera: ligado. Os movimentos vão para o site."
            !aj.olhoLigado -> "Vigia da câmera: desligado."
            else -> "Vigia da câmera: falta a câmera ou entrar no Firebase."
        }
        Vigia.ligar(this)
        return out
    }

    companion object {
        private val TECLAS_NOSSAS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MENU,
        )

        /** v14: a tela da câmera sem ninguém mexer no controle fecha depois disto (o vigia volta a olhar a garagem). */
        private const val CAMERA_ABERTA_MS = 15 * 60_000L
    }
}
