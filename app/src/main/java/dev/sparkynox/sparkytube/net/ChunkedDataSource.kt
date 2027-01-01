package dev.sparkynox.sparkytube.net

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

// googlevideo throttles one big open-ended request (bytes=0-) down to roughly playback
// speed, which is why long videos sit on the spinner. asking for the file in small
// range= pieces (same thing yt-dlp does) keeps it at full speed.
@UnstableApi
class ChunkedDataSource(
    private val upstream: DataSource,
    private val fallbackFactory: (() -> DataSource)? = null,
) : DataSource {

    private var activeUpstream: DataSource = upstream
    private var usingFallback = false
    private val listeners = ArrayList<TransferListener>()
    private var spec: DataSpec? = null
    private var passthrough = false
    private var pos = 0L
    private var end = 0L
    private var chunkEnd = 0L
    private var chunkOpen = false
    private var upstreamNeedsClose = false
    private var counter = 0
    private var cap = CHUNK
    private var chunkFrom = 0L
    private var chunkAt = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        upstream.addTransferListener(transferListener)
        if (activeUpstream !== upstream) activeUpstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (upstreamNeedsClose) {
            runCatching { activeUpstream.close() }
            upstreamNeedsClose = false
            chunkOpen = false
        }
        activeUpstream = upstream
        usingFallback = false
        val dataSpec = withClientUa(dataSpec)
        spec = dataSpec
        counter = 0
        val uri = dataSpec.uri
        val total = uri.getQueryParameter("clen")?.toLongOrNull()
        val bps = NativeNet.bytesPerSecond()
        val clientParam = uri.getQueryParameter("c").orEmpty()
        cap = when {
            bps in 1..200_000L -> 512L * 1024
            clientParam == "ANDROID_VR" || clientParam.startsWith("TVHTML5_SIMPLY") -> 512L * 1024
            else -> CHUNK
        }
        if (!shouldChunk(uri) || total == null || total <= 0) {
            passthrough = true
            return openUp(dataSpec)
        }
        passthrough = false
        pos = dataSpec.position
        end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(total, pos + dataSpec.length) else total
        if (pos >= end) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        openChunk()
        return end - pos
    }

    private fun shouldChunk(uri: Uri): Boolean {
        val host = uri.host ?: return false
        if (!host.endsWith("googlevideo.com")) return false
        // these are already served at full speed
        if (uri.getQueryParameter("ratebypass") == "yes") return false
        return true
    }

    // Start fast (128 KB on slow/unknown links for 1-RTT MP4 header + first keyframe, 256 KB on fast links), then ramp up.
    private fun chunkSize(): Long {
        val fast = NativeNet.bytesPerSecond() > 600_000L
        return minOf(cap, when (counter) {
            0 -> if (fast) 256L * 1024 else 128L * 1024
            1 -> if (fast) 512L * 1024 else 256L * 1024
            2 -> if (fast) 1024L * 1024 else 512L * 1024
            3 -> if (fast) 2L * 1024 * 1024 else 1024L * 1024
            else -> cap
        })
    }

    private fun logRefusal(s: DataSpec, code: Int, via: String) {
        val u = s.uri
        val cParam = u.getQueryParameter("c")
        val ua = s.httpRequestHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: "default"
        dev.sparkynox.sparkytube.logs.LogRecorder.w("GVideo",
            "HTTP $code c=$cParam itag=${u.getQueryParameter("itag")} " +
                "pot=${u.getQueryParameter("pot")?.length ?: 0} n=${u.getQueryParameter("n")} " +
                "sig=${u.getQueryParameter("sig") != null} ratebypass=${u.getQueryParameter("ratebypass")} " +
                "via=$via ua=${ua.take(40)}")
        if (code in intArrayOf(403, 410, 429) && !cParam.isNullOrBlank()) {
            onGoogleVideoRefused?.invoke(cParam, code)
        }
    }

    // a refusal from googlevideo goes to the log with what the url carried, the status alone says too little
    private fun openUp(s: DataSpec): Long {
        // DefaultDataSource assigns its internal delegate before calling delegate.open(), so a failed open
        // leaves it "open" unless we always close it in the catch path (otherwise the next open throws IllegalStateException).
        if (upstreamNeedsClose) {
            runCatching { activeUpstream.close() }
            upstreamNeedsClose = false
        }
        upstreamNeedsClose = true
        try {
            return activeUpstream.open(s)
        } catch (e: androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
            runCatching { activeUpstream.close() }
            upstreamNeedsClose = false
            val u = s.uri
            val isGv = u.host?.endsWith("googlevideo.com") == true
            if (isGv && e.responseCode in intArrayOf(403, 410, 429) && fallbackFactory != null && !usingFallback) {
                val cParam = u.getQueryParameter("c")
                dev.sparkynox.sparkytube.logs.LogRecorder.i("GVideo", "HTTP ${e.responseCode} on c=$cParam via Cronet, retrying via OkHttp")
                val fb = fallbackFactory.invoke()
                listeners.forEach { fb.addTransferListener(it) }
                activeUpstream = fb
                usingFallback = true
                upstreamNeedsClose = true
                try {
                    return activeUpstream.open(s)
                } catch (e2: androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                    runCatching { activeUpstream.close() }
                    upstreamNeedsClose = false
                    val altUri = if (e2.responseCode in intArrayOf(403, 410, 429)) alternateCdnUri(u) else null
                    if (altUri != null) {
                        val altSpec = s.buildUpon().setUri(altUri).build()
                        upstreamNeedsClose = true
                        try {
                            dev.sparkynox.sparkytube.logs.LogRecorder.i("GVideo", "HTTP ${e2.responseCode} on c=$cParam, trying alternate CDN node")
                            return activeUpstream.open(altSpec)
                        } catch (e3: androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                            runCatching { activeUpstream.close() }
                            upstreamNeedsClose = false
                            logRefusal(altSpec, e3.responseCode, "okhttp-alt")
                            throw e3
                        } catch (t3: Throwable) {
                            runCatching { activeUpstream.close() }
                            upstreamNeedsClose = false
                            throw t3
                        }
                    }
                    logRefusal(s, e2.responseCode, "okhttp")
                    throw e2
                } catch (t2: Throwable) {
                    runCatching { activeUpstream.close() }
                    upstreamNeedsClose = false
                    throw t2
                }
            }
            if (isGv) logRefusal(s, e.responseCode, if (usingFallback) "okhttp" else "primary")
            throw e
        } catch (t: Throwable) {
            runCatching { activeUpstream.close() }
            upstreamNeedsClose = false
            throw t
        }
    }

    private fun openChunk() {
        val s = spec ?: throw IOException("not opened")
        chunkEnd = minOf(end, pos + chunkSize())
        val chunkUri = rewriteGoogleVideoQuery(
            s.uri,
            removeKeys = CHUNK_STRIP_KEYS,
            appendRaw = listOf("range" to "$pos-${chunkEnd - 1}", "rn" to (++counter).toString()),
        )
        val chunkSpec = DataSpec.Builder()
            .setUri(chunkUri)
            .setHttpRequestHeaders(s.httpRequestHeaders)
            .setFlags(s.flags)
            .build()
        chunkFrom = pos
        chunkAt = System.currentTimeMillis()
        openUp(chunkSpec)
        chunkOpen = true
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (passthrough) return activeUpstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (pos >= end) return C.RESULT_END_OF_INPUT
        if (pos >= chunkEnd) {
            // Scale chunks to ~2s of measured throughput, bounded between 128 KB and client/link ceiling.
            val cParam = spec?.uri?.getQueryParameter("c").orEmpty()
            val maxCap = if (cParam == "ANDROID_VR" || cParam.startsWith("TVHTML5_SIMPLY")) 512L * 1024 else CHUNK
            val speed = (pos - chunkFrom) * 1000 / maxOf(1L, System.currentTimeMillis() - chunkAt)
            cap = (speed * 2).coerceIn(128L * 1024, maxCap)
            reopen()
        }
        val want = minOf(length.toLong(), chunkEnd - pos).toInt()
        var n = try {
            activeUpstream.read(buffer, offset, want)
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) throw e
            C.RESULT_END_OF_INPUT
        }
        var retries = 0
        while (n == C.RESULT_END_OF_INPUT && retries < MAX_CHUNK_RETRIES) {
            // dropped mid chunk on flaky mobile: retry up to 3 times from the exact same byte
            retries++
            reopen()
            n = try {
                activeUpstream.read(buffer, offset, minOf(length.toLong(), chunkEnd - pos).toInt())
            } catch (e: IOException) {
                if (Thread.currentThread().isInterrupted) throw e
                C.RESULT_END_OF_INPUT
            }
        }
        if (n == C.RESULT_END_OF_INPUT) throw IOException("chunk ended early at $pos of $chunkEnd")
        pos += n
        return n
    }

    private fun reopen() {
        runCatching { activeUpstream.close() }
        upstreamNeedsClose = false
        chunkOpen = false
        openChunk()
    }

    override fun getUri(): Uri? = if (passthrough) activeUpstream.uri else spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = activeUpstream.responseHeaders

    override fun close() {
        try {
            if (passthrough || chunkOpen || upstreamNeedsClose) runCatching { activeUpstream.close() }
        } finally {
            upstreamNeedsClose = false
            chunkOpen = false
            passthrough = false
            activeUpstream = upstream
            usingFallback = false
            spec = null
        }
    }

    private companion object {
        const val CHUNK = 4L * 1024 * 1024
        const val MAX_CHUNK_RETRIES = 3
        val CHUNK_STRIP_KEYS = setOf("range", "rn")
    }
}

private val LZUA_STRIP_KEYS = setOf("lzua")

/**
 * Rewrites googlevideo query strings using raw `encodedQuery` parts so signed parameters
 * (`sig`, `lsig`, `sparams`, `xtags`, `pot`) retain their exact encoding and order.
 */
internal fun rewriteGoogleVideoQuery(
    uri: Uri,
    removeKeys: Set<String>,
    appendRaw: List<Pair<String, String>> = emptyList(),
): Uri {
    val rawQuery = uri.encodedQuery
    val kept = ArrayList<String>()
    if (!rawQuery.isNullOrEmpty()) {
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            if (key in removeKeys) continue
            kept += part
        }
    }
    for ((k, v) in appendRaw) kept += "$k=$v"
    val b = Uri.Builder()
        .scheme(uri.scheme)
        .encodedAuthority(uri.encodedAuthority)
        .encodedPath(uri.encodedPath)
    if (kept.isNotEmpty()) b.encodedQuery(kept.joinToString("&"))
    if (uri.encodedFragment != null) b.encodedFragment(uri.encodedFragment)
    return b.build()
}

private fun alternateCdnUri(uri: Uri): Uri? {
    val host = uri.host ?: return null
    if (!host.endsWith("googlevideo.com")) return null
    val mnRaw = uri.getQueryParameter("mn") ?: return null
    val parts = mnRaw.split(',')
    if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
    val newHost = host.replace(parts[0], parts[1])
    if (newHost == host) return null
    return Uri.Builder()
        .scheme(uri.scheme)
        .encodedAuthority(newHost)
        .encodedPath(uri.encodedPath)
        .encodedQuery(uri.encodedQuery)
        .build()
}

@Volatile
private var clientUaOverrides: Map<String, String> = emptyMap()

@Volatile
internal var onGoogleVideoRefused: ((client: String, code: Int) -> Unit)? = null

/** Updates per-client User-Agent overrides from ed25519-verified RemoteConfig (keys: ANDROID, VISIONOS, ANDROID_VR, etc.). */
fun setClientUaOverrides(overrides: Map<String, String>) {
    clientUaOverrides = overrides
}

/**
 * Strips the internal lzua marker (if present) and returns the matching YouTube client User-Agent
 * header for googlevideo.com URLs so ExoPlayer avoids HTTP 403 refusals.
 */
fun resolveGoogleVideoRequest(url: String): Pair<String, String?> {
    val uri = Uri.parse(url)
    var cleanUrl = url
    val marker = uri.getQueryParameter("lzua")
    if (marker != null) {
        cleanUrl = rewriteGoogleVideoQuery(uri, removeKeys = LZUA_STRIP_KEYS).toString()
        if (marker == "tvd") {
            return cleanUrl to (clientUaOverrides["TV_DOWNGRADED"] ?: "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version")
        }
        if (marker == "tvs") {
            return cleanUrl to (clientUaOverrides["TV_SAMSUNG"] ?: "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1")
        }
    }
    val host = uri.host ?: return cleanUrl to null
    if (!host.endsWith("googlevideo.com")) return cleanUrl to null
    val c = uri.getQueryParameter("c") ?: return cleanUrl to null
    val ua = clientUaOverrides[c] ?: when (c) {
        "ANDROID" -> "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        // without these two the direct links went out with the default UA and got 403
        "VISIONOS" -> "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)"
        "ANDROID_VR" -> "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        "IOS" -> "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        "IOS_PRODUCER" -> "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        "TVHTML5", "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "TVHTML5_SIMPLY" ->
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"
        "MWEB" -> "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)"
        "WEB" -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        "WEB_EMBEDDED_PLAYER" ->
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)"
        else -> null
    }
    return cleanUrl to ua
}

// googlevideo ties a url to the client that asked for it (c=ANDROID, c=IOS ...), so the UA has to match
internal fun withClientUa(s: DataSpec): DataSpec {
    val (cleanUrl, ua) = resolveGoogleVideoRequest(s.uri.toString())
    val hasCustomUa = s.httpRequestHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
    val urlChanged = cleanUrl != s.uri.toString()
    if (!urlChanged && (ua == null || hasCustomUa)) return s
    val b = s.buildUpon()
    if (urlChanged) b.setUri(Uri.parse(cleanUrl))
    if (ua != null && !hasCustomUa) {
        b.setHttpRequestHeaders(s.httpRequestHeaders + ("User-Agent" to ua))
    }
    return b.build()
}
