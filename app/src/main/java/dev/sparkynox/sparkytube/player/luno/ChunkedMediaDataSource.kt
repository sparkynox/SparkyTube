package dev.sparkynox.sparkytube.player.luno

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.NetCache
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Random-access [MediaDataSource] backed by SparkyTube's existing [NetCache] stack
 * (Cronet HTTP/3 + OkHttp fallback + [ChunkedDataSource] range bypass + SimpleCache disk cache)
 * plus a lightweight background read-ahead block cache.
 *
 * Replaces Android Stagefright's slow, throttled raw HTTP loader so LunoPlayer starts fast
 * on googlevideo.com URLs and keeps decode threads off the network socket.
 */
@OptIn(UnstableApi::class)
class ChunkedMediaDataSource(
    context: Context,
    private val rawUrl: String,
    private val readAheadBlocks: Int = 6,
    private val maxCachedBlocks: Int = 16,
    private val tagLabel: String = "stream",
    private val prioritizeAudio: Boolean = false,
) : MediaDataSource() {

    private fun computeReadAheadBlocks(): Int {
        val bps = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
        return when {
            bps in 1..200_000L -> 3
            bps in 200_001L..500_000L -> minOf(readAheadBlocks, if (prioritizeAudio) 5 else 6)
            else -> readAheadBlocks
        }
    }

    private val appContext = context.applicationContext
    private val parsedUri: Uri = Uri.parse(rawUrl)
    private val lock = Object()

    // Access-ordered LRU block cache (128 KB per block; 24/48 blocks = 3–6 MB max RAM).
    private val blocks = object : LinkedHashMap<Long, ByteArray>(maxCachedBlocks + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            if (size <= maxCachedBlocks) return false
            val key = eldest?.key ?: return false
            // Never evict the block MediaExtractor is actively reading.
            return key != activeReadBlock
        }
    }

    @Volatile private var totalSize: Long = parsedUri.getQueryParameter("clen")?.toLongOrNull() ?: -1L
    @Volatile private var knownEnd: Long = totalSize
    @Volatile private var closed = false
    @Volatile private var eofAfterBlock = Long.MAX_VALUE
    @Volatile private var fatalError: Throwable? = null
    @Volatile private var activeReadBlock = 0L
    @Volatile private var seekTargetBlock = 0L
    @Volatile private var readerNextBlock = 0L

    private val readerStarted = AtomicBoolean(false)
    @Volatile private var readerThread: Thread? = null

    init {
        NetCache.warm(rawUrl)
        ensureReaderStarted()
    }

    private fun ensureReaderStarted() {
        if (!readerStarted.compareAndSet(false, true)) return
        val t = Thread({ runReader() }, "luno-ds-$tagLabel").apply {
            isDaemon = true
            start()
        }
        readerThread = t
    }

    override fun getSize(): Long {
        val known = totalSize
        if (known > 0L) return known
        // Wait briefly for the first open() response to report Content-Length if clen was absent.
        val deadline = System.currentTimeMillis() + 6_000L
        synchronized(lock) {
            while (!closed && totalSize < 0L && fatalError == null && System.currentTimeMillis() < deadline) {
                try { lock.wait(30L) } catch (_: InterruptedException) { break }
            }
        }
        return totalSize
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0L) return -1
        if (size <= 0) return 0
        val endLimit = knownEnd
        if (endLimit >= 0L && position >= endLimit) return -1

        val blockIdx = position / BLOCK_SIZE
        val inBlockOff = (position % BLOCK_SIZE).toInt()
        activeReadBlock = blockIdx

        // Fast path: block already buffered in RAM.
        synchronized(lock) {
            val hit = blocks[blockIdx]
            if (hit != null) {
                lock.notifyAll() // let reader continue prefetching ahead
                return copyFromBlock(hit, inBlockOff, buffer, offset, size)
            }
            if (blockIdx >= eofAfterBlock) return -1
            if (fatalError != null) throw IOException("Luno stream read failed ($tagLabel)", fatalError)
            // If reader is far behind or past this block, request an immediate reposition.
            val aheadDist = blockIdx - readerNextBlock
            if (seekTargetBlock < 0L && (blockIdx < readerNextBlock || aheadDist > 2)) {
                seekTargetBlock = blockIdx
            }
            lock.notifyAll()
        }

        // Wait up to 15s for this block to arrive from Cronet / cache.
        val deadline = System.currentTimeMillis() + 15_000L
        synchronized(lock) {
            while (!closed) {
                val hit = blocks[blockIdx]
                if (hit != null) {
                    return copyFromBlock(hit, inBlockOff, buffer, offset, size)
                }
                if (blockIdx >= eofAfterBlock) return -1
                val curEnd = knownEnd
                if (curEnd >= 0L && position >= curEnd) return -1
                fatalError?.let { throw IOException("Luno stream read failed ($tagLabel)", it) }
                if (System.currentTimeMillis() >= deadline) {
                    throw IOException("Timed out reading $tagLabel at $position")
                }
                try { lock.wait(30L) } catch (_: InterruptedException) { return -1 }
            }
        }
        return -1
    }

    private fun copyFromBlock(src: ByteArray, srcOff: Int, dst: ByteArray, dstOff: Int, want: Int): Int {
        if (srcOff >= src.size) return -1
        val avail = src.size - srcOff
        val count = minOf(want, avail)
        System.arraycopy(src, srcOff, dst, dstOff, count)
        return count
    }

    private fun runReader() {
        val factory = NetCache.cachedFactory(appContext)
        var ds: DataSource? = null
        var dsOpen = false
        var streamPos = 0L
        var retryCount = 0

        fun closeDs() {
            if (dsOpen && ds != null) {
                runCatching { ds?.close() }
            }
            dsOpen = false
            ds = null
        }

        fun openAt(bytePos: Long): DataSource {
            closeDs()
            val cur = factory.createDataSource()
            ds = cur
            val spec = DataSpec.Builder()
                .setUri(parsedUri)
                .setPosition(bytePos)
                .build()
            val remaining = cur.open(spec)
            dsOpen = true
            streamPos = bytePos
            if (totalSize < 0L && remaining != C.LENGTH_UNSET.toLong() && remaining > 0L) {
                val computed = bytePos + remaining
                totalSize = computed
                knownEnd = computed
                synchronized(lock) { lock.notifyAll() }
            }
            return cur
        }

        try {
            while (!closed) {
                var targetBlock: Long
                var needReopen = false

                synchronized(lock) {
                    val reqSeek = seekTargetBlock
                    if (reqSeek >= 0L) {
                        seekTargetBlock = -1L
                        readerNextBlock = reqSeek
                        targetBlock = reqSeek
                        needReopen = true
                        retryCount = 0
                    } else {
                        val effectiveAhead = computeReadAheadBlocks()
                        val maxWant = activeReadBlock + effectiveAhead
                        while (!closed && seekTargetBlock < 0L && readerNextBlock > maxWant) {
                            try { lock.wait(80L) } catch (_: InterruptedException) { return }
                        }
                        if (closed) return
                        if (seekTargetBlock >= 0L) continue
                        targetBlock = readerNextBlock
                    }
                    // Skip blocks that are already cached in RAM.
                    val curAhead = computeReadAheadBlocks()
                    while (!closed && blocks.containsKey(targetBlock)) {
                        targetBlock++
                        readerNextBlock = targetBlock
                        if (targetBlock > activeReadBlock + curAhead) break
                    }
                    if (closed || blocks.containsKey(targetBlock)) continue
                    val curEnd = knownEnd
                    if (curEnd >= 0L && targetBlock * BLOCK_SIZE >= curEnd) {
                        eofAfterBlock = minOf(eofAfterBlock, targetBlock)
                        lock.notifyAll()
                        try { lock.wait(80L) } catch (_: InterruptedException) { return }
                        continue
                    }
                }

                // On very slow connections, gently yield video lookahead past block+1 so audio never starves.
                if (!prioritizeAudio && targetBlock > activeReadBlock + 1) {
                    val bps = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
                    if (bps in 1..150_000L) {
                        try { Thread.sleep(20L) } catch (_: InterruptedException) { return }
                    }
                }

                val wantByte = targetBlock * BLOCK_SIZE
                try {
                    val active = if (needReopen || !dsOpen || streamPos != wantByte) {
                        openAt(wantByte)
                    } else {
                        ds ?: openAt(wantByte)
                    }

                    val tmp = ByteArray(BLOCK_SIZE)
                    var filled = 0
                    var prematureEof = false
                    while (filled < BLOCK_SIZE && !closed) {
                        // Bail promptly if MediaExtractor requested a seek while reading ahead.
                        if (seekTargetBlock >= 0L) break
                        val n = active.read(tmp, filled, BLOCK_SIZE - filled)
                        if (n == C.RESULT_END_OF_INPUT || n < 0) {
                            prematureEof = true
                            break
                        }
                        filled += n
                        streamPos += n
                    }
                    if (closed) break
                    if (seekTargetBlock >= 0L) continue

                    val curEndSnapshot = knownEnd
                    val reachedKnownEnd = curEndSnapshot >= 0L && (wantByte + filled) >= curEndSnapshot

                    if (filled == 0) {
                        closeDs()
                        if (!reachedKnownEnd && curEndSnapshot > 0L && retryCount < MAX_RETRIES) {
                            retryCount++
                            val backoffMs = RETRY_BACKOFF_MS[minOf(retryCount - 1, RETRY_BACKOFF_MS.lastIndex)]
                            LogRecorder.d(TAG, "$tagLabel premature EOF at $wantByte/$curEndSnapshot, retry $retryCount in ${backoffMs}ms")
                            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                            continue
                        }
                        synchronized(lock) {
                            eofAfterBlock = minOf(eofAfterBlock, targetBlock)
                            if (knownEnd < 0L) knownEnd = wantByte
                            lock.notifyAll()
                        }
                        continue
                    }

                    // If HTTP/chunk ended early mid-block before knownEnd, keep retrying the remainder instead of stamping EOF!
                    if (prematureEof && !reachedKnownEnd && curEndSnapshot > 0L && retryCount < MAX_RETRIES) {
                        closeDs()
                        var resumed = filled
                        while (resumed < BLOCK_SIZE && !closed && seekTargetBlock < 0L && retryCount < MAX_RETRIES) {
                            retryCount++
                            val backoffMs = RETRY_BACKOFF_MS[minOf(retryCount - 1, RETRY_BACKOFF_MS.lastIndex)]
                            LogRecorder.d(TAG, "$tagLabel short read at ${wantByte + resumed}/$curEndSnapshot, retry $retryCount in ${backoffMs}ms")
                            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                            try {
                                val nextDs = openAt(wantByte + resumed)
                                var hitEof = false
                                while (resumed < BLOCK_SIZE && !closed && seekTargetBlock < 0L) {
                                    val n = nextDs.read(tmp, resumed, BLOCK_SIZE - resumed)
                                    if (n == C.RESULT_END_OF_INPUT || n < 0) { hitEof = true; break }
                                    resumed += n
                                    streamPos += n
                                }
                                if (!hitEof || (wantByte + resumed) >= curEndSnapshot) break
                                closeDs()
                            } catch (_: Throwable) {
                                closeDs()
                            }
                        }
                        if (closed) break
                        if (seekTargetBlock >= 0L) continue
                        filled = resumed
                    }

                    val store = if (filled == tmp.size) tmp else tmp.copyOf(filled)
                    val trulyDone = curEndSnapshot >= 0L && (wantByte + filled) >= curEndSnapshot
                    synchronized(lock) {
                        blocks[targetBlock] = store
                        readerNextBlock = targetBlock + 1
                        if (trulyDone || (filled < BLOCK_SIZE && curEndSnapshot < 0L)) {
                            eofAfterBlock = minOf(eofAfterBlock, targetBlock + 1)
                            if (knownEnd < 0L) knownEnd = wantByte + filled
                        }
                        retryCount = 0
                        lock.notifyAll()
                    }
                } catch (t: Throwable) {
                    closeDs()
                    if (closed) break
                    if (retryCount < MAX_RETRIES) {
                        retryCount++
                        val backoffMs = RETRY_BACKOFF_MS[minOf(retryCount - 1, RETRY_BACKOFF_MS.lastIndex)]
                        LogRecorder.d(TAG, "$tagLabel block $targetBlock retry $retryCount (${t.javaClass.simpleName}) in ${backoffMs}ms")
                        try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                        continue
                    }
                    fatalError = t
                    LogRecorder.w(TAG, "$tagLabel read error at block $targetBlock: ${t.message}")
                    synchronized(lock) { lock.notifyAll() }
                    break
                }
            }
        } finally {
            closeDs()
            synchronized(lock) { lock.notifyAll() }
        }
    }

    override fun close() {
        closed = true
        readerThread?.interrupt()
        synchronized(lock) {
            blocks.clear()
            lock.notifyAll()
        }
    }

    companion object {
        private const val TAG = "LunoNet"
        private const val BLOCK_SIZE = 128 * 1024
        private const val MAX_RETRIES = 5
        private val RETRY_BACKOFF_MS = longArrayOf(100L, 250L, 500L, 1000L, 1500L)
    }
}
