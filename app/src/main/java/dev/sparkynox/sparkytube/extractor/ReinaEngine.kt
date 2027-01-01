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

        /** Spins up a clean 16 MB Reina Core v1.0.0 instance and runs core Web API + event-loop checks. */
        suspend fun selfTest(): String {
            if (!available()) return "$CORE_NAME unavailable (liblazyluno.so not loaded)"
            val t0 = System.currentTimeMillis()
            val engine = ReinaEngine(memLimitMb = 16)
            return try {
                engine.start()
                val script = """
                    var passed = 0, failed = [];
                    function check(name, ok) { if (ok) passed++; else failed.push(name); }
                    var el = document.createElement('div');
                    el.setAttribute('id', 'reina-test');
                    el.classList.add('ok');
                    el.textContent = 'hi';
                    document.body.appendChild(el);
                    check('dom', document.getElementById('reina-test') === el && el.classList.contains('ok') && el.textContent === 'hi');
                    el.remove();
                    var u = new URL('/watch?v=abc&t=10', 'https://www.youtube.com');
                    check('url', URL.prototype.toString.call(u).indexOf('https://www.youtube.com/watch') === 0 && u.searchParams.get('v') === 'abc' && u.searchParams.get('t') === '10');
                    var txt = 'SparkyTube ✓';
                    check('utf8', new TextDecoder().decode(new TextEncoder().encode(txt)) === txt);
                    check('b64', atob(btoa('reina-core')) === 'reina-core');
                    var uuid = crypto.randomUUID();
                    check('crypto', /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(uuid));
                    var orig = { a: [1, 2], d: new Date(1700000000000) };
                    orig.self = orig;
                    var cp = structuredClone(orig);
                    check('clone', cp !== orig && cp.self === cp && cp.a[1] === 2 && cp.d instanceof Date && cp.d.getTime() === 1700000000000);
                    var doc = new DOMParser().parseFromString('<p>hello</p>', 'text/html');
                    check('domparser', doc && doc.body && doc.body.textContent === 'hello');
                    var asyncOk = await new Promise(function (resolve) { setTimeout(function () { resolve(true); }, 15); });
                    check('timer', asyncOk === true);
                    return (failed.length === 0 ? 'pass=' : 'fail=' + failed.join(',') + ' ') + passed + '/8';
                """.trimIndent()
                val res = engine.eval(script, timeoutMs = 4_000, step = "selfTest")
                val ms = System.currentTimeMillis() - t0
                val stats = engine.statsSummary()
                val msg = "$ENGINE_NAME self-test: $res in $ms ms | $stats"
                LogRecorder.i(TAG, msg)
                msg
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                val msg = "$ENGINE_NAME self-test failed: ${e.message?.take(180)}"
                LogRecorder.w(TAG, msg)
                msg
            } finally {
                runCatching { engine.destroy() }
                engine.shutdownExecutor()
            }
        }
    }
}
