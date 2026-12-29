package dev.sparkynox.sparkytube.extractor

import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.SharedHttp
import dev.sparkynox.sparkytube.net.resolveGoogleVideoRequest
import okhttp3.Request
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Tiny 1-byte pre-flight probe (Range: bytes=0-0) sharing SparkyTube's single OkHttp pool.
 * Catches HTTP 403/410/429 before ExoPlayer starts playback, without penalizing slow networks.
 */
object StreamProbe {

    private const val TAG = "StreamProbe"

    private val client = SharedHttp.builder()
        .connectTimeout(1_200, TimeUnit.MILLISECONDS)
        .readTimeout(1_200, TimeUnit.MILLISECONDS)
        .callTimeout(2_000, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .build()

    private val probePool = Executors.newCachedThreadPool()

    sealed class ProbeResult {
        data class Ok(val code: Int, val rttMs: Long) : ProbeResult()
        data class Refused(val code: Int, val client: String?) : ProbeResult()
        data object Unknown : ProbeResult()
    }

    private fun buildProbeTarget(cleanUrl: String): Pair<String, Boolean> {
        val uri = android.net.Uri.parse(cleanUrl)
        val host = uri.host ?: return cleanUrl to false
        val canChunk = host.endsWith("googlevideo.com") &&
            uri.getQueryParameter("ratebypass") != "yes" &&
            uri.getQueryParameter("clen") != null &&
            uri.getQueryParameter("range") == null
        if (!canChunk) return cleanUrl to false
        // Match ChunkedDataSource's ?range=...&rn=1 shape so googlevideo evaluates the same request path ExoPlayer uses.
        val b = android.net.Uri.Builder()
            .scheme(uri.scheme)
            .encodedAuthority(uri.encodedAuthority)
            .encodedPath(uri.encodedPath)
        for (name in uri.queryParameterNames) {
            if (name == "range" || name == "rn") continue
            for (v in uri.getQueryParameters(name)) b.appendQueryParameter(name, v)
        }
        b.appendQueryParameter("range", "0-1023")
        b.appendQueryParameter("rn", "1")
        return b.build().toString() to true
    }

    fun probeUrl(rawUrl: String): ProbeResult {
        if (rawUrl.isBlank()) return ProbeResult.Unknown
        val (cleanUrl, ua) = resolveGoogleVideoRequest(rawUrl)
        val clientName = ClientHealth.clientFromUrl(cleanUrl)
        val (targetUrl, hasRangeQuery) = buildProbeTarget(cleanUrl)
        val t0 = System.currentTimeMillis()
        val req = Request.Builder()
            .url(targetUrl)
            .apply {
                if (!hasRangeQuery) header("Range", "bytes=0-0")
                if (!ua.isNullOrBlank()) header("User-Agent", ua)
            }
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val rtt = System.currentTimeMillis() - t0
                when {
                    code in 200..299 -> ProbeResult.Ok(code, rtt)
                    code == 403 || code == 410 || code == 429 -> ProbeResult.Refused(code, clientName)
                    else -> ProbeResult.Unknown
                }
            }
        } catch (_: Throwable) {
            ProbeResult.Unknown
        }
    }

    data class VerifyOutcome(
        val stream: StreamExtractor.ResolvedStream?,
        val refusedCode: Int = 0,
        val refusedClient: String? = null,
        val rttMs: Long = 0L,
    )

    /**
     * Checks the chosen default stream (video + audio concurrently if adaptive) with a tiny pre-flight GET.
     * Skips HLS live streams. When [requireOk] is true (e.g. disabled or cooling-down clients such as VISIONOS),
     * timeouts/Unknown responses are rejected instead of accepted. If adaptive fails but a muxed option passes,
     * promotes muxed.
     */
    fun verifyOrPromoteMuxed(
        stream: StreamExtractor.ResolvedStream,
        clientHint: String? = null,
        requireOk: Boolean = false,
    ): VerifyOutcome {
        if (stream.isHls || stream.isLive) return VerifyOutcome(stream)
        val vUrl = stream.url
        val aUrl = stream.defaultAudioUrl
        if (!vUrl.contains("googlevideo.com") && (aUrl == null || !aUrl.contains("googlevideo.com"))) {
            return VerifyOutcome(stream)
        }

        val vRes: ProbeResult
        val aRes: ProbeResult
        if (aUrl.isNullOrBlank() || aUrl == vUrl) {
            vRes = probeUrl(vUrl)
            aRes = ProbeResult.Ok(206, 0L)
        } else {
            val vRef = AtomicReference<ProbeResult>(ProbeResult.Unknown)
            val aRef = AtomicReference<ProbeResult>(ProbeResult.Unknown)
            val latch = CountDownLatch(2)
            probePool.execute { try { vRef.set(probeUrl(vUrl)) } finally { latch.countDown() } }
            probePool.execute { try { aRef.set(probeUrl(aUrl)) } finally { latch.countDown() } }
            latch.await(2_200, TimeUnit.MILLISECONDS)
            vRes = vRef.get()
            aRes = aRef.get()
        }

        val refused = (vRes as? ProbeResult.Refused) ?: (aRes as? ProbeResult.Refused)
        val bothOk = vRes is ProbeResult.Ok && aRes is ProbeResult.Ok
        if (refused == null && (!requireOk || bothOk)) {
            val rtt = maxOf((vRes as? ProbeResult.Ok)?.rttMs ?: 0L, (aRes as? ProbeResult.Ok)?.rttMs ?: 0L)
            return VerifyOutcome(stream, rttMs = rtt)
        }

        // If adaptive failed (or a risky client timed out) but a progressive muxed option passes, promote muxed.
        val muxedOnly = stream.availableQualities.filter { it.audioUrl == null && it.url.isNotBlank() && it.url != vUrl }
        val muxedCandidate = muxedOnly.minByOrNull { kotlin.math.abs(it.resolutionValue - 360) }
        if (muxedCandidate != null && probeUrl(muxedCandidate.url) is ProbeResult.Ok) {
            LogRecorder.i(TAG, "adaptive rejected (${refused?.code ?: 0}), promoted muxed ${muxedCandidate.label}")
            return VerifyOutcome(
                stream = stream.copy(
                    url = muxedCandidate.url,
                    defaultAudioUrl = null,
                    defaultQualityLabel = muxedCandidate.label,
                    availableQualities = muxedOnly,
                ),
            )
        }

        val inferredClient = refused?.client
            ?: ClientHealth.clientFromUrl(vUrl)
            ?: ClientHealth.clientFromUrl(aUrl)
            ?: clientHint
        return VerifyOutcome(
            stream = null,
            refusedCode = refused?.code ?: 0,
            refusedClient = inferredClient,
        )
    }
}
