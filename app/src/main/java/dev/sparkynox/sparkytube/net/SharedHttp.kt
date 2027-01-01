package dev.sparkynox.sparkytube.net

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Single shared OkHttp pool across the app so HTTP/2 sockets, TLS sessions, and worker threads
 * are reused instead of keeping ~20 separate connection/thread pools alive in RAM.
 * Callers derive per-feature timeouts/flags via [builder].
 */
object SharedHttp {
    private val sharedDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 24
    }

    private val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedPool)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun builder(): OkHttpClient.Builder = base.newBuilder()

    /** Drops idle keep-alive sockets when Android signals memory pressure or backgrounding. */
    fun evictIdle() {
        runCatching { sharedPool.evictAll() }
    }
}
