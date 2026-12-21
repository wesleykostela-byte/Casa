package com.wesley.casanatv

import java.net.URLDecoder

/** A página de configuração que o celular abre (servida pela própria TV, na rede de casa). */
object Pagina {
    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    private const val ESTILO = """
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
body{margin:0;background:#0D1117;color:#E8EDF4;font-family:system-ui,-apple-system,Roboto,sans-serif;font-size:16px}
main{max-width:560px;margin:0 auto;padding:20px 16px 48px}
h1{font-size:26px;margin:8px 0 4px}
h2{font-size:18px;margin:28px 0 8px;color:#A9DBFF}
p{color:#9AA6B6;line-height:1.45;margin:6px 0}
label{display:block;margin:14px 0 6px;color:#C9D2DE;font-weight:600}
input,select,textarea{box-sizing:border-box;width:100%;padding:12px;border-radius:10px;border:1px solid #3A4554;background:#161C24;color:#E8EDF4;font-size:16px}
textarea{min-height:120px;font-family:ui-monospace,monospace;font-size:14px}
.ok{color:#8FE3B0}.falha{color:#FFB27A}
.guardado{font-weight:400;color:#8C98A8;font-size:14px}
button{margin-top:24px;width:100%;padding:16px;border:none;border-radius:12px;background:#4FB3FF;color:#0D1117;font-size:18px;font-weight:700}
.linha{padding:10px 0;border-bottom:1px solid #222B37}
.caixa{display:flex;gap:12px;align-items:center;font-weight:600;margin-top:18px}
.caixa input{width:22px;height:22px;flex:none}
a.botao{display:block;margin-top:18px;padding:15px;border-radius:12px;background:#263243;color:#A9DBFF;font-weight:700;text-align:center;text-decoration:none}
</style>"""

    fun mensagem(titulo: String, texto: String): String =
        "<!doctype html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\"><title>${esc(titulo)}</title>$ESTILO</head><body><main>" +
            "<h1>${esc(titulo)}</h1><p>${esc(texto)}</p></main></body></html>"

    private fun guardado(tem: Boolean) = if (tem) " <span class=\"guardado\">(já guardado: deixe vazio para manter)</span>" else ""

    fun formulario(aj: Ajustes, codigo: String): String {
        val regioes = Ajustes.REGIOES.joinToString("") { (nome, url) ->
            "<option value=\"${esc(url)}\"${if (url == aj.tuyaUrl) " selected" else ""}>${esc(nome)}</option>"
        }
        val qual = { v: String, nome: String -> "<option value=\"$v\"${if (aj.camQualidade == v) " selected" else ""}>$nome</option>" }
        return """<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><title>Casa na TV · Configurar</title>$ESTILO</head><body><main>
<h1>Casa na TV</h1>
<p>Preencha só o que quiser mudar. As chaves e as senhas ficam só no Fire TV.</p>
<form method="post" action="/salvar">
<label for="codigo">Código que aparece na TV</label>
<input id="codigo" name="codigo" inputmode="numeric" autocomplete="off" required value="${esc(codigo)}">

<h2>Atalho: colar o texto de configuração do carro</h2>
<p>O mesmo texto do "Importar texto colado" do app do carro. A TV usa só a parte da Tuya, do portão e do Firebase.</p>
<label for="texto">Texto (opcional)</label>
<textarea id="texto" name="texto" autocomplete="off" spellcheck="false"></textarea>

<h2>Câmera da garagem</h2>
<label for="cam_ip">IP da câmera</label>
<input id="cam_ip" name="cam_ip" inputmode="decimal" autocomplete="off" value="${esc(aj.camIp)}">
<label for="cam_login">Login da câmera${guardado(aj.camLogin.isNotBlank())}</label>
<input id="cam_login" name="cam_login" autocomplete="off" autocapitalize="none">
<label for="cam_senha">Senha da câmera${guardado(aj.camSenha.isNotBlank())}</label>
<input id="cam_senha" name="cam_senha" type="password" autocomplete="off">
<label for="cam_qualidade">Imagem</label>
<select id="cam_qualidade" name="cam_qualidade">${qual("leve", "Leve (stream 1, a que abriu no VLC)")}${qual("alta", "Alta qualidade (stream 0)")}</select>

<h2>Portão (Tuya)</h2>
<label for="tuya_regiao">Região</label>
<select id="tuya_regiao" name="tuya_regiao">$regioes</select>
<label for="tuya_id">Access ID${guardado(aj.tuyaId.isNotBlank())}</label>
<input id="tuya_id" name="tuya_id" autocomplete="off" autocapitalize="none">
<label for="tuya_secret">Access Secret${guardado(aj.tuyaSecret.isNotBlank())}</label>
<input id="tuya_secret" name="tuya_secret" type="password" autocomplete="off">
<label for="portao_id">ID do portão (Device ID)${guardado(aj.portaoId.isNotBlank())}</label>
<input id="portao_id" name="portao_id" autocomplete="off" autocapitalize="none">

<h2>Carro (Firebase do Jarvis Celular)</h2>
<label for="fb_url">Endereço do banco${guardado(aj.fbUrl.isNotBlank())}</label>
<input id="fb_url" name="fb_url" autocomplete="off" autocapitalize="none" placeholder="https://...firebaseio.com">
<label for="fb_chave">Chave de API (Web API Key)${guardado(aj.fbKey.isNotBlank())}</label>
<input id="fb_chave" name="fb_chave" autocomplete="off" autocapitalize="none">
<label for="fb_email">E-mail do login${guardado(aj.fbEmail.isNotBlank())}</label>
<input id="fb_email" name="fb_email" type="email" autocomplete="off" autocapitalize="none">
<label for="fb_senha">Senha do login (só para entrar; não fica guardada)</label>
<input id="fb_senha" name="fb_senha" type="password" autocomplete="off">

<h2>Câmeras no site (com o Claude)</h2>
<p>O Fire Stick vigia a câmera, o Claude olha as fotos de cada movimento e o site mostra tudo no celular, com avisos.</p>
<label for="claude_chave">Chave da API do Claude (sk-ant-…)${guardado(aj.claudeChave.isNotBlank())}</label>
<input id="claude_chave" name="claude_chave" type="password" autocomplete="off" autocapitalize="none">
<input type="hidden" name="olho_campo" value="1">
<label class="caixa"><input type="checkbox" name="olho" value="1"${if (aj.olhoLigado) " checked" else ""}> Vigiar a câmera e guardar os movimentos</label>

<button type="submit">Salvar na TV</button>
</form>
${aj.linkDoSite()?.let { "<a class=\"botao\" href=\"${esc(it)}\">Abrir o site das câmeras neste celular</a><p>Abra uma vez por aqui: o site guarda o endereço do banco no celular. Depois é só entrar com o e-mail e a senha do Firebase.</p>" } ?: "<p>O link do site aparece aqui depois de configurar o Firebase.</p>"}
</main></body></html>"""
    }

    /** v6: com o botão do site das câmeras ([site] = o link com o banco), para abrir direto depois de salvar. */
    fun resultado(linhas: List<Pair<Boolean, String>>, site: String? = null): String {
        val itens = linhas.joinToString("") { (ok, t) ->
            "<div class=\"linha ${if (ok) "ok" else "falha"}\">${if (ok) "✓" else "!"} ${esc(t)}</div>"
        }
        val botao = site?.let { "<a class=\"botao\" href=\"${esc(it)}\">Abrir o site das câmeras neste celular</a>" }.orEmpty()
        return "<!doctype html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\"><title>Salvo</title>$ESTILO</head><body><main>" +
            "<h1>Salvo na TV</h1>$itens$botao<p>Pode fechar esta página. Para mudar algo, volte e mande de novo.</p></main></body></html>"
    }

    /** Os campos do formulário (application/x-www-form-urlencoded). */
    fun campos(corpo: String): Map<String, String> =
        corpo.split('&').filter { it.contains('=') }.associate {
            val k = URLDecoder.decode(it.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(it.substringAfter('='), "UTF-8")
            k to v
        }

    /** O código que veio no endereço (o QR code leva ?c=123456). */
    fun codigoDoEndereco(caminho: String): String =
        Regex("[?&]c=(\\d{6})").find(caminho)?.groupValues?.get(1).orEmpty()

    /** O texto de configuração do carro (chave=valor por linha); ignora os exemplos não preenchidos. */
    fun textoDoCarro(texto: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (l in texto.lines()) {
            val t = l.trim()
            if (t.isEmpty() || t.startsWith("#") || !t.contains('=')) continue
            val k = t.substringBefore('=').trim().lowercase()
            val v = t.substringAfter('=').substringBefore(" #").trim()
            if (v.isEmpty() || v.contains("COLE") || v.startsWith("DEVICE-ID")) continue
            out[k] = v
        }
        return out
    }
}
