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
 * - agora: a foto de agora (só enquanto o site pede); pedidos: o que o site pede (agora, perguntas);
 * - perguntas/<id>: a pergunta e a resposta; resumo/<aaaa-mm-dd>; status: como está o vigia; ajustes/avisos: o que avisar;
 * - push: a chave pública dos avisos e as inscrições dos celulares.
 * A chave do Claude, a chave privada dos avisos e as senhas nunca vão para o banco.
 */
class Cameras(private val app: Context) {
    class Jpegs(val foto: ByteArray, val mini: ByteArray)

    /** Um movimento que o vigia viu: quando começou e terminou, as fotos escolhidas (e a hora de cada) e a de nota mais alta. */
    class Bruto(val inicio: Long, val fim: Long, val fotos: List<Future<Jpegs>>, val tempos: List<Long>, val melhor: Int)

    private class Analise(val titulo: String, val descricao: String, val etiquetas: List<String>, val relevante: Boolean, val custo: Double)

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
    private val ptBR = Locale("pt", "BR")

    private val trabalho: ExecutorService = Executors.newSingleThreadExecutor()
    private val perguntas: ExecutorService = Executors.newSingleThreadExecutor()
    private val agoraExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val estadoExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val jpeg: ExecutorService = Executors.newSingleThreadExecutor()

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
    @Volatile private var portaoTexto = ""
    @Volatile private var portaoEm = 0L

    fun ligar() {
        if (ligado) return
        ligado = true
        fluxo = Thread({ ouvir() }, "cameras-pedidos").apply {
            isDaemon = true
            start()
        }
    }

    fun desligar() {
        ligado = false
        chamada?.cancel()
        fluxo?.interrupt()
        fluxo = null
        for (e in listOf(trabalho, perguntas, agoraExec, estadoExec, jpeg)) e.shutdownNow()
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
        try {
            agoraExec.execute {
                try {
                    val j = jpegDe(b, 70)
                    val o = JSONObject().put("t", System.currentTimeMillis()).put("img", b64(j)).put("w", b.width).put("h", b.height)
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

    private fun fotoDeAgora(): ByteArray? {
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
                a = analisar(fotos, contexto)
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
        guardar(b, fotos, tempos, a, semAnalise)
    }

    private fun analisar(fotos: List<Jpegs>, contexto: String): Analise {
        val conteudo = JSONArray()
        fotos.forEachIndexed { i, f ->
            conteudo.put(Claude.texto("Foto ${i + 1} de ${fotos.size}"))
            conteudo.put(Claude.imagem(f.foto))
        }
        conteudo.put(Claude.texto("$contexto\nChame a ferramenta registrar."))
        val r = claude.pedir(SISTEMA_EVENTO, conteudo, 400, FERRAMENTA_EVENTO)
        contas.somar("c_analises_hora")
        contas.somar("c_analises_dia")
        contas.somar("c_analises_mes")
        contas.custo(r.custo)
        val f = r.ferramenta ?: throw Claude.Erro("o Claude não respondeu no formato combinado")
        val etiquetas = ArrayList<String>()
        f.optJSONArray("etiquetas")?.let { for (i in 0 until it.length()) it.optString(i).trim().lowercase().takeIf { e -> e in ETIQUETAS }?.let { e -> etiquetas += e } }
        val relevante = f.optBoolean("relevante", true) && !(etiquetas.isEmpty() || etiquetas == listOf("nada"))
        return Analise(
            f.optString("titulo").trim().take(60).ifBlank { "Movimento na garagem" },
            f.optString("descricao").trim().take(400),
            etiquetas.filter { it != "nada" }.distinct(),
            relevante,
            r.custo,
        )
    }

    /** A hora, o portão e o carro, para o Claude entender a cena. */
    private fun contexto(b: Bruto): String {
        val hora = SimpleDateFormat("EEEE, dd/MM/yyyy 'às' HH:mm", ptBR).format(Date(b.inicio))
        val dur = ((b.fim - b.inicio) / 1000L).coerceAtLeast(1)
        val sb = StringBuilder("Contexto: $hora. Movimento de uns $dur s.")
        if (aj.portaoPronto) sb.append(" Portão (pelo sensor): ").append(lerPortao()).append('.')
        if (aj.carroPronto) {
            try {
                carro.ler()?.let { sb.append(" ").append(textoCarro(it)).append('.') }
            } catch (e: Exception) { }
        }
        return sb.toString()
    }

    @Synchronized
    private fun lerPortao(): String {
        val t = try {
            val i = portao.ler()
            when (i.pos) {
                Portao.Pos.FECHADO -> "fechado"
                Portao.Pos.ABERTO -> "aberto"
                Portao.Pos.ANDANDO -> "em movimento"
                Portao.Pos.DESCONHECIDO -> "sem leitura"
            }
        } catch (e: Exception) {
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

    private fun guardar(b: Bruto, fotos: List<Jpegs>, tempos: List<Long>, a: Analise?, semAnalise: String?) {
        val id = b.inicio.toString()
        val mini = fotos[b.melhor.coerceIn(0, fotos.size - 1)].mini
        val fotosB64 = fotos.map { b64(it.foto) }
        val miniB64 = b64(mini)
        val bytes = fotosB64.sumOf { it.length.toLong() } + miniB64.length + 600L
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
        if (a != null) meta.put("custo", a.custo)
        // as fotos antes: o evento nunca aponta para fotos que não existem
        banco.put("fotos/$id", JSONArray(fotosB64).toString())
        banco.put("eventos/$id", meta.toString())
        Visao.nuvem = ""
        indice.adicionar(Indice.Item(b.inicio, bytes, etiquetas, meta.optString("titulo"), meta.optString("descricao")))
        contas.somar("c_eventos_dia")
        Visao.ultimoEvento = SimpleDateFormat("HH:mm", ptBR).format(Date(b.inicio)) + " " + meta.optString("titulo")
        resumoPendente = true
        try {
            avisar(id, meta, etiquetas, mini)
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

    private fun avisar(id: String, meta: JSONObject, etiquetas: List<String>, mini: ByteArray) {
        val hora = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (!Regras.deveAvisar(etiquetas, prefsAvisos(), hora)) return
        val txt = banco.get("push/inscricoes") ?: return
        val inscricoes = JSONObject(txt)
        if (inscricoes.length() == 0) return
        val chaves = aj.chavesPush()
        val quando = SimpleDateFormat("HH:mm", ptBR).format(Date(meta.optLong("t")))
        val base = JSONObject()
            .put("titulo", meta.optString("titulo"))
            .put("texto", "$quando · Garagem · " + meta.optString("descricao").take(110))
            .put("id", id)
        val comFoto = imagemDoAviso(mini)?.let { JSONObject(base.toString()).put("img", it) }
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
                        estadoExec.execute { lerPortao() }
                    } catch (e: Exception) { }
                }
            }
        }
        val ps = o.optJSONObject("perguntas") ?: return
        for (id in ps.keys()) {
            val p = ps.optJSONObject(id) ?: continue
            synchronized(emAndamento) {
                if (id in feitas || !emAndamento.add(id)) return@synchronized null
                id
            } ?: continue
            try {
                perguntas.execute { responder(id, p) }
            } catch (e: Exception) {
                synchronized(emAndamento) { emAndamento.remove(id) }
            }
        }
    }

    private fun responder(id: String, p: JSONObject) {
        val texto = p.optString("texto").trim().take(500)
        val evento = p.optString("evento").takeIf { it.matches(Regex("\\d{10,16}")) }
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
        } finally {
            synchronized(emAndamento) {
                emAndamento.remove(id)
                feitas.addLast(id)
                while (feitas.size > 100) feitas.removeFirst()
            }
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
                    "$linhas\n\nAgora: ${dia.format(Date(agora))}.\nPergunta: $pergunta\nChame a ferramenta responder.",
            ),
        )
        val r = claude.pedir(SISTEMA_PERGUNTA, conteudo, 500, FERRAMENTA_PERGUNTA)
        contas.somar("c_perguntas_hora")
        contas.somar("c_analises_dia")
        contas.somar("c_analises_mes")
        contas.custo(r.custo)
        val f = r.ferramenta
        val resposta = f?.optString("resposta")?.trim().orEmpty().ifBlank { r.texto.ifBlank { "Não consegui responder." } }
        val ids = ArrayList<String>()
        f?.optJSONArray("eventos")?.let { for (i in 0 until it.length()) it.optString(i).trim().takeIf { s -> s.matches(Regex("\\d{10,16}")) }?.let { s -> ids += s } }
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
        try {
            estadoExec.execute {
                try {
                    status()
                } catch (e: Exception) {
                    Visao.nuvem = motivo(e)
                }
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
        if (portaoTexto.isNotBlank()) o.put("portao", portaoTexto).put("portao_t", portaoEm)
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
            SISTEMA_RESUMO,
            JSONArray().put(Claude.texto("Eventos de hoje, ${SimpleDateFormat("EEEE, dd/MM", ptBR).format(Date(agora))}:\n$linhas\n\nAgora são ${hh.format(Date(agora))}.")),
            250,
        )
        contas.custo(r.custo)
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
        private fun estaHora() = SimpleDateFormat("yyyyMMddHH", Locale.US).format(Date())

        private fun virar() {
            val p = aj.p
            val e = p.edit()
            val d = hoje()
            if (p.getString("c_dia", "") != d) {
                e.putString("c_dia", d).putInt("c_analises_dia", 0).putFloat("c_custo_dia", 0f).putInt("c_eventos_dia", 0).putInt("c_descartados_dia", 0)
            }
            if (p.getString("c_mes", "") != d.substring(0, 6)) {
                e.putString("c_mes", d.substring(0, 6)).putInt("c_analises_mes", 0).putFloat("c_custo_mes", 0f)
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

        @Synchronized
        fun custo(v: Double) {
            virar()
            aj.p.edit()
                .putFloat("c_custo_dia", aj.p.getFloat("c_custo_dia", 0f) + v.toFloat())
                .putFloat("c_custo_mes", aj.p.getFloat("c_custo_mes", 0f) + v.toFloat())
                .apply()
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

        private val ETIQUETAS = setOf("pessoa", "entrega", "carro", "byd", "moto", "bicicleta", "animal", "nada")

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

        private const val SISTEMA_EVENTO = """Você é o vigia da câmera da garagem de uma casa no Brasil: ela mostra o portão e a garagem. Você recebe as fotos de um mesmo movimento, em ordem de tempo, e o contexto da casa.
$DUAS_LENTES
Descreva só o que dá para ver nas fotos, sem inventar, em português do Brasil, com frases curtas. Diga o que aconteceu, sem repetir a hora nem o contexto.
Carros e motos parados, iguais em todas as fotos, fazem parte da garagem: só ponha a etiqueta de um veículo quando ele estiver chegando, saindo ou com alguém mexendo nele.
O carro da casa é um BYD King (sedã): use a etiqueta "byd" para ele e "carro" para qualquer outro. Siga o contexto, que diz se o BYD está em casa.
Use "entrega" quando alguém trouxer ou deixar um pacote, envelope ou comida.
Use "nada" e relevante=false quando não houver pessoa, animal nem veículo em movimento: só a lente girando, sombra, mudança de luz, faróis passando na rua, chuva, inseto ou teia perto da lente, folhas, imagem borrada.
O título tem no máximo 5 palavras, como "Entregador com pacote", "BYD King chegou", "Pessoa no portão" ou "Gato na garagem"."""

        private const val SISTEMA_PERGUNTA = """Você responde perguntas sobre a câmera da garagem da casa do Wesley (o portão e a garagem), em português do Brasil, de forma curta e direta (até 3 frases).
$DUAS_LENTES
Use o histórico de eventos e as fotos que vierem junto. Não invente: se o histórico não mostra, diga que não há registro disso.
O carro da casa é um BYD King. Na lista "eventos", ponha os ids (o número do começo de cada linha do histórico) dos eventos que sustentam a resposta, no máximo 4."""

        private const val SISTEMA_RESUMO = """Resuma o dia da câmera da garagem em no máximo 2 frases curtas, em português do Brasil, citando os horários (HH:MM) do que importa: pessoas, entregas, o BYD King saindo ou chegando, carros estranhos, animais. Não invente nada além da lista. Responda só com o resumo."""

        private val FERRAMENTA_EVENTO: JSONObject
            get() = JSONObject(
                """{"name":"registrar","description":"Registra o que aconteceu neste movimento da câmera.",
"input_schema":{"type":"object","properties":{
"titulo":{"type":"string","description":"No máximo 5 palavras."},
"descricao":{"type":"string","description":"1 ou 2 frases curtas sobre o que aconteceu."},
"etiquetas":{"type":"array","items":{"type":"string","enum":["pessoa","entrega","carro","byd","moto","bicicleta","animal","nada"]}},
"relevante":{"type":"boolean","description":"false quando não há pessoa, animal nem veículo."}},
"required":["titulo","descricao","etiquetas","relevante"]}}""",
            )

        private val FERRAMENTA_PERGUNTA: JSONObject
            get() = JSONObject(
                """{"name":"responder","description":"Responde a pergunta sobre a câmera.",
"input_schema":{"type":"object","properties":{
"resposta":{"type":"string","description":"A resposta, curta, em português do Brasil."},
"eventos":{"type":"array","items":{"type":"string"},"description":"Ids dos eventos que sustentam a resposta (no máximo 4)."}},
"required":["resposta","eventos"]}}""",
            )
    }
}
