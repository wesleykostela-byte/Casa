package com.wesley.casanatv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.content.pm.PackageInfoCompat
import com.wesley.nuvem.EstadoCarro
import com.wesley.nuvem.Firebase
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * v6: as câmeras no site. Recebe os movimentos do vigia ([Olho]), manda as fotos para o Claude, guarda o que importa no
 * Firebase (carros/<uid>/cameras/...), avisa o celular (Web Push), escreve o resumo do dia, responde as perguntas do site
 * e manda a foto de "agora" enquanto o site está aberto.
 *
 * No banco:
 * - eventos/<id>: título, descrição, etiquetas, hora, miniatura (o id é a hora do começo em milissegundos);
 * - fotos/<id>: as 3 fotos (640 de largura);
 * - agora: a foto de agora (só enquanto o site pede); pedidos: o que o site pede (agora, perguntas, comparar, ajustes);
 * - perguntas/<id>: a pergunta e a resposta; resumo/<aaaa-mm-dd>; status: como está o vigia (e o portão, v15);
 * - ajustes/portao: os avisos do portão (v15, [RegraPortao]); pedidos/portao: fechar ou calar os avisos; portao_resposta;
 * - ajustes/avisos: o que avisar; ajustes/claude: quem olha as fotos (v11); ajustes/veiculos: os da casa (v11, [Veiculos]);
 *   ajustes/ignorar: o que o Wesley marcou como "não é útil" (v11, [Ignorar]);
 * - push: a chave pública dos avisos e as inscrições dos celulares.
 * A chave do Claude, a chave privada dos avisos e as senhas nunca vão para o banco.
 */
class Cameras(private val app: Context) {
    class Jpegs(val foto: ByteArray, val mini: ByteArray)

    /** Um movimento que o vigia viu: quando começou e terminou, as fotos escolhidas (e a hora de cada) e a de nota mais alta. */
    class Bruto(val inicio: Long, val fim: Long, val fotos: List<Future<Jpegs>>, val tempos: List<Long>, val melhor: Int)

    private val aj = Ajustes(app)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val httpFluxo = http.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
    private val banco = Banco(aj, http)
    private val claude = Claude(http) { aj.claudeChave }
    private val portao = Portao(aj)
    private val carro = Carro(aj)
    private val indice = Indice(File(app.filesDir, "cameras-eventos.txt"))
    private val contas = Contas()
    private val veiculos = Veiculos(app, banco, claude) { contas.custo(Modelo.HAIKU, it) }
    private val ptBR = Locale("pt", "BR")

    private val trabalho: ExecutorService = Executors.newSingleThreadExecutor()
    private val perguntas: ExecutorService = Executors.newSingleThreadExecutor()
    private val agoraExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val estadoExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val jpeg: ExecutorService = Executors.newSingleThreadExecutor()
    private val portaoExec: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile private var ligado = false
    @Volatile private var agoraPedidoEm = 0L
    @Volatile private var agoraValor = 0L
    @Volatile var agoraOcupado = false
        private set
    @Volatile var querFoto = false
        private set
    @Volatile private var fotoPedida: ByteArray? = null
    @Volatile private var fotoTrava: CountDownLatch? = null
    private var fluxo: Thread? = null
    @Volatile private var chamada: Call? = null
    private val emAndamento = HashSet<String>()
    private val feitas = ArrayDeque<String>()
    @Volatile private var resumoPendente = false
    @Volatile private var ultimoResumo = 0L
    @Volatile private var ultimaLimpeza = 0L
    @Volatile private var ultimaSincronia = 0L
    @Volatile private var avisos: Pair<Long, Map<String, Boolean>>? = null
    /** v11: as escolhas do site: quem olha as fotos, o teto do Sonnet no mês (dólar) e o que não interessa guardar. */
    private class Escolha(val em: Long, val modo: String, val teto: Double, val ignorar: List<String>)
    @Volatile private var escolhido: Escolha? = null
    /** Por que o Sonnet não respondeu na última vez (vazio = tudo certo). */
    @Volatile private var sonnetErro = ""
    @Volatile private var ajustesValor = 0L
    @Volatile private var veiculosEm = 0L
    @Volatile private var portaoTexto = ""
    @Volatile private var portaoPos = Portao.Pos.DESCONHECIDO
    @Volatile private var portaoEm = 0L

    // v15: os avisos do portão
    private val regra = RegraPortao(aj.p.getString("regra_portao", "").orEmpty())
    @Volatile private var ajustePortao: Pair<Long, RegraPortao.Ajuste>? = null
    private var portaoNuvemEm = 0L
    private var portaoPublicado = ""
    private val portaoMudou: () -> Unit = { olharPortao() }

    /** Dentro da janela da madrugada, com o aviso ligado (o vigia da câmera entrega o movimento mais cedo). */
    @Volatile var madrugada = false
        private set

    fun ligar() {
        if (ligado) return
        ligado = true
        Direto.ouvir(portaoMudou)
        fluxo = Thread({ ouvir() }, "cameras-pedidos").apply {
            isDaemon = true
            start()
        }
    }

    fun desligar() {
        ligado = false
        Direto.naoOuvir(portaoMudou)
        chamada?.cancel()
        fluxo?.interrupt()
        fluxo = null
        for (e in listOf(trabalho, perguntas, agoraExec, estadoExec, jpeg, portaoExec)) e.shutdownNow()
    }

    // ---------- as fotos (chamado pelo vigia) ----------

    /** Comprime a foto e a miniatura fora da thread do vigia (a [b] é reciclada aqui). */
    fun comprimir(b: Bitmap): Future<Jpegs> = jpeg.submit(Callable {
        try {
            val foto = jpegDe(b, 72)
            val m = Bitmap.createScaledBitmap(b, MINI_L, (MINI_L * b.height / b.width).coerceAtLeast(2), true)
            val mini = jpegDe(m, 60)
            if (m !== b) m.recycle()
            Jpegs(foto, mini)
        } finally {
            b.recycle()
        }
    })

    fun novoEvento(b: Bruto) {
        try {
            trabalho.execute {
                try {
                    processar(b)
                } catch (e: Exception) {
                    Visao.nuvem = motivo(e)
                }
            }
        } catch (e: Exception) { }
    }

    /** O site está aberto e quer a foto de agora (o site avisa a cada 15 s). */
    fun agoraPedido(): Boolean = System.currentTimeMillis() - agoraPedidoEm < 35_000

    fun mandarAgora(b: Bitmap) {
        if (agoraOcupado) {
            b.recycle()
            return
        }
        agoraOcupado = true
        // v18: junto com a foto vai o quanto o vídeo estava atrasado quando ela foi tirada (o site não chama de "agora" o que não é)
        val atraso = Visao.atrasoMs
        try {
            agoraExec.execute {
                try {
                    val j = jpegDe(b, 70)
                    val o = JSONObject().put("t", System.currentTimeMillis()).put("img", b64(j)).put("w", b.width).put("h", b.height)
                    if (atraso >= 0L) o.put("atraso", atraso)
                    banco.put("agora", o.toString())
                    Visao.nuvem = ""
                } catch (e: Exception) {
                    Visao.nuvem = motivo(e)
                } finally {
                    b.recycle()
                    agoraOcupado = false
                }
            }
        } catch (e: Exception) {
            b.recycle()
            agoraOcupado = false
        }
    }

    /** A foto que uma pergunta pediu (o vigia entrega aqui). */
    fun receberFoto(b: Bitmap) {
        querFoto = false
        try {
            fotoPedida = jpegDe(b, 72)
        } finally {
            b.recycle()
            fotoTrava?.countDown()
        }
    }

    /** A foto deste momento, pelo vigia; null = ele não está vendo a câmera. Uma de cada vez (perguntas e avisos do portão). */
    private fun fotoDeAgora(): ByteArray? = synchronized(fotoVez) { pegarFoto() }

    private val fotoVez = Any()

    private fun pegarFoto(): ByteArray? {
        if (!Visao.vendo) return null
        val t = CountDownLatch(1)
        fotoPedida = null
        fotoTrava = t
        querFoto = true
        t.await(4, TimeUnit.SECONDS)
        querFoto = false
        return fotoPedida
    }

    // ---------- um movimento: o Claude olha, o banco guarda, o celular avisa ----------

    private fun processar(b: Bruto) {
        val prontas = b.fotos.mapIndexedNotNull { i, f ->
            try {
                f.get(20, TimeUnit.SECONDS) to (b.tempos.getOrNull(i) ?: b.inicio)
            } catch (e: Exception) {
                null
            }
        }
        if (prontas.isEmpty()) return
        val fotos = prontas.map { it.first }
        val tempos = prontas.map { it.second }
        val contexto = contexto(b)
        var a: Analise? = null
        var semAnalise: String? = null
        when {
            aj.claudeChave.isBlank() -> semAnalise = "falta a chave do Claude na TV"
            contas.int("c_analises_hora") >= MAX_ANALISES_HORA -> semAnalise = "passou do limite de $MAX_ANALISES_HORA análises por hora"
            else -> try {
                a = olhar(fotos.map { it.foto }, contexto)
                Visao.claude = ""
            } catch (e: Exception) {
                val m = motivo(e)
                semAnalise = m
                Visao.claude = m
            }
        }
        if (a != null && !a.relevante) {
            contas.somar("c_descartados_dia")
            return
        }
        if (a == null) {
            // sem análise não dá para saber se importa: guarda poucos por hora (insetos de noite não enchem o banco)
            if (contas.int("c_sem_hora") >= MAX_SEM_ANALISE_HORA) return
            contas.somar("c_sem_hora")
        }
        guardar(b, fotos, tempos, a, semAnalise, contexto)
    }

    // ---------- quem olha as fotos (v11) ----------

    /** As escolhas do site, relidas a cada 5 min (ou na hora, quando ele muda algo); sem internet, valem as últimas. */
    private fun escolha(): Escolha {
        escolhido?.let { if (System.currentTimeMillis() - it.em < 5 * 60_000L) return it }
        try {
            val claude = banco.get("ajustes/claude") ?: "{}"
            val ignorar = banco.get("ajustes/ignorar") ?: "{}"
            aj.p.edit().putString("escolha_claude", claude).putString("escolha_ignorar", ignorar).apply()
        } catch (e: Exception) { }
        val o = try {
            JSONObject(aj.p.getString("escolha_claude", "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        return Escolha(
            System.currentTimeMillis(),
            o.optString("modo").takeIf { it in MODOS } ?: MODOS[0],
            o.optDouble("teto", TETO_SONNET).coerceIn(1.0, 100.0),
            Ignorar.ler(aj.p.getString("escolha_ignorar", "{}")),
        ).also { escolhido = it }
    }

    private fun sonnetLiberado(teto: Double): Boolean = contas.float("c_sonnet_custo") < teto

    /** O Haiku olha tudo; o Sonnet entra na dúvida ou em tudo, conforme a escolha, até o teto do mês. */
    private fun olhar(fotos: List<ByteArray>, contexto: String): Analise {
        contas.somar("c_analises_hora")
        contas.somar("c_mov_dia")
        val e = escolha()
        if (e.modo == "sonnet" && sonnetLiberado(e.teto)) comSonnet(fotos, contexto)?.let { return it }
        val a = analisar(fotos, contexto, Modelo.HAIKU)
        if (Regras.duvida(a.certeza, a.relevante, a.etiquetas, Calendar.getInstance().get(Calendar.HOUR_OF_DAY))) {
            contas.somar("c_duvidas_mes")
            if (e.modo == "duvida" && sonnetLiberado(e.teto)) comSonnet(fotos, contexto)?.let { return it }
        }
        return a
    }

    /** null = o Sonnet não respondeu: fica o Haiku, e o motivo aparece nos Ajustes do site. */
    private fun comSonnet(fotos: List<ByteArray>, contexto: String): Analise? = try {
        analisar(fotos, contexto, Modelo.SONNET).also { sonnetErro = "" }
    } catch (e: Exception) {
        sonnetErro = motivo(e)
        null
    }

    private fun analisar(fotos: List<ByteArray>, contexto: String, modelo: Modelo): Analise {
        val casa = veiculos.referencia()
        val conteudo = JSONArray()
        casa.foto?.let {
            conteudo.put(Claude.texto("Foto de referência, só para reconhecer os veículos da casa (não faz parte do movimento):"))
            conteudo.put(Claude.imagem(it))
        }
        fotos.forEachIndexed { i, f ->
            conteudo.put(Claude.texto("Foto ${i + 1} de ${fotos.size} do movimento:"))
            conteudo.put(Claude.imagem(f))
        }
        conteudo.put(Claude.texto(contexto))
        val sistema = SISTEMA_EVENTO + "\n" + casa.texto() + Ignorar.texto(escolha().ignorar)
        val r = claude.pedir(modelo, sistema, conteudo, MAX_TOKENS, Analise.esquema()) { contas.custo(modelo, it) }
        contas.analise(modelo, r.custo)
        return Analise.ler(r.json ?: throw Claude.Erro("o Claude não respondeu no formato combinado"), modelo, r.custo)
    }

    /** O site pediu para comparar: o Haiku e o Sonnet olham as mesmas fotos, com o mesmo pedido. */
    private fun comparar(id: String) {
        val o = JSONObject().put("t", System.currentTimeMillis())
        try {
            val meta = banco.get("eventos/$id")?.let { JSONObject(it) }
            if (meta != null) {
                try {
                    if (contas.int("c_perguntas_hora") >= MAX_PERGUNTAS_HORA) throw Claude.Erro("muitos pedidos nesta hora: espere um pouco")
                    contas.somar("c_perguntas_hora")
                    val a = JSONArray(banco.get("fotos/$id") ?: throw Claude.Erro("as fotos deste evento não existem mais"))
                    val fotos = (0 until a.length()).map { Base64.getDecoder().decode(a.getString(it)) }
                    val contexto = meta.optString("contexto").ifBlank {
                        val t = meta.optLong("t", id.toLong())
                        quando(t, meta.optLong("fim", t)) + meta.optString("portao").let { p -> if (p.isBlank()) "" else " Portão (pelo sensor): $p." }
                    }
                    for (m in Modelo.values()) o.put(m.chave, umLado(m, fotos, contexto))
                } catch (e: Exception) {
                    o.put("erro", motivo(e))
                }
                // só com o evento ainda lá (apagado no meio do caminho, não volta pela metade)
                if (banco.get("eventos/$id/t") != null) banco.put("eventos/$id/comparacao", o.toString())
            }
            banco.apagar("pedidos/comparar/$id")
        } catch (e: Exception) {
            Visao.nuvem = motivo(e)
        }
    }

    private fun umLado(m: Modelo, fotos: List<ByteArray>, contexto: String): JSONObject = try {
        val a = analisar(fotos, contexto, m)
        JSONObject().put("titulo", a.titulo).put("descricao", a.descricao).put("etiquetas", JSONArray(a.etiquetas))
            .put("onde", a.onde).put("relevante", a.relevante).put("certeza", a.certeza).put("custo", a.custo)
    } catch (e: Exception) {
        JSONObject().put("erro", motivo(e))
    }

    /** A hora, o portão e o carro, para o Claude entender a cena. */
    private fun contexto(b: Bruto): String {
        val sb = StringBuilder(quando(b.inicio, b.fim))
        if (aj.portaoPronto) sb.append(" Portão (pelo sensor): ").append(lerPortao()).append('.')
        if (aj.carroPronto) {
            try {
                carro.ler()?.let { sb.append(" ").append(textoCarro(it)).append('.') }
            } catch (e: Exception) { }
        }
        return sb.toString()
    }

    private fun quando(inicio: Long, fim: Long): String {
        val hora = SimpleDateFormat("EEEE, dd/MM/yyyy 'às' HH:mm", ptBR).format(Date(inicio))
        return "Contexto: $hora. Movimento de uns ${((fim - inicio) / 1000L).coerceAtLeast(1)} s."
    }

    @Synchronized
    private fun lerPortao(): String {
        val t = try {
            val i = portao.ler()
            portaoPos = i.pos
            when (i.pos) {
                Portao.Pos.FECHADO -> "fechado"
                Portao.Pos.ABERTO -> "aberto"
                Portao.Pos.ANDANDO -> "em movimento"
                Portao.Pos.DESCONHECIDO -> "sem leitura"
            }
        } catch (e: Exception) {
            portaoPos = Portao.Pos.DESCONHECIDO
            "sem leitura"
        }
        portaoTexto = t
        portaoEm = System.currentTimeMillis()
        return t
    }

    /** v9: diz também se o BYD está em casa ou longe: assim o Claude não chama o carro da casa de "carro estranho". */
    private fun textoCarro(e: EstadoCarro): String {
        val hh = SimpleDateFormat("HH:mm", ptBR)
        val sb = StringBuilder("O BYD King da casa ")
        val longe = (e.casaM ?: 0) > 500
        if (e.ligado == true) {
            sb.append("está ligado")
            e.velocidade?.takeIf { it > 0 }?.let { sb.append(", a $it km/h") }
        } else {
            sb.append(if (e.emCasa) "está estacionado em casa, desligado" else "está desligado")
            e.desligadoEm?.let { sb.append(" desde as ").append(hh.format(Date(it))) }
        }
        when {
            e.emCasa && e.ligado == true -> sb.append(", em casa: pode estar saindo ou chegando agora")
            e.emCasa -> sb.append(": o carro parado na garagem deve ser ele")
            longe -> sb.append(", longe de casa (").append(if (e.casaM!! < 1000) "${e.casaM} m" else "${e.casaM!! / 1000} km").append("): um carro nas fotos não é ele")
        }
        val idade = (System.currentTimeMillis() - e.em) / 60_000L
        // desligado, a central dorme e a informação é antiga mesmo: só a do carro ligado envelhece
        if (idade > 15 && e.ligado == true) sb.append(" (informação de há $idade min, pode ter mudado)")
        return sb.toString()
    }

    private fun guardar(b: Bruto, fotos: List<Jpegs>, tempos: List<Long>, a: Analise?, semAnalise: String?, contexto: String) {
        val id = b.inicio.toString()
        val mini = fotos[b.melhor.coerceIn(0, fotos.size - 1)].mini
        val fotosB64 = fotos.map { b64(it.foto) }
        val miniB64 = b64(mini)
        val bytes = fotosB64.sumOf { it.length.toLong() } + miniB64.length + 900L
        val etiquetas = a?.etiquetas ?: listOf("movimento")
        val meta = JSONObject()
            .put("t", b.inicio)
            .put("fim", b.fim)
            .put("camera", "Garagem")
            .put("titulo", a?.titulo ?: "Movimento na garagem")
            .put("descricao", a?.descricao ?: "Sem análise: ${semAnalise ?: "o Claude não respondeu"}.")
            .put("etiquetas", JSONArray(etiquetas))
            .put("analise", if (a != null) "claude" else "sem")
            .put("fotos", fotos.size)
            .put("fotos_t", JSONArray(tempos))
            .put("melhor", b.melhor.coerceIn(0, fotos.size - 1))
            .put("mini", miniB64)
            .put("bytes", bytes)
        if (portaoTexto.isNotBlank() && System.currentTimeMillis() - portaoEm < 120_000) meta.put("portao", portaoTexto)
        if (a != null) meta.put("custo", a.custo).put("modelo", a.modelo.chave).put("certeza", a.certeza).put("onde", a.onde)
        if (a != null && a.saiu.isNotEmpty()) meta.put("saiu", JSONArray(a.saiu))
        // para comparar depois com o mesmo contexto (o portão e o BYD na hora)
        meta.put("contexto", contexto)
        // as fotos antes: o evento nunca aponta para fotos que não existem
        banco.put("fotos/$id", JSONArray(fotosB64).toString())
        banco.put("eventos/$id", meta.toString())
        Visao.nuvem = ""
        indice.adicionar(Indice.Item(b.inicio, bytes, etiquetas, meta.optString("titulo"), meta.optString("descricao")))
        contas.somar("c_eventos_dia")
        Visao.ultimoEvento = SimpleDateFormat("HH:mm", ptBR).format(Date(b.inicio)) + " " + meta.optString("titulo")
        resumoPendente = true
        try {
            avisar(id, meta, etiquetas, mini, a)
        } catch (e: Exception) { }
    }

    // ---------- os avisos no celular ----------

    private fun prefsAvisos(): Map<String, Boolean> {
        avisos?.let { (t, m) -> if (System.currentTimeMillis() - t < 5 * 60_000L) return m }
        val m = HashMap(Regras.AVISOS_PADRAO)
        try {
            banco.get("ajustes/avisos")?.let { txt ->
                val o = JSONObject(txt)
                for (k in o.keys()) if (o.opt(k) is Boolean) m[k] = o.getBoolean(k)
            }
        } catch (e: Exception) { }
        avisos = System.currentTimeMillis() to m
        return m
    }

    private fun avisar(id: String, meta: JSONObject, etiquetas: List<String>, mini: ByteArray, a: Analise?) {
        val t = meta.optLong("t")
        val hora = Calendar.getInstance().apply { timeInMillis = t }.get(Calendar.HOUR_OF_DAY)
        // v15: a moto ou o BYD saindo de madrugada avisa sempre (e entra no lugar do aviso de que o portão abriu)
        val saida = a?.let { Regras.saida(it.saiu, it.certeza) }?.takeIf { escolhaPortao().let { p -> p.madrugada && p.naJanela(hora) } }
        if (saida == null && !Regras.deveAvisar(etiquetas, prefsAvisos(), hora)) return
        val quando = SimpleDateFormat("HH:mm", ptBR).format(Date(t))
        val base = JSONObject()
            .put("titulo", saida ?: meta.optString("titulo"))
            .put("texto", "$quando · Garagem · " + meta.optString("descricao").take(110))
            .put("id", id)
        if (saida != null) base.put("tag", "madrugada")
        mandarAviso(base, mini)
    }

    /** Manda o aviso a todos os celulares inscritos, com a [foto] bem pequena quando cabe. */
    private fun mandarAviso(base: JSONObject, foto: ByteArray?) {
        val txt = banco.get("push/inscricoes") ?: return
        val inscricoes = JSONObject(txt)
        if (inscricoes.length() == 0) return
        val chaves = aj.chavesPush()
        val comFoto = foto?.let { imagemDoAviso(it) }?.let { JSONObject(base.toString()).put("img", it) }
        val mensagem = (comFoto?.toString()?.takeIf { it.toByteArray().size <= MAX_AVISO } ?: base.toString()).toByteArray()
        for (k in inscricoes.keys()) {
            val s = inscricoes.optJSONObject(k) ?: continue
            val endpoint = s.optString("endpoint")
            val p256dh = s.optString("p256dh")
            val auth = s.optString("auth")
            if (!endpoint.startsWith("https://") || p256dh.isBlank() || auth.isBlank()) continue
            val codigo = try {
                enviarAviso(endpoint, p256dh, auth, mensagem, chaves)
            } catch (e: Exception) {
                0
            }
            // a inscrição venceu (ou foi feita com outra chave): sai da lista; o site se inscreve de novo ao abrir
            if (codigo == 404 || codigo == 410 || codigo == 403) {
                try {
                    banco.apagar("push/inscricoes/$k")
                } catch (e: Exception) { }
            }
        }
    }

    private fun enviarAviso(endpoint: String, p256dh: String, auth: String, mensagem: ByteArray, chaves: WebPush.Chaves): Int {
        val corpo = WebPush.cifrar(mensagem, p256dh, auth)
        val jwt = WebPush.jwt(WebPush.origem(endpoint), Ajustes.SITE, System.currentTimeMillis() / 1000L + 12 * 3600L, chaves)
        val req = Request.Builder().url(endpoint)
            .header("TTL", "86400")
            .header("Urgency", "high")
            .header("Content-Encoding", "aes128gcm")
            .header("Authorization", WebPush.autorizacao(jwt, chaves))
            .post(corpo.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        http.newCall(req).execute().use { return it.code }
    }

    /** A miniatura do aviso cabe no limite de 4 KB do Web Push: bem pequena (base64), ou nada. */
    private fun imagemDoAviso(mini: ByteArray): String? {
        val b = BitmapFactory.decodeByteArray(mini, 0, mini.size) ?: return null
        try {
            for ((lado, q) in listOf(132 to 55, 120 to 45, 108 to 38, 96 to 32)) {
                // [lado] = o lado do quadrado com a mesma área: a foto inteira, na proporção da câmera
                val escala = lado / Math.sqrt(b.width.toDouble() * b.height)
                val p = Bitmap.createScaledBitmap(b, (b.width * escala).toInt().coerceAtLeast(2), (b.height * escala).toInt().coerceAtLeast(2), true)
                val j = jpegDe(p, q)
                if (p !== b) p.recycle()
                if (j.size <= MAX_FOTO_AVISO) return Base64.getEncoder().encodeToString(j)
            }
            return null
        } finally {
            b.recycle()
        }
    }

    // ---------- o portão: esquecido aberto e aberto de madrugada (v15) ----------

    /** As escolhas do site, relidas a cada 5 min (ou na hora, quando ele muda algo); sem internet, valem as últimas. */
    private fun escolhaPortao(): RegraPortao.Ajuste {
        ajustePortao?.let { (t, a) -> if (System.currentTimeMillis() - t < 5 * 60_000L) return a }
        try {
            aj.p.edit().putString("escolha_portao", banco.get("ajustes/portao") ?: "{}").apply()
        } catch (e: Exception) { }
        return RegraPortao.Ajuste.ler(aj.p.getString("escolha_portao", "{}")).also { ajustePortao = System.currentTimeMillis() to it }
    }

    /** O portão (ou a ligação com ele) mudou, ou passou um minuto. */
    private fun olharPortao() {
        try {
            portaoExec.execute {
                try {
                    passoPortao()
                } catch (e: Exception) { }
            }
        } catch (e: Exception) { }
    }

    private fun passoPortao() {
        val ajuste = escolhaPortao()
        val agora = System.currentTimeMillis()
        val hora = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        madrugada = ajuste.madrugada && ajuste.naJanela(hora)
        if (!aj.portaoPronto) return
        if (!portao.temDireto()) {
            // pela nuvem cada leitura conta na cota do mês: bem espaçado
            val cada = Cota.vigia(aj.tuyaUsadas, madrugada)
            if (cada == null || agora - portaoNuvemEm < cada - 5_000L) {
                publicarPortao()
                return
            }
            portaoNuvemEm = agora
        }
        lerPortao()
        val aberto = when (portaoPos) {
            Portao.Pos.FECHADO -> false
            Portao.Pos.ABERTO, Portao.Pos.ANDANDO -> true
            Portao.Pos.DESCONHECIDO -> null
        }
        val antes = regra.guardar()
        val avisos = regra.passo(agora, aberto, hora, ajuste)
        regra.guardar().let { if (it != antes) aj.p.edit().putString("regra_portao", it).apply() }
        publicarPortao()
        for (a in avisos) avisarPortao(a)
    }

    private fun avisarPortao(a: RegraPortao.Aviso) {
        val hh = SimpleDateFormat("HH:mm", ptBR)
        val agora = hh.format(Date())
        val o = JSONObject().put("rota", "portao").put("tag", "portao")
        when (a) {
            is RegraPortao.Aviso.Esquecido -> o.put("titulo", "Portão aberto há ${RegraPortao.tempo(a.minutos)}")
                .put("texto", "Aberto desde as ${hh.format(Date(regra.abertoDesde))}. Toque para ver a garagem e fechar.")
            is RegraPortao.Aviso.Fechou -> o.put("titulo", "Portão fechado às $agora")
                .put("texto", "Ficou aberto ${RegraPortao.tempo(a.minutos)}.").put("quieto", true)
            RegraPortao.Aviso.Abriu -> o.put("titulo", "O portão abriu às $agora")
                .put("texto", "Se não foi você, toque para ver a garagem agora.").put("tag", "madrugada")
        }
        val foto = if (a is RegraPortao.Aviso.Fechou) null else try { fotoDeAgora() } catch (e: Exception) { null }
        for (vez in 1..3) {
            try {
                mandarAviso(o, foto)
                return
            } catch (e: Exception) {
                Visao.nuvem = motivo(e)
                dormir(5_000L * vez)
            }
        }
    }

    /** O portão no status do site. */
    private fun camposPortao(o: JSONObject): JSONObject {
        if (portaoTexto.isNotBlank()) o.put("portao", portaoTexto).put("portao_t", portaoEm)
        return o.put("portao_desde", regra.abertoDesde).put("portao_quieto", regra.quieto)
            .put("portao_via", if (portao.temDireto()) "casa" else "nuvem").put("portao_ligacao", Direto.texto(portao.temDireto()))
            .put("tuya_mes", aj.tuyaUsadas)
    }

    /** Mudou: o site mostra na hora, sem esperar o status do minuto. */
    private fun publicarPortao() {
        val chave = listOf(portaoTexto, regra.abertoDesde, regra.quieto, portao.temDireto()).joinToString("|")
        if (chave == portaoPublicado) return
        banco.patch("status", camposPortao(JSONObject()).toString())
        portaoPublicado = chave
    }

    /** O site pediu para fechar o portão, ou para não avisar mais desta vez. */
    private fun pedidoDoPortao(p: JSONObject) {
        val id = p.optString("id").take(40)
        fun responder(ok: Boolean, texto: String, fim: Boolean = true) {
            banco.put(
                "portao_resposta",
                JSONObject().put("id", id).put("ok", ok).put("texto", texto).put("fim", fim).put("t", System.currentTimeMillis()).toString(),
            )
        }
        try {
            val idade = System.currentTimeMillis() - p.optLong("t", 0L)
            when {
                // um pedido que ficou parado (o Fire Stick estava sem internet) nunca mexe no portão depois
                idade !in -60_000L..30_000L -> responder(false, "O pedido demorou a chegar ao Fire Stick e não vale mais. Toque de novo.")
                p.optString("acao") == "calar" -> {
                    regra.calar()
                    aj.p.edit().putString("regra_portao", regra.guardar()).apply()
                    publicarPortao()
                    responder(true, "Combinado: sem avisos até o portão fechar.")
                }
                p.optString("acao") == "fechar" -> fecharPortao { ok, texto, fim -> responder(ok, texto, fim) }
                else -> responder(false, "Não entendi o pedido.")
            }
        } catch (e: Exception) {
            Visao.nuvem = motivo(e)
        } finally {
            try {
                banco.apagar("pedidos/portao")
            } catch (e: Exception) { }
        }
    }

    private fun fecharPortao(responder: (Boolean, String, Boolean) -> Unit) {
        val aberto = regra.abertoDesde
        if (aberto != 0L && System.currentTimeMillis() - aberto < ABRINDO_MS) {
            responder(false, "O portão acabou de abrir. Espere ele parar e toque de novo.", true)
            return
        }
        val (ok, texto) = portao.fechar()
        if (!ok || !texto.startsWith("Fechando")) {
            responder(ok, texto, true)
            passoPortao()
            return
        }
        aj.anotar("Fechado pelo celular")
        responder(true, texto, false)
        // só vale como fechado quando o sensor disser
        val ate = System.currentTimeMillis() + 45_000L
        while (System.currentTimeMillis() < ate) {
            dormir(if (portao.temDireto()) 500L else 5_000L)
            if (portao.ler().pos == Portao.Pos.FECHADO) {
                responder(true, "Portão fechado.", true)
                portaoNuvemEm = 0L
                passoPortao()
                return
            }
        }
        responder(false, "Mandei fechar, mas o sensor não confirmou. Confira pela câmera.", true)
    }

    // ---------- o que o site pede (ouvindo o banco) ----------

    private fun ouvir() {
        var espera = 3_000L
        while (ligado) {
            if (!aj.carroPronto) {
                dormir(30_000)
                continue
            }
            try {
                val c = banco.ouvir(httpFluxo, "pedidos")
                chamada = c
                c.execute().use { r ->
                    if (!r.isSuccessful) throw Firebase.Erro(Firebase.motivo(r.code, r.body?.string().orEmpty()))
                    espera = 3_000L
                    val fonte = r.body?.source() ?: return@use
                    var parar = false
                    val leitor = LeitorSse { tipo, _ ->
                        when (tipo) {
                            "put", "patch" -> lerPedidos()
                            "auth_revoked", "cancel" -> parar = true
                        }
                    }
                    while (ligado && !parar) {
                        val l = fonte.readUtf8Line() ?: break
                        leitor.linha(l)
                    }
                }
            } catch (e: Exception) {
                if (!ligado) break
                if (e is Firebase.Erro) Visao.nuvem = e.motivo
            }
            chamada = null
            dormir(espera)
            espera = (espera * 2).coerceAtMost(60_000L)
        }
    }

    private fun dormir(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) { }
    }

    private fun lerPedidos() {
        val txt = try {
            banco.get("pedidos")
        } catch (e: Exception) {
            null
        } ?: return
        val o = try {
            JSONObject(txt)
        } catch (e: Exception) {
            return
        }
        // a foto de agora: o site grava a hora do servidor a cada 15 s enquanto está aberto
        val agora = o.optLong("agora", 0L)
        if (agora != 0L && agora != agoraValor) {
            agoraValor = agora
            val tv = System.currentTimeMillis()
            if (kotlin.math.abs(tv - agora) < 120_000L) {
                agoraPedidoEm = tv
                if (aj.portaoPronto && tv - portaoEm > 60_000L) {
                    try {
                        portaoExec.execute {
                            try {
                                lerPortao()
                                publicarPortao()
                            } catch (e: Exception) { }
                        }
                    } catch (e: Exception) { }
                }
            }
        }
        // v11: algo mudou nos Ajustes do site (os avisos, quem olha as fotos, os veículos da casa): vale na hora
        val mudou = o.optLong("ajustes", 0L)
        if (mudou != 0L && mudou != ajustesValor) {
            ajustesValor = mudou
            avisos = null
            escolhido = null
            ajustePortao = null
            olharPortao()
            veiculos.mudou = true
            try {
                perguntas.execute { veiculos.referencia() }
            } catch (e: Exception) { }
        }
        // v15: fechar o portão, ou calar os avisos dele (na fila do portão: não espera as perguntas ao Claude)
        o.optJSONObject("portao")?.let { p ->
            val pedido = "portao ${p.optString("id")}"
            if (p.optString("id").isNotBlank() && comecar(pedido)) fazer(pedido, portaoExec) { pedidoDoPortao(p) }
        }
        o.optJSONObject("comparar")?.let { cs ->
            for (id in cs.keys()) {
                // com a hora do pedido: o mesmo pedido não repete, mas dá para comparar o mesmo evento outra vez
                val pedido = "comparar $id ${cs.opt(id)}"
                if (!id.matches(ID_EVENTO) || !comecar(pedido)) continue
                fazer(pedido) { comparar(id) }
            }
        }
        val ps = o.optJSONObject("perguntas") ?: return
        for (id in ps.keys()) {
            val p = ps.optJSONObject(id) ?: continue
            if (!comecar(id)) continue
            fazer(id) { responder(id, p) }
        }
    }

    /** false = este pedido já está sendo feito (ou já foi: o banco avisa mais de uma vez). */
    private fun comecar(pedido: String): Boolean = synchronized(emAndamento) { pedido !in feitas && emAndamento.add(pedido) }

    private fun fazer(pedido: String, fila: ExecutorService = perguntas, trabalho: () -> Unit) {
        try {
            fila.execute {
                try {
                    trabalho()
                } finally {
                    synchronized(emAndamento) {
                        emAndamento.remove(pedido)
                        feitas.addLast(pedido)
                        while (feitas.size > 100) feitas.removeFirst()
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(emAndamento) { emAndamento.remove(pedido) }
        }
    }

    private fun responder(id: String, p: JSONObject) {
        val texto = p.optString("texto").trim().take(500)
        val evento = p.optString("evento").takeIf { it.matches(ID_EVENTO) }
        val salvo = JSONObject().put("texto", texto).put("t", p.optLong("t", System.currentTimeMillis()))
        if (evento != null) salvo.put("evento", evento)
        try {
            when {
                texto.isBlank() -> salvo.put("resposta", "A pergunta chegou vazia.")
                aj.claudeChave.isBlank() -> salvo.put("resposta", "Falta colocar a chave do Claude na TV: aperte ≡ no controle para abrir Configurar.")
                contas.int("c_perguntas_hora") >= MAX_PERGUNTAS_HORA -> salvo.put("resposta", "Muitas perguntas nesta hora: espere um pouco.")
                else -> {
                    val r = perguntarAoClaude(texto, evento)
                    salvo.put("resposta", r.first)
                    if (r.second.isNotEmpty()) salvo.put("eventos", JSONArray(r.second))
                }
            }
        } catch (e: Exception) {
            salvo.put("resposta", "Não consegui responder agora: ${motivo(e)}.").put("erro", true)
        }
        salvo.put("t_resposta", System.currentTimeMillis())
        try {
            banco.put("perguntas/$id", salvo.toString())
            banco.apagar("pedidos/perguntas/$id")
        } catch (e: Exception) {
            Visao.nuvem = motivo(e)
        }
    }

    private fun perguntarAoClaude(pergunta: String, evento: String?): Pair<String, List<String>> {
        sincronizar(10 * 60_000L)
        val agora = System.currentTimeMillis()
        val dia = SimpleDateFormat("EEE dd/MM HH:mm", ptBR)
        val historico = indice.entre(agora - 7 * DIA_MS, agora).asReversed().take(250)
        val linhas = if (historico.isEmpty()) "(nenhum evento nos últimos 7 dias)" else historico.joinToString("\n") {
            "${it.id} | ${dia.format(Date(it.id))} | ${it.titulo} | ${it.etiquetas.joinToString(", ")} | ${it.descricao}"
        }
        val conteudo = JSONArray()
        if (evento != null) {
            try {
                banco.get("fotos/$evento")?.let { txt ->
                    val a = JSONArray(txt)
                    conteudo.put(Claude.texto("Fotos do evento $evento (${dia.format(Date(evento.toLong()))}), sobre o qual é a pergunta:"))
                    for (i in 0 until minOf(3, a.length())) conteudo.put(Claude.imagem(Base64.getDecoder().decode(a.getString(i))))
                }
            } catch (e: Exception) { }
        }
        fotoDeAgora()?.let {
            conteudo.put(Claude.texto("Foto de agora da câmera (${dia.format(Date(agora))}):"))
            conteudo.put(Claude.imagem(it))
        }
        val byd = try {
            if (aj.carroPronto) carro.ler()?.let { textoCarro(it) + ".\n\n" } else null
        } catch (e: Exception) {
            null
        }.orEmpty()
        conteudo.put(
            Claude.texto(
                byd + "Histórico dos últimos 7 dias (id | quando | título | etiquetas | descrição), do mais novo para o mais velho:\n" +
                    "$linhas\n\nAgora: ${dia.format(Date(agora))}.\nPergunta: $pergunta",
            ),
        )
        val e = escolha()
        val modelo = if (e.modo == "sonnet" && sonnetLiberado(e.teto)) Modelo.SONNET else Modelo.HAIKU
        contas.somar("c_perguntas_hora")
        val r = claude.pedir(modelo, SISTEMA_PERGUNTA + "\n" + veiculos.referencia().texto(), conteudo, MAX_TOKENS, ESQUEMA_PERGUNTA) { contas.custo(modelo, it) }
        contas.somar("c_analises_dia")
        contas.somar("c_analises_mes")
        val f = r.json
        val resposta = f?.optString("resposta")?.trim().orEmpty().ifBlank { "Não consegui responder." }
        val ids = ArrayList<String>()
        f?.optJSONArray("eventos")?.let { for (i in 0 until it.length()) it.optString(i).trim().takeIf { s -> s.matches(ID_EVENTO) }?.let { s -> ids += s } }
        val existentes = indice.todos().map { it.id.toString() }.toSet()
        return resposta to ids.filter { it in existentes }.distinct().take(4)
    }

    /** Tira da lista local o que o site apagou (lê só as chaves dos eventos). */
    private fun sincronizar(intervalo: Long) {
        val agora = System.currentTimeMillis()
        if (agora - ultimaSincronia < intervalo) return
        ultimaSincronia = agora
        try {
            val txt = banco.get("eventos", "&shallow=true")
            val ids = HashSet<Long>()
            if (txt != null) JSONObject(txt).keys().forEach { k -> k.toLongOrNull()?.let { ids += it } }
            indice.manterSo(ids)
        } catch (e: Exception) { }
    }

    // ---------- de minuto em minuto (chamado pelo serviço) ----------

    fun minuto() {
        if (!aj.carroPronto) return
        val agora = System.currentTimeMillis()
        olharPortao()
        try {
            estadoExec.execute {
                try {
                    status()
                } catch (e: Exception) {
                    Visao.nuvem = motivo(e)
                }
            }
            // v11: a foto dos veículos da casa pronta antes do primeiro movimento
            if (aj.claudeChave.isNotBlank() && agora - veiculosEm > 10 * 60_000L) {
                veiculosEm = agora
                perguntas.execute { veiculos.referencia() }
            }
            if (resumoPendente && agora - ultimoResumo > 20 * 60_000L) {
                resumoPendente = false
                ultimoResumo = agora
                trabalho.execute {
                    try {
                        resumo()
                    } catch (e: Exception) { }
                }
            }
            if (agora - ultimaLimpeza > 3_600_000L) {
                ultimaLimpeza = agora
                trabalho.execute {
                    try {
                        limpar()
                    } catch (e: Exception) { }
                }
            }
        } catch (e: Exception) { }
    }

    private fun status() {
        val chaves = aj.chavesPush()
        if (aj.p.getString("push_publicada", "") != chaves.publica) {
            banco.put("push/chave", JSONObject.quote(chaves.publica))
            aj.p.edit().putString("push_publicada", chaves.publica).apply()
        }
        val versao = try {
            PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))
        } catch (e: Exception) {
            0L
        }
        val o = JSONObject()
            .put("vigia", System.currentTimeMillis())
            .put("versao", versao)
            .put("ligado", aj.olhoLigado)
            .put("camera", Visao.estado)
            .put("vendo", Visao.vendo)
            .put("qps", Math.round(Visao.quadrosPorSegundo * 10f) / 10.0)
            .put("motor", Visao.motor)
            .put("atraso", Visao.atrasoMs)
            .put("claude", when {
                aj.claudeChave.isBlank() -> "falta a chave"
                Visao.claude.isNotBlank() -> Visao.claude
                else -> "ok"
            })
            .put("analises_hoje", contas.int("c_analises_dia"))
            .put("custo_hoje", contas.float("c_custo_dia").toDouble())
            .put("analises_mes", contas.int("c_analises_mes"))
            .put("custo_mes", contas.float("c_custo_mes").toDouble())
            .put("eventos_hoje", contas.int("c_eventos_dia"))
            .put("descartados_hoje", contas.int("c_descartados_dia"))
            .put("armazenamento", indice.total())
            .put("eventos", indice.quantos())
            .put("pausas_24h", Diario.pausasDesde(aj, System.currentTimeMillis() - DIA_MS))
            .put("ultimo_movimento", Visao.ultimoMovimento)
        camposPortao(o)
        // v11: quem olha as fotos e o que dá para estimar com o uso de verdade
        val e = escolha()
        o.put("modo", e.modo).put("teto_sonnet", e.teto).put("sonnet_mes", contas.float("c_sonnet_custo").toDouble()).put("sonnet_erro", sonnetErro)
            .put("movimentos_hoje", contas.int("c_mov_dia")).put("duvidas_mes", contas.int("c_duvidas_mes")).put("haiku_n", contas.int("c_haiku_n"))
        for (m in Modelo.values()) contas.media(m)?.let { o.put("${m.chave}_media", it) }
        Regras.ritmo(aj.p.getString("c_historico", "").orEmpty())?.let { o.put("ritmo", it) }
        banco.patch("status", o.toString())
        Visao.nuvem = ""
    }

    private fun resumo() {
        if (aj.claudeChave.isBlank()) return
        val c = Calendar.getInstance()
        val agora = c.timeInMillis
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        val hoje = indice.entre(c.timeInMillis, agora)
        if (hoje.isEmpty()) return
        val hh = SimpleDateFormat("HH:mm", ptBR)
        val linhas = hoje.joinToString("\n") { "${hh.format(Date(it.id))} — ${it.titulo} (${it.etiquetas.joinToString(", ")}) — ${it.descricao}" }
        val r = claude.pedir(
            Modelo.HAIKU,
            SISTEMA_RESUMO,
            JSONArray().put(Claude.texto("Eventos de hoje, ${SimpleDateFormat("EEEE, dd/MM", ptBR).format(Date(agora))}:\n$linhas\n\nAgora são ${hh.format(Date(agora))}.")),
            600,
            pensar = false,
            custou = { contas.custo(Modelo.HAIKU, it) },
        )
        if (r.texto.isBlank()) return
        val dia = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(agora))
        banco.put("resumo/$dia", JSONObject().put("texto", r.texto.take(600)).put("t", agora).put("eventos", hoje.size).toString())
    }

    /** Uma vez por hora: o que passou de 30 dias (ou do espaço) sai do banco; e as perguntas e resumos velhos. */
    private fun limpar() {
        sincronizar(0)
        val agora = System.currentTimeMillis()
        val fora = indice.paraApagar(agora - RETENCAO_DIAS * DIA_MS, LIMITE_BYTES, ALVO_BYTES)
        for (lote in fora.chunked(100)) {
            val o = JSONObject()
            for (id in lote) {
                o.put("eventos/$id", JSONObject.NULL)
                o.put("fotos/$id", JSONObject.NULL)
            }
            banco.patch("", o.toString())
            indice.remover(lote)
        }
        try {
            val corte = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(agora - RETENCAO_DIAS * DIA_MS))
            banco.get("resumo", "&shallow=true")?.let { txt ->
                val o = JSONObject()
                JSONObject(txt).keys().forEach { k -> if (k < corte) o.put("resumo/$k", JSONObject.NULL) }
                if (o.length() > 0) banco.patch("", o.toString())
            }
            banco.get("perguntas", "&shallow=true")?.let { txt ->
                val ks = JSONObject(txt).keys().asSequence().toList().sorted()
                if (ks.size > MAX_PERGUNTAS_GUARDADAS) {
                    val o = JSONObject()
                    ks.take(ks.size - MAX_PERGUNTAS_GUARDADAS).forEach { o.put("perguntas/$it", JSONObject.NULL) }
                    banco.patch("", o.toString())
                }
            }
        } catch (e: Exception) { }
    }

    // ---------- contas (o uso do Claude por hora, dia e mês) ----------

    private inner class Contas {
        private fun hoje() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        private fun ontem() = SimpleDateFormat("yyyyMMdd", Locale.US).format(Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -1) }.time)
        private fun estaHora() = SimpleDateFormat("yyyyMMddHH", Locale.US).format(Date())

        private fun virar() {
            val p = aj.p
            val e = p.edit()
            val d = hoje()
            val antes = p.getString("c_dia", "").orEmpty()
            if (antes != d) {
                // v11: só dias inteiros entram no ritmo (o app já contava quando o dia começou)
                if (p.getBoolean("c_dia_inteiro", false)) {
                    e.putString("c_historico", Regras.guardarDia(p.getString("c_historico", "").orEmpty(), p.getInt("c_mov_dia", 0)))
                }
                e.putBoolean("c_dia_inteiro", antes == ontem()).putInt("c_mov_dia", 0)
                e.putString("c_dia", d).putInt("c_analises_dia", 0).putFloat("c_custo_dia", 0f).putInt("c_eventos_dia", 0).putInt("c_descartados_dia", 0)
            }
            if (p.getString("c_mes", "") != d.substring(0, 6)) {
                e.putString("c_mes", d.substring(0, 6)).putInt("c_analises_mes", 0).putFloat("c_custo_mes", 0f)
                    .putFloat("c_sonnet_custo", 0f).putInt("c_duvidas_mes", 0)
                for (m in Modelo.values()) e.putInt("c_${m.chave}_n", 0).putFloat("c_${m.chave}_soma", 0f)
            }
            val h = estaHora()
            if (p.getString("c_hora", "") != h) {
                e.putString("c_hora", h).putInt("c_analises_hora", 0).putInt("c_sem_hora", 0).putInt("c_perguntas_hora", 0)
            }
            e.apply()
        }

        @Synchronized
        fun somar(chave: String) {
            virar()
            aj.p.edit().putInt(chave, aj.p.getInt(chave, 0) + 1).apply()
        }

        /** Tudo o que se gasta com o Claude; o do Sonnet também conta para o teto dele. */
        @Synchronized
        fun custo(modelo: Modelo, v: Double) {
            virar()
            val e = aj.p.edit()
                .putFloat("c_custo_dia", aj.p.getFloat("c_custo_dia", 0f) + v.toFloat())
                .putFloat("c_custo_mes", aj.p.getFloat("c_custo_mes", 0f) + v.toFloat())
            if (modelo == Modelo.SONNET) e.putFloat("c_sonnet_custo", aj.p.getFloat("c_sonnet_custo", 0f) + v.toFloat())
            e.apply()
        }

        /** v11: uma análise de fotos feita: entra nas contagens e na média de custo de cada modelo. */
        @Synchronized
        fun analise(modelo: Modelo, v: Double) {
            somar("c_analises_dia")
            somar("c_analises_mes")
            somar("c_${modelo.chave}_n")
            aj.p.edit().putFloat("c_${modelo.chave}_soma", aj.p.getFloat("c_${modelo.chave}_soma", 0f) + v.toFloat()).apply()
        }

        /** O custo médio de uma análise com [modelo] neste mês; null = ainda não houve. */
        @Synchronized
        fun media(modelo: Modelo): Double? {
            virar()
            val n = aj.p.getInt("c_${modelo.chave}_n", 0)
            return if (n == 0) null else aj.p.getFloat("c_${modelo.chave}_soma", 0f).toDouble() / n
        }

        @Synchronized
        fun int(chave: String): Int {
            virar()
            return aj.p.getInt(chave, 0)
        }

        @Synchronized
        fun float(chave: String): Float {
            virar()
            return aj.p.getFloat(chave, 0f)
        }
    }

    companion object {
        private const val MINI_L = 256
        private const val DIA_MS = 24 * 3_600_000L
        private const val RETENCAO_DIAS = 30L
        /** O plano grátis do banco tem 1 GB: passando de 750 MB, apaga os mais velhos até 650 MB. */
        private const val LIMITE_BYTES = 750L * 1024 * 1024
        private const val ALVO_BYTES = 650L * 1024 * 1024
        private const val MAX_ANALISES_HORA = 40
        private const val MAX_SEM_ANALISE_HORA = 6
        private const val MAX_PERGUNTAS_HORA = 30
        private const val MAX_PERGUNTAS_GUARDADAS = 200
        /** O Web Push aceita até 4096 bytes cifrados: a mensagem fica abaixo de 3900, a foto abaixo de 2600. */
        private const val MAX_AVISO = 3_900
        private const val MAX_FOTO_AVISO = 2_600

        /** v11: a resposta e o que o Claude pensa antes dela (só se paga o que usar). */
        private const val MAX_TOKENS = 3_000
        /** Quem olha as fotos: só o Haiku; o Haiku e, na dúvida, o Sonnet; ou o Sonnet em tudo. */
        private val MODOS = listOf("haiku", "duvida", "sonnet")
        /** O teto do Sonnet no mês, em dólar (muda nos Ajustes do site); depois dele, tudo volta para o Haiku. */
        private const val TETO_SONNET = 20.0
        private val ID_EVENTO = Regex("\\d{10,16}")
        /** v15: abrindo, um comando no meio do caminho pararia o portão (ele leva uns 15 s). */
        private const val ABRINDO_MS = 20_000L

        fun jpegDe(b: Bitmap, qualidade: Int): ByteArray {
            val out = ByteArrayOutputStream(64 * 1024)
            b.compress(Bitmap.CompressFormat.JPEG, qualidade, out)
            return out.toByteArray()
        }

        fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)

        fun motivo(e: Exception): String = when (e) {
            is Firebase.Erro -> e.motivo
            is Claude.Erro -> e.motivo
            else -> e.message?.take(120) ?: e.javaClass.simpleName
        }

        /** v9: a câmera tem duas lentes (vale para os dois pedidos com foto). */
        private const val DUAS_LENTES = """A câmera tem duas lentes: cada foto traz duas imagens do mesmo instante, uma em cima da outra. A de cima é fixa; a de baixo gira sozinha para seguir quem passa, então a cena dela muda de uma foto para outra e pode sair borrada. Trate as duas como uma cena só e não fale em "imagem de cima" nem "de baixo"."""

        private const val SISTEMA_EVENTO = """Você é o vigia da câmera da garagem de uma casa no Brasil: ela mostra a garagem, o portão e um pedaço da rua. Você recebe as fotos de um mesmo movimento, em ordem de tempo, e o contexto da casa. Antes delas pode vir uma foto de referência com os veículos da casa.
$DUAS_LENTES
Compare as fotos do movimento umas com as outras: só interessa o que mudou entre elas. Descreva só o que dá para ver, sem inventar, em português do Brasil, com frases curtas. Diga o que aconteceu, sem repetir a hora nem o contexto.
Um veículo parado, igual em todas as fotos, faz parte da garagem: não é acontecimento, não vai para o título nem para as etiquetas. Só ponha a etiqueta de um veículo quando ele estiver chegando, saindo ou com alguém mexendo nele.
Interessa ao dono da casa: gente no portão ou dentro da garagem, entrega, veículo entrando, saindo ou parando no portão, animal dentro da garagem. Quem só passa na rua ou na calçada (gente, carro, moto, bicicleta, cachorro), sem parar no portão nem entrar, não interessa: onde="rua" e relevante=false.
Use "entrega" quando alguém trouxer ou deixar um pacote, envelope ou comida.
Use "nada" e relevante=false quando não houver pessoa, animal nem veículo se mexendo: só a lente girando, sombra, mudança de luz, faróis passando na rua, chuva, inseto ou teia perto da lente, folhas, imagem borrada.
Em "saiu", ponha o veículo da casa que estava na garagem e foi embora para a rua: compare a primeira foto com a última.
O título tem no máximo 5 palavras, como "Entregador com pacote", "BYD King chegou", "Pessoa no portão" ou "Gato na garagem"."""

        private const val SISTEMA_PERGUNTA = """Você responde perguntas sobre a câmera da garagem da casa do Wesley (o portão e a garagem), em português do Brasil, de forma curta e direta (até 3 frases).
$DUAS_LENTES
Use o histórico de eventos e as fotos que vierem junto. Não invente: se o histórico não mostra, diga que não há registro disso.
No histórico, "byd" é o BYD King da casa e "moto_casa" é a moto da casa; os eventos mais antigos podem chamar os dois de "carro branco" e "moto". Na lista "eventos", ponha os ids (o número do começo de cada linha do histórico) dos eventos que sustentam a resposta, no máximo 4."""

        private const val SISTEMA_RESUMO = """Resuma o dia da câmera da garagem em no máximo 2 frases curtas, em português do Brasil, citando os horários (HH:MM) do que importa: pessoas, entregas, o BYD King ("byd") ou a moto da casa ("moto_casa") saindo ou chegando, carros e motos de fora, animais. Não invente nada além da lista. Responda só com o resumo."""

        private val ESQUEMA_PERGUNTA: JSONObject
            get() = Pedido.objeto(
                "resposta" to Pedido.texto("A resposta, curta, em português do Brasil."),
                "eventos" to Pedido.lista("Ids dos eventos que sustentam a resposta (no máximo 4).", JSONObject().put("type", "string")),
            )
    }
}
