package dev.sparkynox.sparkytube.net

import android.content.Context

/**
 * Empties temporary app cache folders on process start while preserving Cronet's protocol cache
 * and ExoPlayer's LRU-bounded media_cache so cached audio/video survive restarts.
 */
object CacheCleaner {
    @Volatile private var worker: Thread? = null

    fun start(context: Context) {
        val app = context.applicationContext
        worker = Thread {
            try {
                app.cacheDir?.listFiles()?.forEach { f ->
                    // Keep Cronet's protocol cache (QUIC/HTTP/3 tickets) and media_cache (bounded by SimpleCache LRU evictor)
                    // so replayed/prefetched audio & video start instantly across restarts.
                    if (f.name == "cronet" || f.name == "media_cache") return@forEach
                    f.deleteRecursively()
                }
                app.externalCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
            } catch (_: Exception) {
            }
        }.also { it.name = "cache-cleaner"; it.start() }
    }

    /** Blocks (at most 5 s) until the clean-up has finished. */
    fun await() {
        try { worker?.join(5_000) } catch (_: InterruptedException) { }
    }
}
