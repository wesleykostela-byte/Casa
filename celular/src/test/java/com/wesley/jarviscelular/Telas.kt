package com.wesley.jarviscelular

import java.io.File
import java.io.OutputStream

/**
 * v117 (segunda auditoria, COD2-05): os testes rodam como Android 10 e 14, e cada teste de tela gravava a mesma imagem com
 * o mesmo nome. No celular fica a do Android 14 (o dos celulares de hoje); a outra é descartada.
 */
object Telas {
    const val API = 34

    fun out(dir: File, file: String): OutputStream =
        if (android.os.Build.VERSION.SDK_INT == API) File(dir, file).outputStream() else OutputStream.nullOutputStream()
}
