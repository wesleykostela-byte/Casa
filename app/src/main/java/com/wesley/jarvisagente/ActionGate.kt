package com.wesley.jarvisagente

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Trava em código antes de cada ação do agente (não depende do modelo obedecer ao prompt).
 * O ClaudeAgent chama check() antes de tap / long_press / type_text / open_url / tap_xy; a implementação
 * (Guard) decide. Pode perguntar ao usuário (ui.ask) e só então liberar.
 */
interface ActionGate {
    /**
     * @param tool nome da ferramenta ("tap", "long_press", "type_text", "open_url", "tap_xy", "quick")
     * @param node elemento alvo (null quando não há: open_url, tap_xy, quick)
     * @param text texto a digitar (type_text) ou comando (quick)
     * @param url endereço (open_url)
     * @param command pedido original do usuário nesta tarefa
     * @return null = pode seguir; texto = bloqueado (vai para o modelo como resultado da ferramenta)
     */
    fun check(tool: String, node: AccessibilityNodeInfo?, text: String?, url: String?, command: String): String?

    /**
     * true = check() deixaria esta ação passar SEM perguntar nem recusar (usado pelo início antecipado: com a frase ainda
     * no ar só roda o que não precisa de confirmação). Na dúvida, false.
     */
    fun quiet(tool: String, node: AccessibilityNodeInfo?): Boolean = false
}
