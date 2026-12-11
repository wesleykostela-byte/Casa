package com.wesley.carhome

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tela de diagnóstico: descobre o que este carro oferece para comandos
 * (vidros, ar, bateria...). É somente leitura: não envia comando nenhum ao carro.
 * O resultado completo vai para um arquivo de texto, para mandar ao Claude.
 */
class DiagnosticActivity : AppCompatActivity() {

    private lateinit var out: TextView
    private lateinit var scroll: ScrollView
    private lateinit var btnRun: Button
    private val report = StringBuilder()
    private val resumo = StringBuilder()

    private val saveLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(report.toString().toByteArray()) }
                Toast.makeText(this, "Arquivo salvo.", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Não consegui salvar: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostic)
        out = findViewById(R.id.diagOut)
        scroll = findViewById(R.id.diagScroll)
        btnRun = findViewById(R.id.btnDiagRun)

        btnRun.setOnClickListener { runDiagnostic() }
        findViewById<Button>(R.id.btnDiagResumo).setOnClickListener {
            if (resumo.isEmpty()) {
                Toast.makeText(this, "Rode o diagnóstico primeiro.", Toast.LENGTH_SHORT).show()
            } else if (LogShare.configured(this)) {
                // com o número em Configurações, vai direto para o seu WhatsApp
                val text = resumo.toString()
                Thread {
                    val r = try { LogShare.sendText(applicationContext, text) } catch (e: Throwable) { "Não consegui enviar: ${e.message}" }
                    runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show() }
                }.start()
            } else {
                try {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, resumo.toString())
                    startActivity(Intent.createChooser(send, "Enviar resumo"))
                } catch (e: Exception) {
                    Toast.makeText(this, "Não consegui enviar: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
        findViewById<Button>(R.id.btnDiagShare).setOnClickListener {
            if (report.isEmpty()) Toast.makeText(this, "Rode o diagnóstico primeiro.", Toast.LENGTH_SHORT).show()
            else shareReport()
        }
        findViewById<Button>(R.id.btnDiagSave).setOnClickListener {
            if (report.isEmpty()) {
                Toast.makeText(this, "Rode o diagnóstico primeiro.", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    saveLauncher.launch("diagnostico-byd.txt")
                } catch (e: Exception) {
                    Toast.makeText(this, "Sem seletor de arquivos; use o caminho mostrado na tela.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Manda o relatório como arquivo por outro app da central (ex.: WhatsApp para você mesmo). */
    private fun shareReport() {
        if (LogShare.configured(this)) {
            val file = reportFile()
            try { if (!file.exists()) file.writeText(report.toString()) } catch (e: Exception) { }
            Thread {
                val r = try { LogShare.sendFile(applicationContext, file, "Diagnóstico da BYD") } catch (e: Throwable) { "Não consegui enviar: ${e.message}" }
                runOnUiThread { Toast.makeText(this, r, Toast.LENGTH_LONG).show() }
            }.start()
            return
        }
        try {
            val file = reportFile()
            if (!file.exists()) file.writeText(report.toString())
            val uri = FileProvider.getUriForFile(this, "com.wesley.carhome.files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Enviar relatório"))
        } catch (e: Exception) {
            Toast.makeText(this, "Não consegui enviar: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun reportFile(): File = File(getExternalFilesDir(null) ?: filesDir, "diagnostico-byd.txt")

    private fun runDiagnostic() {
        btnRun.isEnabled = false
        report.clear()
        resumo.clear()
        out.text = ""
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    systemSection()
                    appSection()
                    adbSection()
                } catch (e: Throwable) {
                    emit("Erro inesperado: $e")
                }
                saveCopy()
            }
            btnRun.isEnabled = true
        }
    }

    private fun systemSection() {
        emit("=== CENTRAL ===")
        emit("Modelo: ${Build.MANUFACTURER} ${Build.MODEL}")
        emit("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        emit("Versão: ${Build.DISPLAY}")
    }

    private fun appSection() {
        emit("")
        emit("=== FUNÇÕES DA BYD VISTAS PELO APP ===")
        val text = CarProbe.report(applicationContext)
        block(text)
        resumo.append("CASA NO CARRO - RESUMO DO DIAGNÓSTICO\n")
        resumo.append("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}\n\n")
        resumo.append("[PELO APP]\n").append(CarProbe.summary(applicationContext)).append('\n')
    }

    private fun adbSection() {
        emit("")
        emit("=== ADB DA CENTRAL ===")
        val open = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5555), 1500) }
            true
        } catch (e: Exception) {
            false
        }
        emit("Porta 5555: " + if (open) "ABERTA" else "fechada")
        resumo.append("[ADB] porta 5555 ").append(if (open) "aberta" else "FECHADA").append('\n')
        if (!open) {
            emit("Sem o ADB ligado não dá para comandar vidros e ar por este caminho.")
            emit("Na central desbloqueada, ative a depuração (Wireless adb debug) e rode de novo.")
            return
        }

        emit("Conectando... Se aparecer \"Permitir depuração?\", toque em SEMPRE PERMITIR.")
        val apk = applicationInfo.sourceDir
        val commands = listOf(
            "id",
            "getprop ro.product.model; getprop ro.build.display.id; getprop ro.build.version.release",
            "pm list permissions | grep -i byd",
            "service list | grep -i -E 'byd|car'",
            "ls /system/framework | grep -i byd",
            "pm list packages | grep -i -E 'byd|waze|maps|whatsapp'",
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val work = executor.submit(Callable {
                val priv = File(filesDir, "adbkey")
                val pub = File(filesDir, "adbkey.pub")
                if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub)
                val keys = AdbKeyPair.read(priv, pub)
                Dadb.create("127.0.0.1", 5555, keys).use { adb ->
                    emit("ADB conectado.")
                    for (cmd in commands) {
                        emit("")
                        emit("$ $cmd")
                        block(adb.shell(cmd).allOutput)
                    }
                    // tenta conceder ao app as permissões da BYD (só funciona se o sistema permitir)
                    emit("")
                    emit("=== PERMISSÕES DA BYD PARA O APP ===")
                    val grants = StringBuilder()
                    for (perm in CarProbe.allPermissions()) grants.append("pm grant $packageName $perm 2>&1 | head -1; ")
                    val grantOut = adb.shell(grants.toString()).allOutput
                    block(grantOut)
                    val granted = adb.shell("dumpsys package $packageName | grep -i 'BYDAUTO' | grep -i 'granted=true' | wc -l").output.trim()
                    val level = adb.shell("pm list permissions -f 2>/dev/null | grep -A5 'BYDAUTO_BODYWORK_COMMON' | head -8").allOutput.trim()
                    val shellHas = adb.shell("dumpsys package com.android.shell | grep -i 'BYDAUTO' | grep -c 'granted=true'").output.trim()
                    emit("Permissões BYD concedidas ao app: $granted · ao shell: $shellHas")
                    resumo.append("permissões BYD concedidas ao app: ").append(granted).append(" · ao shell: ").append(shellHas).append('\n')
                    resumo.append("pm grant (1ª resposta): ").append(grantOut.lines().firstOrNull { it.isNotBlank() }?.take(160) ?: "sem mensagem (ok)").append('\n')
                    resumo.append("nível da permissão: ").append(level.replace("\n", " | ").take(300)).append("\n\n")

                    val shellSummary = adb.shell("CLASSPATH=$apk app_process /system/bin com.wesley.carhome.CarProbe resumo 2>&1").allOutput
                    resumo.append("[PELO ADB, COMO SHELL]\n").append(shellSummary.trim().take(3500)).append("\n\n")
                    // depois da concessão, o app precisa reabrir para valer; mostra como está agora
                    resumo.append("[PELO APP, DEPOIS DA CONCESSÃO]\n").append(CarProbe.summary(applicationContext).take(3500)).append('\n')

                    emit("")
                    emit("=== FUNÇÕES DA BYD VISTAS PELO ADB (usuário shell) ===")
                    block(adb.shell("CLASSPATH=$apk app_process /system/bin com.wesley.carhome.CarProbe 2>&1").allOutput)
                }
            })
            work.get(150, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            emit("O ADB não respondeu em 150 s. A autorização na tela foi aceita?")
            resumo.append("ADB não respondeu em 150 s\n")
        } catch (e: Throwable) {
            emit("Falha no ADB: ${e.cause ?: e}")
            resumo.append("falha no ADB: ${e.cause ?: e}\n")
        } finally {
            executor.shutdownNow()
        }
    }

    private fun saveCopy() {
        try {
            val file = reportFile()
            file.writeText(report.toString())
            emit("")
            emit("=== FIM ===")
            emit("Relatório completo salvo em: ${file.absolutePath}")
            emit("Toque em \"Enviar resumo\" para mandar o resumo como mensagem de texto a você mesmo e cole na conversa com o Claude.")
        } catch (e: Exception) {
            emit("Não consegui salvar a cópia automática: ${e.message}")
        }
    }

    /** Linha que vai para o relatório e para a tela. */
    private fun emit(line: String) {
        synchronized(report) { report.append(line).append('\n') }
        runOnUiThread {
            out.append(line + "\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    /** Bloco grande: inteiro no relatório, resumido na tela. */
    private fun block(text: String) {
        val lines = text.trimEnd().lines()
        synchronized(report) { report.append(text.trimEnd()).append('\n') }
        val shown = lines.filter { it.startsWith("[") || it.startsWith("Classes BYD") || it.contains("getInstance") }
            .ifEmpty { lines }
            .take(40)
        runOnUiThread {
            out.append(shown.joinToString("\n") + "\n")
            if (lines.size > shown.size) out.append("(${lines.size} linhas no arquivo)\n")
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }
}
