package com.wesley.casatv

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * v124: a tela do Casa na TV. Liga a ponte (se ainda não estiver ligada) e mostra o que importa: se ela está ligada, o
 * endereço do Fire Stick no Tailscale (o que vai no app do carro, em Configurações > Câmera da garagem), se a câmera
 * responde e quem usou a ponte por último. O IP da câmera pode ser trocado aqui.
 */
class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var tvStatus: TextView
    private lateinit var tvEndereco: TextView
    private lateinit var tvCamera: TextView
    private lateinit var tvConexoes: TextView
    private lateinit var tvResultado: TextView
    private lateinit var tvEventos: TextView
    private lateinit var etCamera: EditText

    /** O último teste da câmera (null = ainda não testou). */
    @Volatile private var cameraOk: Boolean? = null
    @Volatile private var cameraWhy = ""
    private var lastTest = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        tvEndereco = findViewById(R.id.tvEndereco)
        tvCamera = findViewById(R.id.tvCamera)
        tvConexoes = findViewById(R.id.tvConexoes)
        tvResultado = findViewById(R.id.tvResultado)
        tvEventos = findViewById(R.id.tvEventos)
        etCamera = findViewById(R.id.etCamera)
        etCamera.setText(Ajustes(this).camera)
        findViewById<Button>(R.id.btnSalvar).setOnClickListener { salvar() }
        val testar = findViewById<Button>(R.id.btnTestar)
        testar.setOnClickListener { testarCamera(true) }
        // v125: liga o Tailscale na hora (ele também liga sozinho quando o Fire Stick liga e quando cai)
        findViewById<Button>(R.id.btnTailscale).setOnClickListener {
            tvResultado.text = if (Tailscale.conectar(this, "botão da tela")) {
                "Pedi para o Tailscale conectar. Em alguns segundos o endereço aparece acima."
            } else {
                "O Tailscale não está instalado neste aparelho."
            }
        }
        testar.requestFocus()
        PonteService.start(this)
    }

    override fun onResume() {
        super.onResume()
        main.post(atualizar)
    }

    override fun onPause() {
        main.removeCallbacks(atualizar)
        super.onPause()
    }

    private val atualizar = object : Runnable {
        override fun run() {
            mostrar()
            if (System.currentTimeMillis() - lastTest > TESTE_MS) testarCamera(false)
            main.postDelayed(this, 1_000L)
        }
    }

    private fun mostrar() {
        if (Estado.ligada) {
            tvStatus.text = "Ponte ligada (porta ${Ponte.DEFAULT_PORT})"
            tvStatus.setTextColor(getColor(R.color.verde))
        } else {
            tvStatus.text = "Ponte desligada"
            tvStatus.setTextColor(getColor(R.color.ambar))
        }
        val ip = Rede.tailscaleIp(this)
        tvEndereco.text = if (ip != null) {
            "No app do carro, em Configurações > Câmera da garagem > Ponte no Fire Stick, coloque: $ip"
        } else {
            "O Tailscale não está conectado neste Fire Stick: ele é ligado sozinho em até 1 minuto (ou toque em Ligar o Tailscale)."
        }
        val (host, port) = Ajustes(this).alvo
        tvCamera.text = "Câmera: $host:$port · " + when (cameraOk) {
            true -> "respondendo"
            false -> "sem resposta ($cameraWhy)"
            null -> "testando…"
        }
        val n = Estado.conexoes
        tvConexoes.text = (if (n == 1) "1 conexão agora" else "$n conexões agora") +
            (if (Estado.ultima.isNotEmpty()) " · última: ${Estado.ultima}" else " · ninguém usou ainda")
        tvEventos.text = Estado.eventos().take(12).joinToString("\n").ifEmpty { "(nada ainda)" }
    }

    private fun salvar() {
        val texto = etCamera.text.toString()
        val alvo = Ponte.parseTarget(texto)
        if (alvo == null) {
            tvResultado.text = "Endereço inválido: use o IP da câmera, como 192.168.1.2 (ou 192.168.1.2:554)."
            return
        }
        Ajustes(this).camera = "${alvo.first}:${alvo.second}"
        etCamera.setText(Ajustes(this).camera)
        tvResultado.text = "Salvo. A próxima conexão já vai para ${alvo.first}:${alvo.second}."
        Estado.evento("câmera trocada para ${alvo.first}:${alvo.second}")
        testarCamera(true)
    }

    private fun testarCamera(mostrarResultado: Boolean) {
        lastTest = System.currentTimeMillis()
        val (host, port) = Ajustes(this).alvo
        if (mostrarResultado) tvResultado.text = "Testando a câmera em $host:$port…"
        thread(name = "casatv-teste", isDaemon = true) {
            val why = Rede.testar(host, port)
            cameraOk = why == null
            cameraWhy = why.orEmpty()
            if (mostrarResultado) {
                main.post {
                    tvResultado.text = if (why == null) "A câmera respondeu em $host:$port." else "A câmera não respondeu em $host:$port ($why)."
                }
            }
        }
    }

    companion object {
        private const val TESTE_MS = 15_000L
    }
}
