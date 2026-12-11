package com.wesley.carhome

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Um único cliente HTTP para o app inteiro (Claude, Tuya, mapas): as conexões e as threads são
 * reaproveitadas, e cada uso só muda os tempos de espera.
 */
object Net {
    private val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun client(callTimeoutSeconds: Long, readTimeoutSeconds: Long = callTimeoutSeconds): OkHttpClient =
        base.newBuilder()
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .build()
}
