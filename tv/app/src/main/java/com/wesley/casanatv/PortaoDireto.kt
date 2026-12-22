package com.wesley.casanatv

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v15: a ligação direta com o módulo do portão, pela rede de casa. O serviço do vigia a mantém aberta o dia inteiro: cada
 * mudança do sensor chega na hora, sem gastar consulta da nuvem e sem depender do plano grátis da Tuya (que vence). A nuvem
 * só entra para dizer a chave local do módulo (uma vez) e como reserva, quando a ligação direta não está de pé.
 *
 * Sem Android aqui: quem guarda, pergunta à nuvem e procura na rede é a [Casa] (os testes usam uma de mentira).
 */
class PortaoDireto(private val casa: Casa, private val porta: Int = TuyaLocal.PORTA) {
    /** O que se sabe do módulo. [dps] = o número de cada código ("gate1" -> 1). */
    data class Modulo(val id: String, val chave: String, val dps: Map<String, Int>, val ip: String = "", val versao: String = "")

    interface Casa {
        fun guardado(): Modulo?
        fun guardar(m: Modulo)
        /** A chave local e os DPs, pela nuvem. Lança erro com o motivo em português. */
        fun perguntar(): Modulo
        /** O endereço e a versão do módulo [id] na rede; null = não se anunciou. */
        fun escutar(id: String): TuyaAchar.Anuncio?
        /** Os endereços da rede com a porta da Tuya aberta (para quando ele não se anuncia). */
        fun varrer(): List<String>
    }

    /** A ligação está de pé e o estado é o de agora. */
    @Volatile var vivo = false
        private set
    /** Por que não está direto (vazio = está). */
    @Volatile var motivo = "ligando"
        private set
    @Volatile var ip = ""
        private set
    @Volatile private var modulo: Modulo? = null
    @Volatile private var valores: Map<Int, Any?> = emptyMap()
    @Volatile private var ligacao: TuyaLocal? = null
    @Volatile private var ligado = false
    @Volatile private var recomecar = false
    private var linha: Thread? = null
    /** Cada [ligar] é uma geração: a linha da anterior, se ainda estiver terminando, não volta a trabalhar. */
    @Volatile private var geracao = 0
    private val trava = Object()
    private val umPorVez = Any()

    // só usados na linha
    private var falhas = 0
    private var perguntouEm = 0L
    private var perguntasRuins = 0
    /** Por que a nuvem não disse a chave da última vez (vazio = disse, ou ainda não precisou). */
    private var nuvemDisse = ""

    /** Um comando esperando o módulo confirmar. */
    private class Espera(val dp: Int, val valor: Boolean) {
        var aceito = false
        var recusado = false
    }
    private var espera: Espera? = null
    /** Quantas consultas o módulo já respondeu nesta ligação. */
    private var respondidas = 0

    private val ouvintes = CopyOnWriteArrayList<() -> Unit>()

    /** Chamado a cada mudança (do estado ou da ligação), fora da thread da tela. */
    fun ouvir(f: () -> Unit) {
        ouvintes += f
    }

    fun naoOuvir(f: () -> Unit) {
        ouvintes -= f
    }

    private fun avisar() {
        for (f in ouvintes) try { f() } catch (e: Exception) { }
    }

    @Synchronized
    fun ligar() {
        if (ligado) return
        ligado = true
        val minha = ++geracao
        linha = Thread({ rodar(minha) }, "portao-direto").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun desligar() {
        ligado = false
        ligacao?.close()
        linha?.interrupt()
        linha = null
    }

    /** A configuração da Tuya mudou: pergunta tudo de novo. */
    fun recomecar() {
        recomecar = true
        ligacao?.close()
        linha?.interrupt()
    }

    /** O estado de agora, por código ("gate1_fca"); null = a ligação direta não está de pé. */
    fun estado(): Map<String, Any?>? {
        val m = modulo ?: return null
        if (!vivo) return null
        val v = valores
        return m.dps.filterValues { it in v }.mapValues { v[it.value] }
    }

    /**
     * Pergunta o estado ao módulo e espera a resposta: antes de um comando não basta o que ele avisou por último. false =
     * não respondeu.
     */
    fun atualizar(esperaMs: Long = 2_000L): Boolean {
        val t = ligacao?.takeIf { vivo } ?: return false
        val antes = synchronized(trava) { respondidas }
        try {
            t.consultar()
        } catch (e: Exception) {
            return false
        }
        val ate = System.nanoTime() + esperaMs * 1_000_000L
        synchronized(trava) {
            while (respondidas == antes) {
                val falta = (ate - System.nanoTime()) / 1_000_000L
                if (falta <= 0 || !vivo) return false
                trava.wait(falta)
            }
        }
        return true
    }

    /**
     * Manda [valor] para o [codigo]. true = o módulo confirmou; false = o comando saiu e ninguém confirmou (não mandar de
     * novo sem olhar). Lança erro se o comando não chegou a sair: aí dá para tentar pela nuvem.
     */
    fun mandar(codigo: String, valor: Boolean, esperaMs: Long = 4_000L): Boolean = synchronized(umPorVez) { mandarUm(codigo, valor, esperaMs) }

    private fun mandarUm(codigo: String, valor: Boolean, esperaMs: Long): Boolean {
        val dp = modulo?.dps?.get(codigo) ?: throw IOException("o módulo não tem o comando $codigo")
        val t = ligacao?.takeIf { vivo } ?: throw IOException("sem ligação direta")
        val e = Espera(dp, valor)
        synchronized(trava) { espera = e }
        try {
            t.controlar(dp, valor)
        } catch (x: Exception) {
            synchronized(trava) { espera = null }
            vivo = false
            t.close()
            throw IOException("a ligação direta caiu", x)
        }
        val ate = System.nanoTime() + esperaMs * 1_000_000L
        synchronized(trava) {
            while (!e.aceito && !e.recusado) {
                val falta = (ate - System.nanoTime()) / 1_000_000L
                if (falta <= 0) break
                trava.wait(falta)
            }
            espera = null
            if (e.recusado) throw IOException("o módulo recusou o comando")
            if (e.aceito) return true
        }
        // sem resposta: fecha a ligação, para o comando não chegar atrasado quando a rede voltar
        vivo = false
        t.close()
        return false
    }

    // ---------- a linha que cuida da ligação ----------

    private fun trabalhando(minha: Int) = ligado && geracao == minha

    private fun rodar(minha: Int) {
        falhas = 0
        while (trabalhando(minha)) {
            if (recomecar) {
                recomecar = false
                modulo = null
                falhas = 0
                perguntouEm = 0L
                perguntasRuins = 0
                nuvemDisse = ""
            }
            try {
                conversar(conhecer(), minha)
            } catch (e: TuyaLocal.ChaveErrada) {
                outraChave()
                motivo = (e.message ?: "a chave local não serve") + (if (nuvemDisse.isBlank()) "" else ". Pela nuvem: $nuvemDisse")
            } catch (e: InterruptedException) {
                // desligando ou recomeçando
            } catch (e: Exception) {
                if (!recomecar) motivo = e.message ?: e.javaClass.simpleName
            } finally {
                vivo = false
                ligacao?.close()
                ligacao = null
                avisar()
            }
            if (!trabalhando(minha)) break
            falhas++
            // sem endereço, cada tentativa procura na rede inteira: mais espaçado
            val esperas = if (modulo?.ip.isNullOrBlank()) ESPERAS_PROCURANDO else ESPERAS
            dormir(esperas[(falhas - 1).coerceIn(0, esperas.size - 1)])
        }
    }

    private fun agora() = System.nanoTime() / 1_000_000L

    private fun dormir(ms: Long) {
        if (recomecar) return
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) { }
    }

    /** Pergunta à nuvem (cada vez gasta consultas): dando errado, espera 10 min, 20, 40... até 6 h para perguntar de novo. */
    private fun perguntar(): Modulo {
        val espera = (10 * 60_000L shl (perguntasRuins - 1).coerceIn(0, 6)).coerceAtMost(6 * 3_600_000L)
        if (perguntasRuins > 0 && agora() - perguntouEm < espera) throw IOException(motivo)
        motivo = "pedindo a chave do módulo à nuvem"
        perguntouEm = agora()
        perguntasRuins++
        return try {
            casa.perguntar()
        } catch (e: Exception) {
            nuvemDisse = e.message ?: e.javaClass.simpleName
            throw e
        }.also {
            perguntasRuins = 0
            nuvemDisse = ""
        }
    }

    /** Pareado de novo no Smart Life, o módulo ganha outra chave: pergunta à nuvem, no máximo uma vez por hora. */
    private fun outraChave() {
        if (perguntouEm != 0L && agora() - perguntouEm < 3_600_000L) return
        try {
            val novo = perguntar()
            if (novo.chave == modulo?.chave) return
            casa.guardar(novo)
            modulo = novo
        } catch (e: Exception) { }
    }

    /** O módulo com tudo o que precisa: a chave e os DPs (guardados ou da nuvem) e o endereço (guardado ou achado na rede). */
    private fun conhecer(): Modulo {
        var m = modulo ?: casa.guardado()
        if (m == null || m.chave.isBlank() || m.dps.isEmpty()) {
            m = perguntar()
            casa.guardar(m)
        }
        modulo = m
        val semEndereco = m.ip.isBlank() || m.versao.isBlank()
        // na terceira falha, e depois de cinco em cinco, procura de novo: o roteador pode ter dado outro endereço
        if (semEndereco || falhas == 3 || (falhas > 3 && falhas % 5 == 0)) {
            if (semEndereco) motivo = "procurando o módulo na rede de casa"
            try {
                val achado = achar(m)
                if (achado != m) casa.guardar(achado)
                m = achado
            } catch (e: IOException) {
                if (semEndereco) throw e
            }
            modulo = m
        }
        return m
    }

    private fun achar(m: Modulo): Modulo {
        casa.escutar(m.id)?.let { a ->
            // o anúncio diz a versão; se for uma que não conheço, testa as conhecidas
            if (a.versao in TuyaLocal.VERSOES || a.versao == "3.2") return m.copy(ip = a.ip, versao = a.versao)
            testar(m, a.ip)?.let { return m.copy(ip = a.ip, versao = it) }
            throw IOException("o módulo usa a versão ${a.versao}, que eu não conheço")
        }
        val ips = casa.varrer()
        if (ips.isEmpty()) throw IOException("não achei o módulo na rede de casa")
        for (ip in ips) testar(m, ip)?.let { return m.copy(ip = ip, versao = it) }
        throw IOException("achei ${ips.size} aparelho(s) da Tuya na rede, mas nenhum é o portão")
    }

    /** A versão com que o aparelho em [ip] aceita a chave do portão; null = não é ele. */
    private fun testar(m: Modulo, ip: String): String? {
        for (v in TuyaLocal.VERSOES) {
            try {
                TuyaLocal(ip, m.id, m.chave, v, m.dps.values, porta).use { it.ligar(2_500) }
                return v
            } catch (e: Exception) { }
            if (!ligado || recomecar) return null
            Thread.sleep(300)
        }
        return null
    }

    private fun conversar(m: Modulo, minha: Int) {
        val t = TuyaLocal(m.ip, m.id, m.chave, m.versao, m.dps.values, porta)
        ligacao = t
        valores = t.ligar()
        ip = m.ip
        motivo = ""
        vivo = true
        falhas = 0
        avisar()
        var saiu = agora()
        var chegou = agora()
        var consultou = agora()
        while (trabalhando(minha) && !recomecar) {
            val r = t.receber(1_000)
            if (r != null) {
                chegou = agora()
                tratar(r)
            }
            if (agora() - saiu >= SINAL_MS) {
                saiu = agora()
                t.sinal()
            }
            // confere tudo de tempos em tempos (não custa nada na rede de casa), caso ele não avise alguma mudança
            if (agora() - consultou >= CONFERIR_MS) {
                consultou = agora()
                t.consultar()
            }
            if (agora() - chegou > SILENCIO_MS) throw IOException("o módulo parou de responder")
        }
    }

    private fun tratar(r: TuyaLocal.Recebida) {
        var mudou = false
        synchronized(trava) {
            if (r.dps.isNotEmpty()) {
                val novos = LinkedHashMap(valores)
                for ((k, v) in r.dps) if (novos[k] != v || k !in novos) {
                    novos[k] = v
                    mudou = true
                }
                valores = novos
                if (r.cmd != TuyaQuadro.ESTADO) {
                    respondidas++
                    trava.notifyAll()
                }
            }
            espera?.let { e ->
                // a resposta de um comando vem sem valores (com valores, é a de uma consulta)
                if ((r.cmd == TuyaQuadro.CONTROLE || r.cmd == TuyaQuadro.CONTROLE_NOVO) && r.dps.isEmpty()) {
                    if (r.retorno == 0) e.aceito = true else e.recusado = true
                }
                if (r.dps[e.dp] == e.valor) e.aceito = true
                if (e.aceito || e.recusado) trava.notifyAll()
            }
        }
        if (mudou) avisar()
    }

    companion object {
        private val ESPERAS = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L, 60_000L)
        private val ESPERAS_PROCURANDO = longArrayOf(5_000L, 15_000L, 60_000L, 120_000L, 300_000L)
        private const val SINAL_MS = 10_000L
        private const val SILENCIO_MS = 35_000L
        private const val CONFERIR_MS = 30_000L
    }
}
