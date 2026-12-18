package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * v111 (auditoria COD-06): a voz embutida (72 dos 109 MB de cada atualização) saiu do APK. O app usa a voz que já copiou no
 * aparelho (a pasta "voz", marcada com a versão); se não tiver (app instalado do zero, dados apagados), baixa UMA vez da
 * release fixa "voz-pt-br-3" do próprio repositório, confere o tamanho e o SHA-256 do arquivo inteiro, abre numa pasta à
 * parte e só então troca a pasta da voz. Um download que caiu continua de onde parou na próxima tentativa.
 */
object VozBaixar {
    const val URL = "https://github.com/wesleykostela-byte/Casa/releases/download/voz-pt-br-3/voz-pt-br-3.zip"
    const val SHA256 = "8aa0d20e4586cf6d87f5c41fad63946647340949099a457d6699a62d8a31ba65"
    const val BYTES = 67_327_248L

    /** Entre uma tentativa que falhou (pela rede) e a próxima. */
    private const val RETRY_MS = 2 * 60_000L

    /**
     * v117 (segunda auditoria, COD2-04): depois de um arquivo que veio inteiro e não conferiu (SHA-256), a espera cresce
     * (2 min, 30 min, 6 h) e são no máximo 3 downloads completos por dia; antes eram 67 MB de novo a cada 2 minutos.
     */
    internal val BAD_WAIT_MS = longArrayOf(2 * 60_000L, 30 * 60_000L, 6 * 60 * 60_000L)
    const val MAX_FULL_PER_DAY = 3

    @Volatile private var running = false
    @Volatile private var failedAt = -RETRY_MS
    @Volatile private var waitMs = RETRY_MS
    /** Arquivos inteiros que não conferiram seguidos, e os downloads completos do dia (relógio desde que a central ligou). */
    @Volatile private var badInARow = 0
    private val fullAt = ArrayDeque<Long>()

    /** A espera depois de [bad] arquivos seguidos que não conferiram (0 = falha de rede: a espera curta). */
    internal fun waitAfter(bad: Int): Long = if (bad <= 0) RETRY_MS else BAD_WAIT_MS[minOf(bad - 1, BAD_WAIT_MS.size - 1)]

    /** Baixado até agora (para a tela de Configurações: "baixando a voz, 12 de 67 MB"). */
    @Volatile var progress = 0L
        private set

    /** A voz já está no aparelho, na versão certa? */
    fun installed(ctx: Context, dir: File, version: String): Boolean {
        val marker = File(dir, ".versao")
        return marker.exists() && try { marker.readText() == version } catch (e: Exception) { false } &&
            File(dir, "modelo.onnx").length() > 0L
    }

    /**
     * Começa o download, se precisar e se não estiver baixando (numa linha própria). [onDone] roda nela, com true quando a voz
     * ficou pronta na pasta [dir].
     */
    fun start(ctx: Context, dir: File, version: String, onDone: (Boolean) -> Unit = {}) {
        val app = ctx.applicationContext
        if (installed(app, dir, version)) {
            onDone(true)
            return
        }
        // nos testes (Robolectric) não baixa nada da internet
        if (android.os.Build.FINGERPRINT == "robolectric") {
            onDone(false)
            return
        }
        synchronized(this) {
            if (running) return
            val now = SystemClock.elapsedRealtime()
            if (now - failedAt < waitMs) return
            while (fullAt.isNotEmpty() && now - fullAt.first() > 24 * 60 * 60_000L) fullAt.removeFirst()
            if (fullAt.size >= MAX_FULL_PER_DAY) return
            running = true
        }
        Thread({
            val ok = try {
                download(app, dir, version)
                true
            } catch (e: Throwable) {
                failedAt = SystemClock.elapsedRealtime()
                val bad = e is BadFile
                badInARow = if (bad) badInARow + 1 else 0
                waitMs = waitAfter(badInARow)
                Registro.w("voz", "não consegui baixar a voz: ${e.javaClass.simpleName}: ${e.message}; tento de novo daqui a ${waitMs / 60_000L} min")
                false
            } finally {
                running = false
            }
            try { onDone(ok) } catch (e: Throwable) { }
        }, "voz-baixar").apply { isDaemon = true }.start()
    }

    private fun download(app: Context, dir: File, version: String) {
        val part = File(app.filesDir, "voz-pt-br-3.zip.part")
        val have = if (part.exists()) part.length().coerceAtMost(BYTES) else 0L
        if (have >= BYTES && !matches(part)) part.delete()
        Registro.i("voz", if (part.exists() && part.length() > 0L) "continuando o download da voz (${part.length() / 1_000_000} de ${BYTES / 1_000_000} MB)" else "baixando a voz (${BYTES / 1_000_000} MB, uma vez só)")
        if (!part.exists() || part.length() < BYTES) fetch(part)
        if (part.length() != BYTES) throw IOException("o arquivo da voz veio com ${part.length()} bytes (esperado $BYTES)")
        synchronized(this) { fullAt.addLast(SystemClock.elapsedRealtime()) }
        if (!matches(part)) {
            part.delete()
            throw BadFile("o arquivo da voz não confere (SHA-256)")
        }
        badInARow = 0
        val tmp = File(app.filesDir, "voz-baixando")
        tmp.deleteRecursively()
        extract(part, tmp)
        if (File(tmp, "modelo.onnx").length() <= 0L || !File(tmp, "tokens.txt").exists()) throw IOException("a voz baixada está incompleta")
        File(tmp, ".versao").writeText(version)
        dir.deleteRecursively()
        if (!tmp.renameTo(dir)) throw IOException("não consegui trocar a pasta da voz")
        part.delete()
        Registro.i("voz", "voz baixada e pronta")
    }

    /** v117: o arquivo veio inteiro e não conferiu (não é falha de rede: a próxima tentativa espera mais). */
    private class BadFile(msg: String) : IOException(msg)

    /** Baixa o que falta, continuando de onde parou (Range). */
    private fun fetch(part: File) {
        val from = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(URL).header("User-Agent", "JarvisCarro/1.0").apply {
            if (from > 0L) header("Range", "bytes=$from-")
        }.build()
        Net.client(callTimeoutSeconds = 30 * 60L, readTimeoutSeconds = 60L).newCall(req).execute().use { resp ->
            val append = from > 0L && resp.code == 206
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("sem corpo")
            progress = if (append) from else 0L
            java.io.FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        progress += n
                        if (progress > BYTES) throw IOException("o arquivo da voz é maior que o esperado")
                    }
                }
            }
        }
    }

    internal fun matches(f: File, sha: String = SHA256): Boolean = try {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) } == sha
    } catch (e: Exception) {
        false
    }

    /**
     * Abre o zip em [dest]: só os arquivos dentro de "voz/" (sem o prefixo), recusando nomes que saem da pasta ("..",
     * caminho absoluto).
     */
    internal fun extract(zip: File, dest: File) {
        dest.mkdirs()
        val root = dest.canonicalFile
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val name = e.name.replace('\\', '/')
                if (e.isDirectory || !name.startsWith("voz/")) continue
                val rel = name.removePrefix("voz/")
                if (rel.isEmpty() || rel.startsWith("/") || rel.split('/').any { it == ".." }) throw IOException("nome inválido no zip: $name")
                val out = File(root, rel).canonicalFile
                if (!out.path.startsWith(root.path + File.separator)) throw IOException("nome inválido no zip: $name")
                out.parentFile?.mkdirs()
                out.outputStream().use { zin.copyTo(it) }
            }
        }
    }
}
