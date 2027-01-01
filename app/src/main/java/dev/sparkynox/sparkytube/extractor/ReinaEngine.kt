package dev.sparkynox.sparkytube.extractor

import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Worker runtime for **Reina Core v1.0.0** (lightweight sandboxed QuickJS browser environment).
 * Runs all JS evaluation on a single dedicated background worker thread — zero WebView process overhead.
 */
class ReinaEngine(
    private val origin: String = "https://www.youtube.com/",
    private val userAgent: String = DEFAULT_UA,
    private val memLimitMb: Int = 64,
) {
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "reina-engine").apply { isDaemon = true }
    }
    private val dispatcher = worker.asCoroutineDispatcher()

    @Volatile private var handle: Long = 0L
    @Volatile var lastHeapBytes: Long = 0L
        private set
    @Volatile var lastShimMisses: List<String> = emptyList()
        private set

    fun isAlive(): Boolean = handle != 0L

    suspend fun start() = withContext(dispatcher) {
        if (!available()) {
            throw IllegalStateException("$CORE_NAME unavailable (liblazyluno.so not loaded)")
        }
        if (handle != 0L) return@withContext
        val h = nativeCreate(origin, userAgent, memLimitMb)
        if (h == 0L) throw IllegalStateException("$CORE_NAME failed to allocate QuickJS runtime")
        handle = h
        LogRecorder.i(TAG, "$ENGINE_NAME started on $CORE_NAME (limit ${memLimitMb} MB)")
    }

    suspend fun eval(jsCode: String, timeoutMs: Int = 10_000, step: String = "js", globalScope: Boolean = false): String =
        withContext(dispatcher) {
            val h = handle
            if (h == 0L) throw IllegalStateException("$ENGINE_NAME is closed")
            val raw = nativeEval(h, jsCode, timeoutMs, globalScope)
            val obj = JSONObject(raw)
            lastHeapBytes = obj.optLong("heapBytes", lastHeapBytes)
            val arr = obj.optJSONArray("shimMisses")
            if (arr != null) {
                val misses = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val m = arr.optString(i)
                    if (m.isNotEmpty()) misses += m
                }
                lastShimMisses = misses
            }
            if (!obj.optBoolean("ok", false)) {
                val err = obj.optString("error", "$step failed")
                throw IllegalStateException("$ENGINE_NAME [$step]: ${err.take(400)}")
            }
            obj.optString("value", "")
        }

    suspend fun evalGlobal(jsCode: String, timeoutMs: Int = 5_000, step: String = "bootstrap"): String =
        eval(jsCode, timeoutMs, step, globalScope = true)

    suspend fun statsSummary(): String = withContext(dispatcher) {
        val h = handle
        if (h == 0L) return@withContext "$ENGINE_NAME (stopped)"
        val obj = runCatching { JSONObject(nativeStats(h)) }.getOrNull() ?: return@withContext "$ENGINE_NAME (stats error)"
        val mb = obj.optLong("heapBytes", 0L) / (1024.0 * 1024.0)
        val misses = obj.optJSONArray("shimMisses")
        val missCount = misses?.length() ?: 0
        val missList = if (misses != null && missCount > 0) {
            " [" + (0 until minOf(missCount, 6)).joinToString(", ") { misses.optString(it) } + "]"
        } else ""
        String.format("%s heap=%.2f MB, misses=%d%s", ENGINE_NAME, mb, missCount, missList)
    }

    suspend fun destroy() = withContext(dispatcher) {
        val h = handle
        handle = 0L
        if (h != 0L) {
            runCatching { nativeDestroy(h) }
            LogRecorder.i(TAG, "$ENGINE_NAME released (idle/reset)")
        }
    }

    fun shutdownExecutor() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            worker.execute { runCatching { nativeDestroy(h) } }
        }
        worker.shutdown()
    }

    private external fun nativeCreate(origin: String, userAgent: String, memMb: Int): Long
    private external fun nativeEval(handle: Long, code: String, timeoutMs: Int, globalScope: Boolean): String
    private external fun nativeStats(handle: Long): String
    private external fun nativeDestroy(handle: Long)

    companion object {
        const val TAG = "ReinaEngine"
        const val CORE_NAME = "Reina Core v1.0.0"
        const val ENGINE_NAME = "Reina Engine v1.0.0"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        private val loaded = try {
            System.loadLibrary("lazyluno")
            true
        } catch (_: Throwable) {
            false
        }

        fun available(): Boolean = loaded
    }
}
