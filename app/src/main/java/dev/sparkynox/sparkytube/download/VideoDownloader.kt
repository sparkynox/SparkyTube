package dev.sparkynox.sparkytube.download

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Fast downloader using Android's native DownloadManager.
 * Direct progressive stream download to avoid build errors & client-side muxing lag.
 */
object VideoDownloader {

    /**
     * Entry point for every download. Goes through DownloadQueue so only
     * N run at once (Settings > Simultaneous downloads), the rest wait.
     * audioOnlyExt is set for audio-only downloads (m4a / webm).
     */
    fun downloadVideo(
        context: Context,
        videoUrl: String,
        audioUrl: String?,
        title: String,
        qualityLabel: String = "360p",
        videoId: String? = null,
        audioOnlyExt: String? = null
    ) {
        val safeName = sanitizeFileName(title).ifBlank { "sparkytube_video" }
        DownloadQueue.submit(context, safeName, qualityLabel, videoId) { release ->
            if (audioUrl != null) {
                // video-only + audio-only streams, downloaded then muxed with FFmpeg
                startAdaptiveDownloadAndMux(context, videoUrl, audioUrl, safeName, qualityLabel, videoId, release)
            } else if (dev.sparkynox.sparkytube.net.SegmentedDownloader.isGoogleVideo(videoUrl) && videoUrl.contains("clen=")) {
                startAdaptiveDownloadAndMux(context, videoUrl, null, safeName, qualityLabel, videoId, release, audioOnlyExt)
            } else {
                startDirectDownload(context, videoUrl, safeName, qualityLabel, videoId, release, audioOnlyExt)
            }
        }
    }

    /**
     * Downloads the video-only and audio-only streams to the app's private
     * cache dir (not Downloads -- these are intermediate files, deleted
     * once muxing finishes or fails), then runs them through FFmpegKit's
     * "-c copy" mux (no re-encoding, just repackaging into one container
     * -- fast, and lossless since neither stream is touched) into a
     * single mp4 in the public Downloads folder.
     *
     * Registers with MuxTaskTracker so DownloadsActivity can show this
     * job's progress (video %, audio %, then a "muxing" stage) the same
     * way it shows plain DownloadManager downloads -- previously this
     * whole pipeline was invisible outside of Toast messages, which is
     * why it never appeared on the Downloads screen.
     */
    private fun startAdaptiveDownloadAndMux(
        context: Context,
        videoUrl: String,
        audioUrl: String?,
        safeName: String,
        qualityLabel: String,
        videoId: String?,
        release: () -> Unit,
        singleExt: String? = null
    ) {
        val appContext = context.applicationContext
        val task = MuxTaskTracker.start(safeName, qualityLabel, videoId)

        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appContext, "Downloading $qualityLabel…", Toast.LENGTH_SHORT).show()
        }

        val worker = Thread {
            val cacheDir = appContext.cacheDir
            val videoTemp = java.io.File(cacheDir, "dl_video_${task.id}.tmp")
            val audioTemp = java.io.File(cacheDir, "dl_audio_${task.id}.tmp")

            try {
                // Video then audio, one at a time -- NOT in parallel.
                // Two simultaneous connections to googlevideo.com from the
                // same client was triggering "Connection reset" mid-download
                // (Google's CDN appears to rate-limit/kill one of two
                // concurrent streams from the same session more often than
                // a single sequential one), which showed up as downloads
                // stalling or failing outright. Sequential is slightly
                // slower in theory but is what's actually reliable here.
                task.stage = MuxTaskTracker.Stage.DOWNLOADING_VIDEO
                MuxTaskTracker.update(task)
                downloadToFile(videoUrl, videoTemp, task) { downloaded, total ->
                    task.videoBytesDownloaded = downloaded
                    task.videoBytesTotal = total
                    MuxTaskTracker.update(task)
                }

                if (task.cancelled) { cleanupCancelled(videoTemp, audioTemp, task); return@Thread }

                if (audioUrl == null) {
                    val wantMp3 = singleExt.equals("mp3", ignoreCase = true)
                    var outFile = videoTemp
                    var outExt = singleExt ?: "mp4"
                    var mp3File: java.io.File? = null
                    if (wantMp3) {
                        task.stage = MuxTaskTracker.Stage.MUXING
                        MuxTaskTracker.update(task)
                        val candidate = java.io.File(cacheDir, "audio_out_${task.id}.mp3")
                        val ok = try {
                            val session = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(
                                arrayOf(
                                    "-y", "-i", videoTemp.absolutePath,
                                    "-vn", "-c:a", "libmp3lame", "-q:a", "2",
                                    candidate.absolutePath,
                                )
                            )
                            com.arthenica.ffmpegkit.ReturnCode.isSuccess(session.returnCode) && candidate.length() > 0L
                        } catch (t: Throwable) {
                            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "MP3 convert failed: ${t.message}")
                            false
                        }
                        if (ok) {
                            mp3File = candidate
                            outFile = candidate
                            outExt = "mp3"
                        } else {
                            candidate.delete()
                            outExt = if (videoUrl.contains("webm", ignoreCase = true)) "webm" else "m4a"
                            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "libmp3lame unavailable/failed, saving as .$outExt")
                        }
                    }
                    val name = "${safeName}_$qualityLabel.$outExt"
                    val savedPath = saveToDownloads(appContext, outFile, name, mimeTypeForExt(outExt))
                        ?: throw java.io.IOException("Couldn't save $name to Downloads")
                    videoTemp.delete()
                    mp3File?.delete()
                    task.stage = MuxTaskTracker.Stage.DONE
                    task.outputPath = savedPath
                    MuxTaskTracker.update(task)
                    Handler(Looper.getMainLooper()).post { Toast.makeText(appContext, "Download complete: $name", Toast.LENGTH_LONG).show() }
                    return@Thread
                }

                task.stage = MuxTaskTracker.Stage.DOWNLOADING_AUDIO
                MuxTaskTracker.update(task)
                downloadToFile(audioUrl, audioTemp, task) { downloaded, total ->
                    task.audioBytesDownloaded = downloaded
                    task.audioBytesTotal = total
                    MuxTaskTracker.update(task)
                }

                if (task.cancelled) { cleanupCancelled(videoTemp, audioTemp, task); return@Thread }

                if (videoTemp.length() <= 0L || audioTemp.length() <= 0L) {
                    throw IllegalStateException("Downloaded stream was empty (video=${videoTemp.length()}B, audio=${audioTemp.length()}B)")
                }

                task.stage = MuxTaskTracker.Stage.MUXING
                MuxTaskTracker.update(task)

                // Always mux inside private cacheDir first (never directly under /storage/emulated/0/Download),
                // avoiding Scoped Storage EPERM errors and broken Unicode FUSE paths.
                val mp4Name = "${safeName}_$qualityLabel.mp4"
                val mkvName = "${safeName}_$qualityLabel.mkv"
                val webmName = "${safeName}_$qualityLabel.webm"
                val mp4File = java.io.File(cacheDir, "mux_out_${task.id}.mp4")
                val mkvFile = java.io.File(cacheDir, "mux_out_${task.id}.mkv")
                val webmFile = java.io.File(cacheDir, "mux_out_${task.id}.webm")

                // 1) Try lossless MP4 remux with faststart.
                // 2) If MP4 rejects Opus/Vorbis audio, keep video lossless and convert only audio to AAC inside MP4.
                // 3) If VP9/AV1 video still can't go into MP4, try lossless MKV remux.
                // 4) Last resort: Android's MediaMuxer (MP4 or WebM).
                var finalTemp: java.io.File? = null
                var finalName: String = mp4Name
                var finalMime: String = "video/mp4"
                var lastErr: String = ""

                try {
                    val mp4Args = arrayOf(
                        "-y",
                        "-fflags", "+genpts",
                        "-i", videoTemp.absolutePath,
                        "-i", audioTemp.absolutePath,
                        "-c", "copy",
                        "-map", "0:v:0",
                        "-map", "1:a:0",
                        "-movflags", "+faststart",
                        mp4File.absolutePath,
                    )
                    val mp4Session = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(mp4Args)
                    if (com.arthenica.ffmpegkit.ReturnCode.isSuccess(mp4Session.returnCode) && mp4File.length() > 0L) {
                        finalTemp = mp4File
                        finalName = mp4Name
                        finalMime = "video/mp4"
                    } else {
                        lastErr = "mp4 rc=${mp4Session.returnCode}: ${mp4Session.allLogsAsString.orEmpty().takeLast(300)}"
                        dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "FFmpeg mp4 copy failed, trying mp4+aac ($lastErr)")
                        mp4File.delete()
                        val mp4AacArgs = arrayOf(
                            "-y",
                            "-fflags", "+genpts",
                            "-i", videoTemp.absolutePath,
                            "-i", audioTemp.absolutePath,
                            "-c:v", "copy",
                            "-c:a", "aac",
                            "-b:a", "192k",
                            "-map", "0:v:0",
                            "-map", "1:a:0",
                            "-movflags", "+faststart",
                            mp4File.absolutePath,
                        )
                        val mp4AacSession = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(mp4AacArgs)
                        if (com.arthenica.ffmpegkit.ReturnCode.isSuccess(mp4AacSession.returnCode) && mp4File.length() > 0L) {
                            finalTemp = mp4File
                            finalName = mp4Name
                            finalMime = "video/mp4"
                        } else {
                            lastErr = "mp4+aac rc=${mp4AacSession.returnCode}: ${mp4AacSession.allLogsAsString.orEmpty().takeLast(300)}"
                            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "FFmpeg mp4+aac failed, trying mkv ($lastErr)")
                            mp4File.delete()
                            val mkvArgs = arrayOf(
                                "-y",
                                "-fflags", "+genpts",
                                "-i", videoTemp.absolutePath,
                                "-i", audioTemp.absolutePath,
                                "-c", "copy",
                                "-map", "0:v:0",
                                "-map", "1:a:0",
                                mkvFile.absolutePath,
                            )
                            val mkvSession = com.arthenica.ffmpegkit.FFmpegKit.executeWithArguments(mkvArgs)
                            if (com.arthenica.ffmpegkit.ReturnCode.isSuccess(mkvSession.returnCode) && mkvFile.length() > 0L) {
                                finalTemp = mkvFile
                                finalName = mkvName
                                finalMime = "video/x-matroska"
                            } else {
                                lastErr = "mkv rc=${mkvSession.returnCode}: ${mkvSession.allLogsAsString.orEmpty().takeLast(300)}"
                                dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "FFmpeg mkv mux failed ($lastErr)")
                                mkvFile.delete()
                            }
                        }
                    }
                } catch (t: Throwable) {
                    lastErr = "${t.javaClass.simpleName}: ${t.message}"
                    dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "FFmpeg threw, trying MediaMuxer ($lastErr)")
                    mp4File.delete()
                    mkvFile.delete()
                }

                if (finalTemp == null && !task.cancelled) {
                    val muxed = muxWithMediaMuxer(videoTemp, audioTemp, mp4File, webmFile)
                    if (muxed != null) {
                        finalTemp = muxed
                        val isWebm = muxed.name.endsWith(".webm", ignoreCase = true)
                        finalName = if (isWebm) webmName else mp4Name
                        finalMime = if (isWebm) "video/webm" else "video/mp4"
                    } else {
                        mp4File.delete()
                        webmFile.delete()
                    }
                }

                videoTemp.delete()
                audioTemp.delete()

                if (task.cancelled) {
                    MuxTaskTracker.remove(task.id)
                    mp4File.delete()
                    mkvFile.delete()
                    webmFile.delete()
                    return@Thread
                }

                val savedPath = finalTemp?.takeIf { it.exists() && it.length() > 0L }?.let {
                    saveToDownloads(appContext, it, finalName, finalMime)
                }
                mp4File.delete()
                mkvFile.delete()
                webmFile.delete()

                Handler(Looper.getMainLooper()).post {
                    if (!savedPath.isNullOrBlank()) {
                        task.stage = MuxTaskTracker.Stage.DONE
                        task.outputPath = savedPath
                        MuxTaskTracker.update(task)
                        Toast.makeText(appContext, "Download complete: $finalName", Toast.LENGTH_LONG).show()
                    } else {
                        task.stage = MuxTaskTracker.Stage.FAILED
                        task.errorMessage = "Couldn't combine video and audio (FFmpeg error)"
                        MuxTaskTracker.update(task)
                        Toast.makeText(
                            appContext,
                            "Couldn't combine video and audio. Check Logs for details or try 360p combined.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                videoTemp.delete()
                audioTemp.delete()
                if (!task.cancelled) {
                    task.stage = MuxTaskTracker.Stage.FAILED
                    task.errorMessage = e.message
                    MuxTaskTracker.update(task)
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(appContext, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                release()
            }
        }
        worker.start()
    }

    /** Native Android fallback muxer (no FFmpeg needed) for compatible MP4/M4A or WebM tracks. */
    private fun muxWithMediaMuxer(
        videoFile: java.io.File,
        audioFile: java.io.File,
        mp4Output: java.io.File,
        webmOutput: java.io.File,
    ): java.io.File? {
        var vExtractor: android.media.MediaExtractor? = null
        var aExtractor: android.media.MediaExtractor? = null
        var muxer: android.media.MediaMuxer? = null
        var started = false
        var chosenOut: java.io.File? = null
        return try {
            vExtractor = android.media.MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
            aExtractor = android.media.MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
            val vIdx = (0 until vExtractor.trackCount).firstOrNull {
                vExtractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            val aIdx = (0 until aExtractor.trackCount).firstOrNull {
                aExtractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val vFmt = vExtractor.getTrackFormat(vIdx)
            val aFmt = aExtractor.getTrackFormat(aIdx)
            val vMime = vFmt.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
            val aMime = aFmt.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
            val useWebm = vMime.contains("vp") || aMime.contains("opus") || aMime.contains("vorbis")
            val format = if (useWebm) {
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            } else {
                android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }
            val target = if (useWebm) webmOutput else mp4Output
            chosenOut = target
            muxer = android.media.MediaMuxer(target.absolutePath, format)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()
            started = true

            val buf = java.nio.ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            vExtractor.selectTrack(vIdx)
            while (true) {
                info.size = vExtractor.readSampleData(buf, 0)
                if (info.size < 0) break
                info.offset = 0
                info.presentationTimeUs = vExtractor.sampleTime.coerceAtLeast(0L)
                info.flags = if (vExtractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(outV, buf, info)
                vExtractor.advance()
            }
            aExtractor.selectTrack(aIdx)
            while (true) {
                info.size = aExtractor.readSampleData(buf, 0)
                if (info.size < 0) break
                info.offset = 0
                info.presentationTimeUs = aExtractor.sampleTime.coerceAtLeast(0L)
                info.flags = if (aExtractor.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(outA, buf, info)
                aExtractor.advance()
            }
            dev.sparkynox.sparkytube.logs.LogRecorder.i("Download", "MediaMuxer fallback ok ($vMime + $aMime -> ${target.name})")
            if (target.length() > 0L) target else null
        } catch (t: Throwable) {
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "MediaMuxer fallback failed: ${t.message}")
            runCatching { chosenOut?.delete() }
            null
        } finally {
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    /**
     * Deletes whatever partial temp files exist and removes the task from
     * the tracker -- called when a cancellation was requested mid-download.
     * No error Toast here since the user asked for this, it's not a failure.
     */
    private fun cleanupCancelled(videoTemp: java.io.File, audioTemp: java.io.File, task: MuxTaskTracker.MuxTask) {
        videoTemp.delete()
        audioTemp.delete()
        MuxTaskTracker.remove(task.id)
    }

    // Shared OkHttp client for all range-chunk downloads -- connection
    // pooling across chunks (and across separate downloads) avoids
    // re-doing TLS handshakes for every single chunk request, which adds
    // up fast when a download is split into 6-8 pieces.
    private val httpClient: okhttp3.OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            // Default OkHttp caps requests to the same host at 5 -- fine
            // for a browser, but wrong here: every download already opens
            // 5 chunk connections to googlevideo.com by design, so a
            // SECOND download queued while the first is running would
            // get stuck waiting behind the first one's chunks for that
            // same 5-slot limit. Raised well above what even several
            // simultaneous downloads' chunk counts would need.
            maxRequestsPerHost = 24
            maxRequests = 24
        }
        okhttp3.OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(24, 60, java.util.concurrent.TimeUnit.SECONDS))
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Downloads url -> destination using multiple parallel byte-range
     * requests instead of one single-connection stream. This is the real
     * fix for downloads sitting at 15-100KB/s while other apps hit 1-2MB/s
     * on the same connection: googlevideo.com's CDN appears to cap
     * per-connection throughput fairly aggressively (this is by design --
     * it's meant to roughly match realtime playback speed for a single
     * player connection), but does NOT cap total throughput across
     * several concurrent range requests to the same URL. Every other fast
     * downloader (IDM, ADM, VidMate, etc.) gets its speed the same way --
     * splitting one file into N ranged chunks and pulling them at once.
     *
     * Falls back to a single non-ranged connection automatically if the
     * server doesn't report Content-Length or rejects Range requests
     * (some CDN edge nodes don't support it) -- see CHUNK_COUNT logic
     * below for exactly when that fallback kicks in.
     */
    private fun downloadToFile(
        url: String,
        destination: java.io.File,
        task: MuxTaskTracker.MuxTask,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ) {
        var lastError: Exception? = null
        for (attempt in 0..1) {
            if (task.cancelled) return
            try {
                downloadChunked(url, destination, task, onProgress)
                return // success
            } catch (e: java.io.InterruptedIOException) {
                throw e // cancellation-triggered interrupt -- don't retry, propagate up
            } catch (e: Exception) {
                lastError = e
                if (attempt == 0) {
                    // One retry on a fresh set of connections -- covers
                    // transient CDN hiccups on one chunk rather than a
                    // permanently broken link.
                    Thread.sleep(800)
                }
            }
        }
        throw lastError ?: java.io.IOException("Download failed")
    }

    private const val MIN_BYTES_PER_CHUNK = 3 * 1024 * 1024L // don't split a chunk smaller than ~3MB

    private fun downloadChunked(
        url: String,
        destination: java.io.File,
        task: MuxTaskTracker.MuxTask,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ) {
        val clen = android.net.Uri.parse(url).getQueryParameter("clen")?.toLongOrNull()
        val partsFile = java.io.File(destination.path + ".parts")
        if (clen != null && clen > 0 && dev.sparkynox.sparkytube.net.SegmentedDownloader.isGoogleVideo(url)) {
            try {
                dev.sparkynox.sparkytube.net.SegmentedDownloader.download(httpClient, url, destination, clen, { task.cancelled }, onProgress)
                return
            } catch (e: java.io.InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                if (task.cancelled) throw java.io.InterruptedIOException("cancelled")
                dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "Segmented download failed (${e.message}), falling back to single GET")
                downloadSingleConnection(url, destination, clen, task, onProgress)
                partsFile.delete()
                return
            }
        }

        // HEAD-equivalent: a tiny ranged GET (first byte only) just to
        // read Content-Length and confirm the server actually honors
        // Range requests, without committing to a full download yet.
        val probeRequest = dev.sparkynox.sparkytube.net.SegmentedDownloader.singleRequest(url, rangeHeader = "bytes=0-0")

        val (totalSize, supportsRange) = httpClient.newCall(probeRequest).execute().use { resp ->
            val contentRange = resp.header("Content-Range") // format: "bytes 0-0/12345678"
            val total = contentRange?.substringAfterLast('/')?.toLongOrNull()
                ?: resp.header("Content-Length")?.toLongOrNull()
                ?: -1L
            val ranged = resp.code == 206 || contentRange != null
            total to ranged
        }

        if (!supportsRange || totalSize <= 0 || totalSize < MIN_BYTES_PER_CHUNK) {
            // Server doesn't support ranges, or file's small enough that
            // splitting wouldn't meaningfully help -- single connection,
            // same as before.
            downloadSingleConnection(url, destination, totalSize, task, onProgress)
            return
        }

        // small segments pulled by a few workers, finished ones are remembered so a retry resumes
        try {
            dev.sparkynox.sparkytube.net.SegmentedDownloader.download(
                httpClient, url, destination, totalSize, { task.cancelled }, onProgress
            )
        } catch (e: java.io.InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            if (task.cancelled) throw java.io.InterruptedIOException("cancelled")
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "Segmented download failed (${e.message}), falling back to single GET")
            downloadSingleConnection(url, destination, totalSize, task, onProgress)
            partsFile.delete()
        }
    }

    /**
     * Fallback path for servers that don't support Range requests, reject
     * parallel range requests with 403, or files too small for chunking to matter.
     */
    private fun downloadSingleConnection(
        url: String,
        destination: java.io.File,
        knownTotal: Long,
        task: MuxTaskTracker.MuxTask,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ) {
        fun executeOnce(cookie: String?) {
            val request = dev.sparkynox.sparkytube.net.SegmentedDownloader.singleRequest(url, cookie = cookie)
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw java.io.IOException("Download failed: HTTP ${response.code}")
                }
                val body = response.body ?: throw java.io.IOException("Empty response")
                val total = if (knownTotal > 0) knownTotal else body.contentLength()

                body.byteStream().use { input ->
                    java.io.FileOutputStream(destination).use { output ->
                        val buffer = ByteArray(65536)
                        var downloaded = 0L
                        var lastReportTime = 0L
                        while (true) {
                            if (task.cancelled) throw java.io.InterruptedIOException("cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportTime > 250) {
                                onProgress(downloaded, total)
                                lastReportTime = now
                            }
                        }
                        onProgress(downloaded, total)
                    }
                }
            }
        }

        try {
            executeOnce(cookie = null)
        } catch (e: java.io.IOException) {
            if (task.cancelled || e.message?.contains("HTTP 403") != true) throw e
            val cookie = runCatching {
                android.webkit.CookieManager.getInstance().getCookie("https://www.youtube.com")
            }.getOrNull()
            if (cookie.isNullOrBlank()) throw e
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "Single GET got 403, retrying with session cookie")
            executeOnce(cookie = cookie)
        }
    }

    private fun startDirectDownload(context: Context, videoUrl: String, safeName: String, qualityLabel: String, videoId: String?, release: () -> Unit, extOverride: String? = null) {
        try {
            val isWebm = videoUrl.contains("webm", ignoreCase = true)
            val extension = extOverride ?: if (isWebm) "webm" else "mp4"
            
            // File name tagged with the user's selected resolution label
            val fileName = "${safeName}_$qualityLabel.$extension"
            val matchedReq = dev.sparkynox.sparkytube.net.SegmentedDownloader.singleRequest(videoUrl)
            val ua = matchedReq.header("User-Agent") ?: "Mozilla/5.0 (Linux; Android 13) SparkyTube"

            val request = DownloadManager.Request(Uri.parse(matchedReq.url.toString())).apply {
                setTitle("$safeName ($qualityLabel)")
                setDescription("Downloading via SparkyTube...")
                addRequestHeader("User-Agent", ua)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }

            val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadId = downloadManager.enqueue(request)
            DownloadQueue.watchDirect(context, downloadId, release)

            // Thumbnail lookup -- DownloadManager itself has no concept of
            // "attach a thumbnail to this download," so this side-table
            // (keyed by DownloadManager's own row id) is what lets
            // DownloadsActivity show the video's thumbnail next to a
            // plain progressive download the same way it already does
            // for adaptive/mux downloads.
            if (!videoId.isNullOrBlank()) {
                DownloadThumbnails.register(downloadId, videoId)
            }

            // DownloadManager fails silently by default -- enqueue()
            // succeeding just means the request was accepted, not that
            // the download will actually complete. Without this listener,
            // a 403 (UA mismatch), an expired/throttled googlevideo.com
            // URL, or a network drop all look identical to the user:
            // nothing happens, no error, download just never shows up.
            registerDownloadCompletionReceiver(context, downloadManager, downloadId)

            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Download started ($qualityLabel)! Check notifications.", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            release()
            e.printStackTrace()
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Listens for this specific download's completion and reports success
     * or failure (with the actual DownloadManager error code translated
     * to something readable) via Toast. Self-unregisters after firing
     * once — each call to downloadVideo() gets its own short-lived
     * receiver rather than one long-lived listener for every download
     * ever started in the app's lifetime.
     */
    private fun registerDownloadCompletionReceiver(context: Context, downloadManager: DownloadManager, downloadId: Long) {
        val appContext = context.applicationContext
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context, intent: android.content.Intent) {
                val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (completedId != downloadId) return

                val query = DownloadManager.Query().setFilterById(downloadId)
                val cursor = downloadManager.query(query)
                cursor?.use {
                    if (it.moveToFirst()) {
                        val statusIndex = it.getColumnIndex(DownloadManager.COLUMN_STATUS)
                        val reasonIndex = it.getColumnIndex(DownloadManager.COLUMN_REASON)
                        val status = if (statusIndex >= 0) it.getInt(statusIndex) else -1
                        val reason = if (reasonIndex >= 0) it.getInt(reasonIndex) else -1

                        if (status == DownloadManager.STATUS_SUCCESSFUL) {
                            Toast.makeText(appContext, "Download complete", Toast.LENGTH_SHORT).show()
                        } else if (status == DownloadManager.STATUS_FAILED) {
                            Toast.makeText(appContext, "Download failed: ${describeFailureReason(reason)}", Toast.LENGTH_LONG).show()
                        }
                    }
                }

                try {
                    appContext.unregisterReceiver(this)
                } catch (e: Exception) {
                    // Already unregistered or never registered (activity
                    // torn down mid-download, etc.) -- not worth surfacing,
                    // the download outcome itself was already reported above.
                }
            }
        }

        val filter = android.content.IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, filter)
        }
    }

    private fun describeFailureReason(reason: Int): String = when (reason) {
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "network data error"
        DownloadManager.ERROR_CANNOT_RESUME -> "couldn't resume"
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage not found"
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "file already exists"
        DownloadManager.ERROR_FILE_ERROR -> "file error"
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage space"
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "too many redirects"
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "server rejected the request (likely an expired/invalid link — try again from the video)"
        else -> "unknown error (code $reason)"
    }

    private fun mimeTypeForExt(ext: String): String = when (ext.lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus" -> "audio/opus"
        else -> "video/mp4"
    }

    /**
     * Publishes a completed temp file from cacheDir into the public Downloads folder.
     * Uses MediaStore.Downloads on Android 10+ (API 29+) so Scoped Storage never throws EPERM.
     */
    private fun saveToDownloads(
        context: Context,
        source: java.io.File,
        displayName: String,
        mimeType: String,
    ): String? {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw java.io.IOException("MediaStore returned null uri")
                try {
                    val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("Couldn't open output stream")
                    out.use { dst ->
                        source.inputStream().use { src -> src.copyTo(dst) }
                    }
                    values.clear()
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    "/storage/emulated/0/${Environment.DIRECTORY_DOWNLOADS}/$displayName"
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val out = java.io.File(downloadsDir, displayName)
                source.copyTo(out, overwrite = true)
                android.media.MediaScannerConnection.scanFile(context, arrayOf(out.absolutePath), arrayOf(mimeType), null)
                out.absolutePath
            }
        } catch (e: Exception) {
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Download", "saveToDownloads failed for $displayName: ${e.message}")
            null
        }
    }

    /**
     * Iterates by Unicode code points (never UTF-16 chars) so 4-byte emoji/mathematical-bold titles
     * never get sliced into invalid lone surrogates (which cause EPERM/EINVAL on Android FUSE).
     */
    private fun sanitizeFileName(name: String): String {
        val sb = StringBuilder()
        var i = 0
        var cpCount = 0
        var utf8Bytes = 0
        while (i < name.length && cpCount < 60 && utf8Bytes < 140) {
            val cp = name.codePointAt(i)
            val charLen = Character.charCount(cp)
            i += charLen
            // Drop lone surrogates and control chars
            if (cp in 0xD800..0xDFFF || cp < 0x20 || cp == 0x7F) continue
            val mapped = if (cp < 128 && "\\/:*?\"<>|".indexOf(cp.toChar()) >= 0) '_'.code else cp
            val piece = String(Character.toChars(mapped))
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (utf8Bytes + pieceBytes > 140) break
            sb.append(piece)
            utf8Bytes += pieceBytes
            cpCount++
        }
        return sb.toString()
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.', '_')
    }
}
