package com.wesley.casanatv

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * v18: o vídeo do vigia em dia com a câmera, com o ExoPlayer de verdade num Android (emulador) e uma câmera de mentira que
 * manda as imagens 10% mais depressa do que as marcas de tempo dizem. A posição da barra na imagem diz de que instante ela é:
 * é a medida do atraso de verdade, que não depende do que o player conta.
 *
 * 1) sem acertar o ritmo, o atraso cresce (é o defeito de 27/12/2026, em pequeno) e a medida do player bate com a da barra;
 * 2) acertando o ritmo como o vigia faz a cada passo, o atraso some sem reabrir o vídeo (nada é jogado fora);
 * 3) com a câmera no ritmo certo, continua em dia.
 */
@RunWith(AndroidJUnit4::class)
class VideoEmDiaTest {
    private val linha = HandlerThread("teste-olho").apply { start() }
    private val h = Handler(linha.looper)

    private fun <T> naLinha(f: () -> T): T {
        val r = AtomicReference<Result<T>>()
        val pronto = CountDownLatch(1)
        h.post {
            r.set(runCatching(f))
            pronto.countDown()
        }
        check(pronto.await(30, TimeUnit.SECONDS)) { "a thread do vigia não respondeu" }
        return r.get().getOrThrow()
    }

    private fun ate(ms: Long, f: () -> Boolean): Boolean {
        val fim = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < fim) {
            if (f()) return true
            Thread.sleep(100)
        }
        return f()
    }

    private fun anotar(t: String) {
        Log.i("VideoEmDia", t)
        println(t)
    }

    @Test
    fun oVideoAtrasadoVoltaAFicarEmDiaSemReabrir() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val filme = inst.context.assets.open("barra.h264").use { it.readBytes() }
        val camera = CameraDeMentira(filme, 15, pressa = 1.10).also { it.ligar() }
        val q = naLinha { Quadros(inst.targetContext, h, "exo").also { it.iniciar("rtsp://127.0.0.1:${camera.porta}/camera") } }
        try {
            assertTrue("a imagem da câmera de mentira não chegou (${q.erro})", ate(60_000) { q.quadros > 5 })
            val l = 256
            val a = 144
            val buf = ByteBuffer.allocateDirect(l * a * 4).order(ByteOrder.nativeOrder())

            /** O atraso de verdade, em segundos: o instante da última imagem que saiu da câmera menos o da imagem que o player mostra. */
            fun atrasoPelaBarra(): Double? = naLinha {
                if (!q.ler(l, a, buf)) return@naLinha null
                val mandado = camera.instanteMandado()
                var soma = 0L
                var n = 0
                val linhaDoMeio = (a / 2) * l * 4
                for (x in 0 until l) if ((buf.get(linhaDoMeio + x * 4).toInt() and 0xFF) > 128) {
                    soma += x
                    n++
                }
                if (n < 4) return@naLinha null
                val centro = (soma.toDouble() / n + 0.5) * 640.0 / l
                val mostrado = (centro - 20.0) / 600.0 * camera.volta
                ((mandado - mostrado) % camera.volta + camera.volta) % camera.volta
            }
            fun medir(): Double {
                val v = (1..5).mapNotNull { Thread.sleep(120); atrasoPelaBarra() }.sorted()
                check(v.isNotEmpty()) { "não achei a barra na imagem" }
                return v[v.size / 2]
            }

            // 1) sem acertar o ritmo: o atraso cresce
            Thread.sleep(8_000)
            val antes = medir()
            Thread.sleep(50_000)
            val depois = medir()
            val doPlayer = naLinha { q.atrasoMs() }!! / 1000.0
            anotar("sem acertar: ${"%.1f".format(antes)} s -> ${"%.1f".format(depois)} s em 50 s (o player diz ${"%.1f".format(doPlayer)} s)")
            assertTrue("sem acertar o ritmo o atraso devia crescer uns 5 s: foi de $antes para $depois", depois - antes > 3.0)
            assertTrue("a medida do player ($doPlayer s) não bate com a da barra ($depois s)", Math.abs(doPlayer - depois) < 1.5)
            val quadrosAntes = q.quadros

            // 2) acertando o ritmo a cada 300 ms, como o vigia: volta a ficar em dia, sem reabrir
            val serie = ArrayList<Double>()
            val comeco = System.currentTimeMillis()
            var proximaMedida = comeco + 1_000
            while (System.currentTimeMillis() - comeco < 45_000) {
                naLinha { q.acertarRitmo() }
                if (System.currentTimeMillis() >= proximaMedida) {
                    atrasoPelaBarra()?.let { serie += it }
                    proximaMedida += 1_000
                }
                Thread.sleep(300)
            }
            anotar("acertando: " + serie.joinToString(" ") { "%.1f".format(it) })
            assertTrue("poucas medidas: ${serie.size}", serie.size > 30)
            val fim = serie.drop(20)
            assertTrue("depois de 20 s ainda havia atraso de ${fim.maxOrNull()} s: $serie", fim.all { it < 2.5 })
            assertTrue("o vídeo não pode ter sido reaberto nem ter parado (${q.erro})", q.erro == null && q.quadros - quadrosAntes > 45 * 8)

            // 3) a câmera no ritmo certo: continua em dia e a imagem continua chegando
            camera.pressa = 1.0
            val quadrosNoRitmo = q.quadros
            val certo = ArrayList<Double>()
            val comeco3 = System.currentTimeMillis()
            while (System.currentTimeMillis() - comeco3 < 20_000) {
                naLinha { q.acertarRitmo() }
                atrasoPelaBarra()?.let { certo += it }
                Thread.sleep(300)
            }
            anotar("no ritmo certo: de ${"%.1f".format(certo.minOrNull())} a ${"%.1f".format(certo.maxOrNull())} s, ${q.quadros - quadrosNoRitmo} imagens em 20 s")
            assertTrue("com a câmera no ritmo certo o atraso foi a ${certo.maxOrNull()} s", certo.all { it < 2.5 })
            assertTrue("a imagem parou de chegar", q.quadros - quadrosNoRitmo > 20 * 8)
        } finally {
            try { naLinha { q.parar() } } catch (e: Exception) { }
            camera.desligar()
            linha.quitSafely()
        }
    }
}
