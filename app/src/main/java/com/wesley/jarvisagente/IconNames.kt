package com.wesley.jarvisagente

/**
 * Botões só com desenho, sem texto nem descrição (o ponto fraco de quem controla a tela por acessibilidade): o nome interno
 * do elemento quase sempre diz o que ele faz ("btn_send", "ivShare", "action_search"). Aqui ele vira:
 *  - uma pista para o Claude na lista da tela ("[12] ImageView id=btn_send {clicável}"; antes vinha só "[12] ImageView");
 *  - um nome em português para "toca em compartilhar" funcionar no aparelho, sem chamar o Claude;
 *  - o rótulo que a trava de segurança olha: um "enviar" ou "excluir" sem nome também pede confirmação.
 *
 * Kotlin puro (testes em tests/IconNamesTest.kt).
 */
object IconNames {
    /** Palavras que não dizem o que o botão faz. */
    private val NOISE = setOf("view", "views", "layout", "container", "button", "buttons", "btn", "bt", "image", "img", "iv", "ib", "icon", "ic",
        "imageview", "imagebutton", "textview", "root", "item", "items", "content", "frame", "fl", "ll", "rl", "cl", "tv", "lyt", "wrapper",
        "holder", "group", "parent", "child", "main", "left", "right", "top", "bottom", "start", "end", "center", "bg", "background", "card",
        "cell", "row", "list", "recycler", "scroll", "action", "actions", "id", "custom", "touch", "area", "click", "clickable", "selectable",
        "widget", "header", "footer", "title", "toolbar", "bar", "tab", "tabs", "nav", "navigation", "app", "fragment", "activity", "screen",
        "panel", "box", "stub", "overlay", "host", "layer", "inner", "outer", "large", "small", "first", "second", "third", "one", "two",
        "the", "of", "to", "in", "on", "and", "for", "my", "new", "old", "default", "primary", "secondary", "fab", "floating", "material", "mtrl",
        "design", "compose", "android", "res", "name", "resource", "obfuscated", "hybrid", "drawable", "ripple", "space", "divider", "line")

    /** Palavra do nome interno → o que uma pessoa diria. */
    private val PT = mapOf(
        "send" to "enviar", "enviar" to "enviar", "submit" to "enviar", "share" to "compartilhar", "compartilhar" to "compartilhar",
        "search" to "pesquisar", "busca" to "pesquisar", "buscar" to "pesquisar", "pesquisa" to "pesquisar", "lupa" to "pesquisar",
        "menu" to "menu", "hamburger" to "menu", "drawer" to "menu", "back" to "voltar", "voltar" to "voltar",
        "close" to "fechar", "dismiss" to "fechar", "fechar" to "fechar", "cancel" to "cancelar", "cancelar" to "cancelar",
        "delete" to "excluir", "trash" to "excluir", "excluir" to "excluir", "bin" to "excluir", "remove" to "remover", "remover" to "remover",
        "edit" to "editar", "editar" to "editar", "pencil" to "editar", "add" to "adicionar", "plus" to "adicionar", "adicionar" to "adicionar",
        "create" to "criar", "criar" to "criar", "settings" to "configurações", "setting" to "configurações", "config" to "configurações",
        "gear" to "configurações", "preferences" to "configurações", "more" to "mais opções", "overflow" to "mais opções", "options" to "mais opções",
        "kebab" to "mais opções", "like" to "curtir", "curtir" to "curtir", "heart" to "curtir", "dislike" to "não gostei", "favorite" to "favorito",
        "favourite" to "favorito", "fav" to "favorito", "favorito" to "favorito", "star" to "favorito", "bookmark" to "salvar", "save" to "salvar",
        "salvar" to "salvar", "download" to "baixar", "baixar" to "baixar", "upload" to "enviar arquivo", "play" to "reproduzir", "pause" to "pausar",
        "next" to "próximo", "proximo" to "próximo", "previous" to "anterior", "prev" to "anterior", "anterior" to "anterior",
        "mic" to "microfone", "microphone" to "microfone", "voice" to "microfone", "camera" to "câmera", "gallery" to "galeria",
        "photo" to "foto", "foto" to "foto", "attach" to "anexar", "attachment" to "anexar", "anexar" to "anexar", "anexo" to "anexar",
        "emoji" to "emoji", "call" to "ligar", "dial" to "ligar", "video" to "vídeo", "profile" to "perfil", "avatar" to "perfil",
        "perfil" to "perfil", "account" to "conta", "conta" to "conta", "home" to "início", "cart" to "carrinho", "carrinho" to "carrinho",
        "bag" to "sacola", "filter" to "filtrar", "filtro" to "filtrar", "sort" to "ordenar", "refresh" to "atualizar", "reload" to "atualizar",
        "sync" to "sincronizar", "notification" to "notificações", "notifications" to "notificações", "bell" to "notificações", "map" to "mapa",
        "location" to "localização", "copy" to "copiar", "copiar" to "copiar", "paste" to "colar", "undo" to "desfazer", "redo" to "refazer",
        "done" to "concluir", "confirm" to "confirmar", "confirmar" to "confirmar", "expand" to "expandir", "collapse" to "recolher",
        "fullscreen" to "tela cheia", "mute" to "mudo", "volume" to "volume", "help" to "ajuda", "ajuda" to "ajuda", "info" to "informações",
        "logout" to "sair da conta", "signout" to "sair da conta", "exit" to "sair", "comment" to "comentar", "reply" to "responder",
        "print" to "imprimir", "scan" to "escanear", "scanner" to "escanear", "qr" to "QR code", "qrcode" to "QR code", "calendar" to "calendário",
        "chat" to "conversa", "message" to "mensagem", "mail" to "e-mail", "email" to "e-mail", "pay" to "pagar", "payment" to "pagamento",
        "pagar" to "pagar", "buy" to "comprar", "purchase" to "comprar", "checkout" to "finalizar compra", "comprar" to "comprar",
        "install" to "instalar", "uninstall" to "desinstalar", "block" to "bloquear", "report" to "denunciar", "zoom" to "zoom",
        "layers" to "camadas", "directions" to "rotas", "route" to "rota"
    )

    private val CAMEL = Regex("""([a-z0-9])([A-Z])""")

    /** "com.app:id/btnSendMessage" → "btnSendMessage"; null se não há nome ou se o app embaralha os nomes. */
    fun raw(resourceName: String?): String? {
        val n = resourceName?.substringAfterLast('/')?.trim().orEmpty()
        if (n.length < 2 || n.length > 48 || n.contains("obfuscated")) return null
        return n
    }

    /** As palavras do nome que dizem alguma coisa: "iv_share_btn" → [share]. */
    fun words(resourceName: String?): List<String> {
        val n = raw(resourceName) ?: return emptyList()
        return n.replace(CAMEL, "$1 $2").split('_', '-', '.', ' ').map { it.lowercase().trim { c -> c.isDigit() } }
            .filter { it.length >= 2 && it !in NOISE && (it.length > 2 || it in PT) && it.any { c -> c in "aeiouy" || it in PT } }
    }

    /** Pista para o modelo: o nome interno, quando ele diz alguma coisa. */
    fun hint(resourceName: String?): String? = if (words(resourceName).isEmpty()) null else raw(resourceName)

    /** Nome em português ("enviar mensagem"); null se nenhuma palavra é conhecida. */
    fun label(resourceName: String?): String? {
        val w = words(resourceName)
        if (w.none { it in PT }) return null
        return w.mapNotNull { PT[it] }.distinct().take(3).joinToString(" ")
    }
}
