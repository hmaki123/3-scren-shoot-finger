package com.fasha.threefingershot

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttpClient singleton so all networking features (AppUpdateHelper,
 * ScreenTranslationEngine, CurrencyRateProvider) share a single ConnectionPool
 * and Dispatcher thread pool instead of spawning 3 independent pools.
 */
object HttpClients {

    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newBuilder(
        connectTimeoutSec: Long = 10L,
        readTimeoutSec: Long = 15L,
        writeTimeoutSec: Long = 10L
    ): OkHttpClient.Builder {
        return shared.newBuilder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(writeTimeoutSec, TimeUnit.SECONDS)
    }
}
