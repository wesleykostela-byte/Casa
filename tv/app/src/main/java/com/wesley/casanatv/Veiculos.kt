package com.wesley.casanatv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * v10: os veículos da casa (o BYD King e a moto). O Wesley escolhe uma foto em que os dois aparecem; aqui ela fica só com a
 * lente da garagem, o Claude diz em poucas palavras como é cada um e o resultado volta para o banco (ajustes/veiculos), onde
 * o site mostra. Cada análise leva essa foto junto: assim o carro e a moto da casa não viram "carro estranho".
 */
class Veiculos(
    app: Context,
    private val banco: Banco,
    private val claude: Claude,
    private val custou: (Double) -> Unit,
) {
    private val arquivo = File(app.filesDir, "veiculos.json")
    private var atual: Referencia? = null
    private var lido = false
    private var conferidoEm = 0L

    /** O site trocou a foto: a próxima chamada confere na hora. */
    @Volatile var mudou = false

    /** A foto e a descrição dos veículos da casa; confere no banco a cada 10 min (só a data da foto, poucos bytes). */
    @Synchronized
    fun referencia(): Referencia {
        if (!lido) {
            lido = true
            atual = try {
                if (arquivo.exists()) Referencia.ler(arquivo.readText()) else null
            } catch (e: Exception) {
                null
            }
        }
        val agora = System.currentTimeMillis()
        if (mudou || agora - conferidoEm > 10 * 60_000L) {
            mudou = false
            conferidoEm = agora
            try {
                conferir()
            } catch (e: Exception) {
                // sem internet agora: segue com a cópia daqui e tenta de novo depois
            }
        }
        return atual ?: Referencia.SEM_FOTO
    }

    private fun conferir() {
        val t = dataNoBanco()
        if (t == null) {
            // nenhuma foto escolhida ainda
            atual = null
            arquivo.delete()
            return
        }
        if (atual?.t == t && atual?.pronta == true) return
        val o = JSONObject(banco.get(CAMINHO) ?: return)
        atual = Referencia.ler(o.toString())
        if (!o.optBoolean("pronta", false) && atual != null) {
            preparar(o)
            // se o Wesley trocou a foto enquanto o Claude olhava, a nova é que vale (a próxima conferida pega)
            if (dataNoBanco() != t) {
                mudou = true
                return
            }
            banco.put(CAMINHO, o.toString())
        }
        if (o.optBoolean("pronta", false)) {
            atual = Referencia.ler(o.toString())
            arquivo.writeText(o.toString())
        }
    }

    /** Fica só a lente da garagem e o Claude descreve os dois veículos. */
    private fun preparar(o: JSONObject) {
        val garagem = lenteDaGaragem(Base64.getDecoder().decode(o.getString("foto")))
        val conteudo = JSONArray()
            .put(Claude.imagem(garagem))
            .put(Claude.texto("Descreva o carro e a moto desta foto."))
        val r = claude.pedir(Modelo.HAIKU, SISTEMA, conteudo, 2_000, Referencia.esquema(), custou = custou)
        o.put("foto", Base64.getEncoder().encodeToString(garagem))
            .put("lista", Referencia.lista(r.json ?: JSONObject()))
            .put("pronta", true)
    }

    private fun dataNoBanco(): Long? = banco.get("$CAMINHO/t")?.trim()?.toDoubleOrNull()?.toLong()

    companion object {
        const val CAMINHO = "ajustes/veiculos"

        private const val SISTEMA = """A foto é da câmera da garagem de uma casa, com os veículos dela parados: um carro (BYD King) e uma moto. Diga, para cada um, se ele aparece e como ele é, para dar para reconhecê-lo em outras fotos da mesma câmera, de dia e de noite: tipo, cor e um ou dois detalhes fáceis de ver, em até 12 palavras, em português do Brasil. Nunca escreva a placa."""

        /** A câmera de duas lentes manda as duas imagens uma em cima da outra: a de cima é a da garagem (16:9). */
        fun lenteDaGaragem(jpeg: ByteArray): ByteArray {
            val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IllegalStateException("a foto dos veículos não abriu")
            val duas = b.height > b.width * 0.8f
            val parte = if (duas) Bitmap.createBitmap(b, 0, 0, b.width, b.height / 2) else b
            // as fotos de antes da v9 saíam um pouco achatadas: aqui a lente volta para 16:9
            val certa = if (duas) Bitmap.createScaledBitmap(parte, b.width, b.width * 9 / 16, true) else parte
            try {
                return Cameras.jpegDe(certa, 82)
            } finally {
                if (certa !== parte) certa.recycle()
                if (parte !== b) parte.recycle()
                b.recycle()
            }
        }
    }
}
