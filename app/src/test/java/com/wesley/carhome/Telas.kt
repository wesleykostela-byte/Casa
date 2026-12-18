package com.wesley.carhome

import java.io.File
import java.io.OutputStream

/**
 * v117 (segunda auditoria, COD2-05): os testes rodam como Android 10 e 14, e cada teste de tela gravava a mesma imagem com
 * o mesmo nome (a do 14 apagava a do 10). Agora só a do Android 10, o da central, vai para build/telas; a outra é descartada.
 */
object Telas {
    const val API = 29

    fun out(dir: File, file: String): OutputStream =
        if (android.os.Build.VERSION.SDK_INT == API) File(dir, file).outputStream() else OutputStream.nullOutputStream()
}
