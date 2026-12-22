package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors

/**
 * v129 (22/12): liga e desliga a projeção do painel de instrumentos.
 *
 * O painel do King (8,8 polegadas, 1280x480) é outro sistema no mesmo chip. A central publica uma tela para ele
 * ("fission_bg_xdjaVirtualSurface"), mas o painel só mostra essa tela depois de receber o pedido de projeção. Em 15/12 a
 * janela do Jarvis abriu nessa tela e nada apareceu; em 16/12 a tela nem existia. Nos dois casos o pedido nunca foi feito.
 *
 * O pedido vai para o serviço AutoContainer da central, que só atende o sistema e o ADB: por isso sai pelo ADB da própria
 * central ([LocalAdb]). Os códigos são os dos projetos abertos BYD-DashCast (Cedric Carre) e ESMER-UI (akyuznet), os dois
 * com licença MIT, testados em outros BYD com a mesma central (DiLink 3.0). Aqui só entram quatro ([PERMITIDOS]).
 *
 * NUNCA mandar 30 nem 31 (o tamanho dos painéis de 12,3 e 10,25 polegadas): num painel de 1280x480 eles deixam o painel
 * do carro num modo simplificado (relatos no DashCast, em Atto 3 e Dolphin). Nem 1 (desliga o vídeo do painel).
 *
 * A volta ao painel original não depende do app: antes de ligar, um vigia começa a rodar na central, pelo ADB. O app
 * renova um arquivo a cada meio segundo enquanto o painel pode ficar ligado; sem o arquivo, ou sem novidade nele por uns
 * 4 s (app travado ou fechado), o vigia devolve o painel sozinho.
 */
internal object PainelProjecao {
    private const val TAG = "painel"

    const val LIGA = 16
    const val CRIA_TELA = 35
    const val DESLIGA = 18
    const val VOLTA = 0
    val PERMITIDOS = setOf(LIGA, CRIA_TELA, DESLIGA, VOLTA)

    /** Onde o vigia anota que começou e que devolveu o painel (os testes trocam). */
    internal var pasta = "/data/local/tmp"
    private val inicio get() = "$pasta/jarvis_painel_vigia"
    private val fimDoVigia get() = "$pasta/jarvis_painel_fim"

    /** Como mandar um comando à central: pelo ADB dela (os testes trocam). */
    internal var central: (Context, Long, ((String) -> String) -> String) -> String = { ctx, segundos, f ->
        LocalAdb.run(ctx, segundos) { adb -> f { cmd -> adb.shell(cmd).allOutput } }
    }

    /** Quantas voltas de 0,3 s sem novidade até o vigia agir. */
    const val VOLTAS_SEM_NOVIDADE = 12
    private const val BATIDA_MS = 500L

    enum class Estado { DESLIGADO, LIGANDO, NO_AR, DESLIGANDO }

    @Volatile var estado = Estado.DESLIGADO
        private set
    @Volatile private var parar = false
    @Volatile private var arquivo: File? = null
    /** O vigia já foi chamado: daqui em diante há o que devolver. */
    @Volatile private var mexeu = false
    private val trava = Any()

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "painel-projecao").apply { isDaemon = true } }

    // ---------- os comandos ----------

    /** O pedido ao AutoContainer: sendInfo(1000, [codigo], ""). As aspas são duplas: o vigia vai entre aspas simples. */
    internal fun comando(codigo: Int): String {
        require(codigo in PERMITIDOS) { "código $codigo proibido no painel" }
        return "service call AutoContainer 2 i32 1000 i32 $codigo s16 \"\""
    }

    /** A central atendeu? A resposta de um pedido aceito começa com zeros; recusado, com ffffffff. */
    internal fun aceito(saida: String): Boolean = RESPOSTA.find(saida)?.groupValues?.get(1) == "00000000"

    private val RESPOSTA = Regex("Parcel\\(\\s*(?:0x[0-9a-fA-F]+:\\s*)?([0-9a-fA-F]{8})")

    /** O roteiro do vigia (sh, sem aspas simples). */
    internal fun vigia(vivo: String, inicio: String = this.inicio, fim: String = fimDoVigia): String =
        "echo ok > \"$inicio\"; a=x; n=0; while [ \$n -lt $VOLTAS_SEM_NOVIDADE ]; do " +
            "if [ ! -e \"$vivo\" ]; then break; fi; " +
            "b=\$(cat \"$vivo\" 2>/dev/null); " +
            "if [ -z \"\$b\" ] || [ \"\$b\" = \"\$a\" ]; then n=\$((n+1)); else n=0; a=\"\$b\"; fi; " +
            "sleep 0.3; done; " +
            "r=\$(${comando(DESLIGA)} 2>&1); sleep 1; s=\$(${comando(VOLTA)} 2>&1); " +
            "echo \"\$n | \$r | \$s\" > \"$fim\""

    /** Espera o vigia devolver o painel (até uns 5 s); se ele não estiver lá, devolve daqui. */
    internal fun conferirVolta(fim: String = fimDoVigia): String =
        "n=0; while [ ! -e \"$fim\" ] && [ \$n -lt 50 ]; do sleep 0.1; n=\$((n+1)); done; " +
            "if [ -e \"$fim\" ]; then echo \"vigia: \$(cat \"$fim\")\"; " +
            "else echo \"direto: \$(${comando(DESLIGA)} 2>&1)\"; sleep 1; ${comando(VOLTA)} 2>&1; fi"

    // ---------- ligar ----------

    /**
     * Liga a projeção fora da linha da tela. [abrir] mostra a janela na tela que aparecer (devolve null se abriu, ou o
     * motivo). [fim] recebe o que dizer ao Wesley. O carro precisa estar em P: quem chama já conferiu, e a conferência
     * continua a cada meio segundo ([Painel.whyNotNow]).
     */
    fun ligar(ctx: Context, abrir: (Painel.Tela) -> String?, fechar: () -> Unit, fim: (String) -> Unit) {
        val app = ctx.applicationContext
        synchronized(trava) {
            if (estado != Estado.DESLIGADO) return
            parar = false
            mexeu = false
            estado = Estado.LIGANDO
        }
        worker.execute {
            Painel.shown(true)
            val msg = try {
                CarLive.poke(app)
                ligarAgora(app, abrir, fechar)
            } catch (e: Exception) {
                Registro.w(TAG, "não liguei a projeção: ${e.message}")
                "Não consegui ligar o painel: ${e.message}"
            } finally {
                Painel.shown(false)
            }
            if (estado == Estado.LIGANDO) {
                fechar()
                devolver(app)
            }
            fim(msg)
        }
    }

    private fun ligarAgora(app: Context, abrir: (Painel.Tela) -> String?, fechar: () -> Unit): String {
        val dir = app.getExternalFilesDir(null) ?: throw IllegalStateException("a central não deu a pasta do vigia")
        val vivo = File(dir, "painel.vivo")
        val marca = "v" + SystemClock.elapsedRealtime()
        vivo.writeText(marca)
        arquivo = vivo
        return central(app, 45) { sh ->
            // sem a volta garantida, não liga: o ADB tem de ler o arquivo, ver que ele muda, e o vigia tem de estar rodando
            val lido = sh("rm -f \"$fimDoVigia\" \"$inicio\"; cat \"${vivo.path}\" 2>&1").trim()
            if (lido != marca) throw IllegalStateException("a central não leu o arquivo do vigia (${lido.take(80)})")
            baterEnquantoPuder(vivo, marca, fechar)
            mexeu = true
            sh("nohup sh -c '" + vigia(vivo.path) + "' </dev/null >/dev/null 2>&1 &")
            val prova = sh("sleep 1; cat \"${vivo.path}\" 2>&1; echo; cat \"$inicio\" 2>&1").trim()
            if (parar) return@central "Não mandei para o painel."
            if (!prova.startsWith("$marca-") || !prova.endsWith("ok")) throw IllegalStateException("o vigia não começou (${resumo(prova)})")
            Registro.i(TAG, "vigia do painel no ar")

            val r = sh(comando(LIGA) + " 2>&1").trim()
            Registro.i(TAG, "pedi a projeção ($LIGA): ${resumo(r)}")
            if (!aceito(r)) return@central "A central recusou mostrar no painel. Mande o registro para eu ver."
            var tela = esperarTela(app, 3_000L)
            if (tela == null && !parar) {
                val c = sh(comando(CRIA_TELA) + " 2>&1").trim()
                Registro.i(TAG, "a tela do painel não existia; pedi para criar ($CRIA_TELA): ${resumo(c)}")
                tela = esperarTela(app, 8_000L)
            }
            if (parar) return@central "Tirei do painel."
            if (tela == null) {
                Registro.w(TAG, "a tela do painel não apareceu; telas: " + Painel.describe(Painel.telas(app)))
                return@central "A central aceitou, mas não abriu a tela do painel. Mande o registro para eu ver."
            }
            abrir(tela)?.let { return@central it }
            synchronized(trava) {
                if (parar) return@central "Tirei do painel."
                estado = Estado.NO_AR
            }
            // para o registro: a janela está mesmo na tela do painel e visível para o Android?
            try {
                Thread.sleep(1_500)
                val w = sh("dumpsys window windows | grep -A 40 'Jarvis no painel' | grep -E 'mDisplayId|mHasSurface|isOnScreen|isVisible' | head -4")
                Registro.i(TAG, "a janela no painel: " + w.lines().joinToString(" ") { it.trim() }.trim().take(300).ifBlank { "o Android não a mostrou na lista" })
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
            }
            "Mandei para o painel. Apareceu a tela do Jarvis?"
        }
    }

    private fun esperarTela(app: Context, ms: Long): Painel.Tela? {
        val ate = SystemClock.elapsedRealtime() + ms
        while (!parar) {
            Painel.pick(Painel.telas(app))?.let { return it }
            if (SystemClock.elapsedRealtime() >= ate) return null
            Thread.sleep(250)
        }
        return null
    }

    /** Renova o arquivo do vigia enquanto o painel pode ficar ligado; saindo do P (ou sem leitura do carro), desliga. */
    private fun baterEnquantoPuder(vivo: File, marca: String, fechar: () -> Unit) {
        Thread({
            var n = 0
            while (!parar) {
                val why = Painel.whyNotNow()
                if (why != null) {
                    Registro.i(TAG, "$why: tirei a tela do painel (ela só fica parado em P)")
                    parar = true
                    fechar()
                    break
                }
                try {
                    vivo.writeText("$marca-${n++}")
                } catch (e: Exception) {
                    // sem escrever, o vigia devolve o painel sozinho
                }
                try { Thread.sleep(BATIDA_MS) } catch (e: InterruptedException) { break }
            }
            // o arquivo some (e o vigia age na hora), também se a batida foi gravada bem depois de alguém apagar
            vivo.delete()
        }, "painel-vivo").apply { isDaemon = true }.start()
    }

    // ---------- desligar ----------

    /** Tira a projeção. O arquivo some na hora, e o vigia devolve o painel em menos de meio segundo; depois confere. */
    fun desligar(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(trava) {
            parar = true
            arquivo?.delete()
            // ainda ligando: quem está ligando devolve ao terminar
            if (estado != Estado.NO_AR) return
            estado = Estado.DESLIGANDO
        }
        worker.execute { devolver(app) }
    }

    private fun devolver(app: Context) {
        parar = true
        arquivo?.delete()
        estado = Estado.DESLIGANDO
        try {
            if (!mexeu) return                            // nada foi pedido ao painel
            val r = central(app, 20) { sh -> sh(conferirVolta()).trim() }
            Registro.i(TAG, "painel original de volta, ${resumo(r)}")
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui conferir a volta do painel (o vigia devolve sozinho): ${e.message}")
        } finally {
            arquivo = null
            estado = Estado.DESLIGADO
        }
    }

    private fun resumo(s: String): String = s.replace(Regex("\\s+"), " ").take(220)
}
