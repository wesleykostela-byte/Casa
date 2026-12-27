package com.wesley.casanatv

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Future

/**
 * v6: o vigia da câmera. Fica com a imagem leve da câmera aberta (sem tela), olha 3 vezes por segundo se algo se mexeu e,
 * quando se mexe, tira fotos (uma no começo e outras enquanto dura) e entrega o movimento para [Cameras] (o Claude, o
 * banco e os avisos). Solta a câmera enquanto a tela da câmera está aberta na TV, e volta sozinho depois.
 *
 * Se a câmera não manda imagem, tenta de novo cada vez mais espaçado (10 s, 20 s, 40 s... até 5 min) e, a cada duas
 * falhas seguidas, troca o motor (VLC ou ExoPlayer).
 */
class Olho(private val app: Context, private val cameras: Cameras) {
    private val aj = Ajustes(app)
    private var linha: HandlerThread? = null
    @Volatile var ligado = false
        private set

    // só usados na thread do vigia
    private var q: Quadros? = null
    private var detector = Movimento()
    /** A imagem do detector: 256 de largura; a altura segue a proporção da câmera (v9). */
    private var pa = detector.altura * 2
    private var pequeno: ByteBuffer = ByteBuffer.allocateDirect(PL * pa * 4).order(ByteOrder.nativeOrder())
    private var bytesPequeno = ByteArray(PL * pa * 4)
    private var cinza = ByteArray((PL / 2) * (pa / 2))
    private var grande: ByteBuffer? = null
    private var abertoEm = 0L
    private var proximaTentativa = 0L
    private var falhas = 0
    private var vistos = 0L
    private var ultimoAgora = 0L
    private var marcaQps = 0L
    private var quadrosQps = 0L

    // o movimento em andamento
    private class Candidata(val t: Long, val nota: Int, val jpeg: Future<Cameras.Jpegs>)
    private val candidatas = ArrayList<Candidata>()
    private var inicio = 0L
    private var ultimoMov = 0L
    private var ultimaCandidata = 0L
    private var esperaAte = 0L
    private val reaberturas = ArrayList<Long>()

    fun ligar() {
        if (ligado) return
        ligado = true
        val t = HandlerThread("olho").also { it.start() }
        linha = t
        val h = Handler(t.looper)
        Visao.estado = "ligando"
        h.post(Passo(h))
    }

    fun desligar() {
        if (!ligado) return
        ligado = false
        val t = linha ?: return
        linha = null
        Handler(t.looper).post {
            fechar("desligado")
            Visao.estado = "desligado"
            t.quitSafely()
        }
    }

    private inner class Passo(private val h: Handler) : Runnable {
        override fun run() {
            if (!ligado) return
            try {
                passo(h)
            } catch (e: Throwable) {
                falhar("erro no vigia: " + (e.message ?: e.javaClass.simpleName).take(100))
            }
            h.postDelayed(this, PASSO_MS)
        }
    }

    private fun passo(h: Handler) {
        val agora = System.currentTimeMillis()
        if (Visao.telaDaCamera) {
            if (q != null) fechar("pausado")
            Visao.estado = "pausado: a câmera está aberta na TV"
            proximaTentativa = agora + 3_000L
            return
        }
        val qq = q
        if (qq == null) {
            if (agora >= proximaTentativa) abrir(h, agora)
            return
        }
        qq.erro?.let {
            falhar(it)
            return
        }
        if (qq.quadros == 0L) {
            if (agora - abertoEm > 25_000L) falhar("a câmera não mandou imagem em 25 s")
            return
        }
        if (agora - qq.ultimoQuadro > 20_000L) {
            falhar("a imagem da câmera parou")
            return
        }
        // v18: o vídeo em dia com a câmera: acelera para gastar a sobra (não perde imagem); reabrir é o último recurso
        val atraso = qq.acertarRitmo()
        Visao.atrasoMs = atraso ?: -1L
        if (atraso != null && Ritmo.reabrir(atraso, emMovimento = inicio != 0L)) {
            reabrirPorAtraso(agora, atraso)
            return
        }
        // o VLC não diz o atraso: de 6 em 6 horas, com a garagem parada há 5 min e ninguém olhando o site, começa o vídeo de novo
        // (uns 3 s sem imagem; o VLC acerta o relógio pelo da câmera, isto é só uma garantia)
        if (atraso == null && agora - abertoEm > ROTINA_MS && inicio == 0L && agora - ultimoMov > 5 * 60_000L && !cameras.agoraPedido()) {
            fechar("reabrindo o vídeo (rotina)")
            proximaTentativa = agora + 1_000L
            return
        }
        if (qq.quadros == vistos) return
        vistos = qq.quadros
        if (!Visao.vendo) {
            Visao.vendo = true
            Visao.estado = "vigiando"
            falhas = 0
            marcaQps = agora
            quadrosQps = qq.quadros
        }
        if (agora - marcaQps >= 10_000L) {
            Visao.quadrosPorSegundo = (qq.quadros - quadrosQps) * 1000f / (agora - marcaQps)
            marcaQps = agora
            quadrosQps = qq.quadros
        }

        // o detector olha a imagem pequena
        qq.conferirProporcao()
        prepararDetector(qq.proporcao)
        if (!qq.ler(PL, pa, pequeno)) return
        pequeno.get(bytesPequeno)
        pequeno.position(0)
        Movimento.cinzaMetade(bytesPequeno, PL, pa, cinza)
        val r = detector.analisar(cinza, emEvento = inicio != 0L)
        movimento(qq, agora, r)

        // uma pergunta do site quer a foto de agora; e o site aberto quer a foto de agora a cada 5 s
        if (cameras.querFoto) foto(qq)?.let { cameras.receberFoto(it) }
        if (cameras.agoraPedido() && agora - ultimoAgora >= AGORA_MS && !cameras.agoraOcupado) {
            ultimoAgora = agora
            foto(qq)?.let { cameras.mandarAgora(it) }
        }
    }

    /**
     * v9: a câmera da garagem tem duas lentes e manda as duas imagens numa só, uma em cima da outra: a imagem do detector
     * fica na proporção dela, para cada lente ter o mesmo detalhe de uma câmera comum.
     */
    private fun prepararDetector(proporcao: Float) {
        val altura = Movimento.alturaPara(proporcao)
        if (altura == detector.altura) return
        detector = Movimento(altura = altura)
        pa = altura * 2
        pequeno = ByteBuffer.allocateDirect(PL * pa * 4).order(ByteOrder.nativeOrder())
        bytesPequeno = ByteArray(PL * pa * 4)
        cinza = ByteArray((PL / 2) * (pa / 2))
        inicio = 0L
        candidatas.clear()
    }

    private fun movimento(qq: Quadros, agora: Long, r: Movimento.Resultado) {
        if (r.movimento) {
            ultimoMov = agora
            Visao.ultimoMovimento = agora
        }
        if (inicio == 0L) {
            if (r.movimento && agora >= esperaAte) {
                inicio = agora
                ultimaCandidata = 0L
                candidatas.clear()
                candidata(qq, agora, r.nota)
            }
            return
        }
        // v9: dura enquanto algo se mexe de uma imagem para a outra (a lente virada para outro lado não conta)
        if (r.agora >= 1) ultimoMov = agora
        val intervalo = if (agora - inicio <= JANELA_FOTOS_MS) INTERVALO_FOTOS_MS else INTERVALO_DEPOIS_MS
        if (agora - ultimaCandidata >= intervalo && candidatas.size < MAX_CANDIDATAS) candidata(qq, agora, r.nota)
        if (agora - ultimoMov > FIM_MS) {
            terminar(agora)
        } else if (agora - inicio > (if (cameras.madrugada) DURACAO_MADRUGADA_MS else DURACAO_MAX_MS)) {
            terminar(agora)
            // v15: de madrugada, o que continua se mexendo já começa outro movimento, sem os segundos de folga
            if (cameras.madrugada) esperaAte = agora
        }
    }

    private fun candidata(qq: Quadros, agora: Long, nota: Int) {
        ultimaCandidata = agora
        val b = foto(qq) ?: return
        try {
            candidatas += Candidata(agora, nota, cameras.comprimir(b))
        } catch (e: Exception) {
            b.recycle()
        }
    }

    private fun terminar(agora: Long) {
        if (inicio != 0L && candidatas.isNotEmpty()) {
            val notas = candidatas.map { it.t to it.nota }
            // v15: num movimento longo, as fotos cobrem do começo ao fim
            val escolha = if (candidatas.last().t - candidatas.first().t > JANELA_FOTOS_MS) Movimento.escolherLongo(notas) else Movimento.escolherEspalhadas(notas)
            for (i in candidatas.indices) if (i !in escolha) candidatas[i].jpeg.cancel(false)
            val fotos = escolha.map { candidatas[it] }
            val melhor = fotos.indices.maxByOrNull { fotos[it].nota } ?: 0
            // a duração vai até o último movimento (sem os segundos de espera do fim)
            cameras.novoEvento(Cameras.Bruto(inicio, ultimoMov.coerceIn(inicio, agora), fotos.map { it.jpeg }, fotos.map { it.t }, melhor))
        }
        inicio = 0L
        candidatas.clear()
        detector.assentar()
        esperaAte = agora + ESPERA_MS
    }

    /** A imagem inteira com 640 de largura (a altura segue a proporção da câmera: 720 na de duas lentes). */
    private fun foto(qq: Quadros): Bitmap? {
        val l = FOTO_L
        val a = qq.alturaPara(l)
        val precisa = l * a * 4
        val buf = grande?.takeIf { it.capacity() >= precisa } ?: ByteBuffer.allocateDirect(precisa).order(ByteOrder.nativeOrder()).also { grande = it }
        if (!qq.ler(l, a, buf)) return null
        buf.position(0)
        val b = Bitmap.createBitmap(l, a, Bitmap.Config.ARGB_8888)
        b.copyPixelsFromBuffer(buf)
        buf.position(0)
        return b
    }

    private fun abrir(h: Handler, agora: Long) {
        val url = aj.camUrlVigia()
        if (url == null) {
            Visao.estado = "falta configurar a câmera"
            proximaTentativa = agora + 60_000L
            return
        }
        val motor = aj.olhoMotor
        Visao.motor = if (motor == "exo") "ExoPlayer" else "VLC"
        val qq = Quadros(app, h, motor)
        try {
            qq.iniciar(url)
        } catch (e: Throwable) {
            try {
                qq.parar()
            } catch (x: Throwable) { }
            q = null
            falhar("não consegui abrir a câmera: " + (e.message ?: e.javaClass.simpleName).take(100))
            return
        }
        q = qq
        abertoEm = agora
        vistos = 0L
        detector.zerar()
        Visao.estado = "conectando à câmera (${Visao.motor})"
    }

    private fun fechar(motivo: String) {
        if (inicio != 0L) terminar(System.currentTimeMillis())
        val qq = q
        q = null
        try {
            qq?.parar()
        } catch (e: Throwable) { }
        Visao.vendo = false
        Visao.quadrosPorSegundo = 0f
        Visao.atrasoMs = -1L
        if (motivo.isNotBlank()) Visao.estado = motivo
    }

    /** v18: o vídeo ficou para trás: começa de novo. Se nem assim fica em dia (3 vezes em 10 min), conta como falha. */
    private fun reabrirPorAtraso(agora: Long, atraso: Long) {
        reaberturas.removeAll { agora - it > 10 * 60_000L }
        reaberturas += agora
        if (reaberturas.size >= 3) {
            reaberturas.clear()
            falhar("o vídeo fica atrasado mesmo reaberto (${atraso / 1000} s)")
            return
        }
        fechar("reabrindo o vídeo: estava ${atraso / 1000} s atrasado")
        proximaTentativa = agora + 1_000L
    }

    private fun falhar(motivo: String) {
        fechar("")
        falhas++
        val espera = (10_000L shl (falhas - 1).coerceAtMost(5)).coerceAtMost(300_000L)
        proximaTentativa = System.currentTimeMillis() + espera
        // a cada duas falhas seguidas, tenta o outro motor
        if (falhas % 2 == 0) aj.olhoMotor = if (aj.olhoMotor == "exo") "vlc" else "exo"
        val quando = SimpleDateFormat("HH:mm:ss", Locale("pt", "BR")).format(Date(proximaTentativa))
        Visao.estado = "sem imagem: ${MotorBase.esconder(motivo)} (tento de novo às $quando)"
    }

    companion object {
        private const val PASSO_MS = 300L
        /** A largura da imagem do detector (vira 128 em cinza). */
        private const val PL = 256
        private const val FOTO_L = 640
        private const val AGORA_MS = 5_000L
        /** v18: com o VLC, de quanto em quanto tempo o vídeo recomeça. */
        private const val ROTINA_MS = 6 * 60 * 60_000L
        /**
         * As fotos do movimento: uma a cada 0,8 s nos primeiros 12 s (a lente de baixo leva uns segundos para virar) e, v15, uma
         * a cada 2,5 s até o fim.
         */
        private const val INTERVALO_FOTOS_MS = 800L
        private const val INTERVALO_DEPOIS_MS = 2_500L
        private const val JANELA_FOTOS_MS = 12_000L
        private const val MAX_CANDIDATAS = 40
        /** O movimento termina depois de 5 s parado, ou com 1 min; um novo só começa 15 s depois. */
        private const val FIM_MS = 5_000L
        private const val DURACAO_MAX_MS = 60_000L
        /** v15: na janela da madrugada o Claude olha antes, para o aviso sair logo. */
        private const val DURACAO_MADRUGADA_MS = 35_000L
        private const val ESPERA_MS = 15_000L
    }
}
