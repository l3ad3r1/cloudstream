package com.lagradost.cloudstream3.utils.downloader

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper2
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.CreateNotificationMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadedFileInfo
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.appendAndDontOverride
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadActionType
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadStatus
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.DownloadType
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.KEY_DOWNLOAD_INFO
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadEvent
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadProgressEvent
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadStatus
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.downloadStatusEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

interface PrismProgressCallback {
    fun onProgress(downloaded: Long, total: Long, speed: Long, state: Int)
    fun onComplete(success: Boolean, path: String?, error: String?)
}

object PrismBridge {
    private const val TAG = "PrismBridge"
    private const val STATE_PAUSED = 4
    private const val STATE_COMPLETED = 5
    private const val STATE_FAILED = 6
    private const val STATE_CANCELLED = 7

    private val initialized = AtomicBoolean(false)
    private val nextJobId = AtomicLong(1L)

    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("prism_jni")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "libprism_jni.so not available, falling back to built-in downloader", t)
            false
        }
    }

    @JvmStatic
    external fun nativeInit(context: Context, maxConnections: Int): Boolean

    @JvmStatic
    external fun nativeStartDownload(
        jobId: Long,
        requestJson: String,
        resumePath: String,
        isMedia: Boolean,
        tryResume: Boolean,
        callback: PrismProgressCallback
    ): Boolean

    @JvmStatic
    external fun nativePause(jobId: Long): Boolean

    @JvmStatic
    external fun nativeCancel(jobId: Long, deleteFile: Boolean): Boolean

    private fun ensureInitialized(context: Context, maxConnections: Int) {
        if (initialized.compareAndSet(false, true)) {
            nativeInit(context.applicationContext, maxConnections)
        }
    }

    private fun buildRequestJson(
        link: ExtractorLink,
        tempDir: File,
        fileName: String,
        connections: Int,
        isMedia: Boolean,
        userAgent: String
    ): String {
        val headersArray = JSONArray()
        val mergedHeaders = link.headers.appendAndDontOverride(mapOf("user-agent" to userAgent))
        for ((k, v) in mergedHeaders) {
            headersArray.put(JSONArray().put(k).put(v))
        }

        val dest = JSONObject()
            .put("dir", tempDir.absolutePath)
            .put("file_name", fileName)
            .put("conflict", "overwrite")

        val root = JSONObject()
            .put("url", link.url.replace(" ", "%20"))
            .put("destination", dest)
            .put("headers", headersArray)
            .put("connections", connections.coerceIn(1, 32))

        if (link.referer.isNotBlank()) {
            root.put("referer", link.referer)
        }
        if (isMedia) {
            root.put("remux", false)
            root.put(
                "kind",
                when (link.type) {
                    ExtractorLinkType.M3U8 -> "hls"
                    ExtractorLinkType.DASH -> "dash"
                    else -> "auto"
                }
            )
        }
        return root.toString()
    }

    suspend fun downloadWithPrism(
        context: Context,
        link: ExtractorLink,
        name: String,
        folder: String,
        extension: String,
        parentId: Int,
        tryResume: Boolean,
        parallelConnections: Int,
        minimumSize: Long,
        userAgent: String,
        createNotificationCallback: (CreateNotificationMetadata) -> Unit,
    ): DownloadStatus = withContext(Dispatchers.IO) {
        if (!isAvailable) return@withContext DownloadStatus.BadConfig
        ensureInitialized(context, parallelConnections)

        val (baseFile, basePath) = context.getBasePath()
        if (baseFile == null) return@withContext DownloadStatus.BadConfig

        val isMedia = link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH
        val displayName = VideoDownloadManager.getDisplayName(name, extension)
        val baseDir = File(context.filesDir, "prism_downloads")
        baseDir.listFiles()?.forEach { dir ->
            val dirId = dir.name.toIntOrNull()
            if (dir.isDirectory && dirId != parentId && (dirId == null || dirId !in downloadStatus)) {
                dir.deleteRecursively()
            }
        }
        val tempDir = File(baseDir, parentId.toString())
        tempDir.mkdirs()
        val resumeFile = File(tempDir, "resume_state.json")

        val connections = maxOf(parallelConnections, 8).coerceAtMost(32)
        VideoDownloadManager.downloadConnections[parentId] = connections
        val resolvedHls = if (link.type == ExtractorLinkType.M3U8) {
            resolveHlsStreams(link, userAgent)
        } else null
        val effectiveLink = if (resolvedHls != null && resolvedHls.videoUrl != link.url) {
            object : ExtractorLink(
                source = link.source,
                name = link.name,
                url = resolvedHls.videoUrl,
                referer = link.referer,
                quality = link.quality,
                type = link.type,
                headers = link.headers,
                extractorData = link.extractorData,
            ) {}
        } else {
            link
        }
        val requestJson = buildRequestJson(
            link = effectiveLink,
            tempDir = tempDir,
            fileName = displayName,
            connections = connections,
            isMedia = isMedia,
            userAgent = userAgent
        )

        val jobId = nextJobId.getAndIncrement()
        val linkHash = link.url.hashCode()
        var resumeNext = tryResume
        var currentStatus = DownloadType.IsPending
        var lastPersistedInfoMs = 0L

        fun emitStatus(
            type: DownloadType,
            downloaded: Long,
            total: Long,
            speed: Long
        ) {
            currentStatus = type
            val safeTotal = if (total > 0L) total else downloaded
            val now = System.currentTimeMillis()
            if (safeTotal > 0L && (type == DownloadType.IsPaused || now - lastPersistedInfoMs >= 5000L)) {
                lastPersistedInfoMs = now
                setKey(
                    KEY_DOWNLOAD_INFO,
                    parentId.toString(),
                    DownloadedFileInfo(
                        totalBytes = safeTotal,
                        relativePath = folder,
                        displayName = displayName,
                        basePath = basePath,
                        linkHash = linkHash
                    )
                )
            }
            createNotificationCallback(
                CreateNotificationMetadata(
                    type = type,
                    bytesDownloaded = downloaded,
                    bytesTotal = safeTotal,
                    bytesPerSecond = speed
                )
            )
            downloadStatus[parentId] = type
            VideoDownloadManager.downloadSpeed[parentId] = speed
            downloadProgressEvent(Triple(parentId, downloaded, safeTotal))
            downloadStatusEvent(parentId to type)
        }

        val cancelRequested = AtomicBoolean(false)
        val pauseRequested = AtomicBoolean(false)

        val listener: (Pair<Int, DownloadActionType>) -> Unit = { (id, action) ->
            if (id == parentId) {
                when (action) {
                    DownloadActionType.Pause -> {
                        pauseRequested.set(true)
                        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                            nativePause(jobId)
                        }
                    }
                    DownloadActionType.Stop -> {
                        cancelRequested.set(true)
                        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                            nativeCancel(jobId, true)
                        }
                    }
                    DownloadActionType.Resume -> {
                        pauseRequested.set(false)
                    }
                }
            }
        }

        downloadEvent += listener
        try {
            while (isActive) {
                val doneDeferred = CompletableDeferred<Triple<Boolean, String?, String?>>()
                val callback = object : PrismProgressCallback {
                    override fun onProgress(downloaded: Long, total: Long, speed: Long, state: Int) {
                        val mapped = when (state) {
                            STATE_PAUSED -> DownloadType.IsPaused
                            STATE_COMPLETED -> DownloadType.IsDone
                            STATE_FAILED -> DownloadType.IsFailed
                            STATE_CANCELLED -> DownloadType.IsStopped
                            else -> DownloadType.IsDownloading
                        }
                        emitStatus(mapped, downloaded, total, speed)
                    }

                    override fun onComplete(success: Boolean, path: String?, error: String?) {
                        doneDeferred.complete(Triple(success, path, error))
                    }
                }

                emitStatus(DownloadType.IsPending, 0L, 0L, 0L)
                val started = nativeStartDownload(
                    jobId = jobId,
                    requestJson = requestJson,
                    resumePath = resumeFile.absolutePath,
                    isMedia = isMedia,
                    tryResume = resumeNext || resumeFile.exists(),
                    callback = callback
                )
                if (!started) {
                    return@withContext DownloadStatus.Failed(IOException("Failed to start Prism download"))
                }

                val (success, outPath, error) = doneDeferred.await()

                if (cancelRequested.get()) {
                    emitStatus(DownloadType.IsStopped, 0L, 0L, 0L)
                    tempDir.deleteRecursively()
                    return@withContext DownloadStatus.Stopped
                }

                if (pauseRequested.get()) {
                    emitStatus(DownloadType.IsPaused, 0L, 0L, 0L)
                    while (pauseRequested.get() && !cancelRequested.get() && isActive) {
                        delay(200)
                    }
                    if (cancelRequested.get()) {
                        nativeCancel(jobId, true)
                        emitStatus(DownloadType.IsStopped, 0L, 0L, 0L)
                        tempDir.deleteRecursively()
                        return@withContext DownloadStatus.Stopped
                    }
                    resumeNext = true
                    continue
                }

                if (!success || outPath == null) {
                    emitStatus(DownloadType.IsFailed, 0L, 0L, 0L)
                    return@withContext DownloadStatus.Failed(IOException(error ?: "Prism download failed"))
                }

                val srcFile = File(outPath)
                if (!srcFile.exists() || srcFile.length() < minimumSize) {
                    srcFile.delete()
                    emitStatus(DownloadType.IsFailed, 0L, 0L, 0L)
                    return@withContext DownloadStatus.InvalidInput
                }

                val audioUrl = resolvedHls?.audioUrl
                val audioFile = if (isMedia && !audioUrl.isNullOrBlank()) {
                    downloadAuxiliaryHls(
                        audioUrl = audioUrl,
                        link = effectiveLink,
                        tempDir = tempDir,
                        connections = connections,
                        userAgent = userAgent
                    )
                } else null

                val fileToCopy = if (isMedia) {
                    if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
                        remuxVideoAndAudioToMp4(context, srcFile, audioFile, tempDir).also { muxed ->
                            if (muxed != srcFile) srcFile.delete()
                            File(tempDir, "audio_dl").deleteRecursively()
                        }
                    } else {
                        remuxToMp4IfNeeded(context, srcFile, tempDir).also { remuxed ->
                            if (remuxed != srcFile) srcFile.delete()
                        }
                    }
                } else {
                    srcFile
                }

                val finalSize = fileToCopy.length()
                var actualDisplayName = displayName
                val streamData = try {
                    VideoDownloadManager.setupStream(
                        baseFile = baseFile,
                        name = name,
                        folder = folder,
                        extension = extension,
                        tryResume = false
                    )
                } catch (e: IOException) {
                    Log.w(TAG, "setupStream failed for '$displayName' in '$folder', retrying with unique name", e)
                    val uniqueName = "${name}_${System.currentTimeMillis() % 10000}"
                    actualDisplayName = VideoDownloadManager.getDisplayName(uniqueName, extension)
                    VideoDownloadManager.setupStream(
                        baseFile = baseFile,
                        name = uniqueName,
                        folder = folder,
                        extension = extension,
                        tryResume = false
                    )
                }
                streamData.open().use { out ->
                    fileToCopy.inputStream().use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
                tempDir.deleteRecursively()

                setKey(
                    KEY_DOWNLOAD_INFO,
                    parentId.toString(),
                    DownloadedFileInfo(
                        totalBytes = finalSize,
                        relativePath = folder,
                        displayName = actualDisplayName,
                        basePath = basePath,
                        linkHash = linkHash
                    )
                )
                emitStatus(DownloadType.IsDone, finalSize, finalSize, 0L)
                return@withContext DownloadStatus.Success
            }
            DownloadStatus.Stopped
        } catch (t: Throwable) {
            logError(t)
            tempDir.deleteRecursively()
            if (currentStatus != DownloadType.IsStopped) {
                emitStatus(DownloadType.IsFailed, 0L, 0L, 0L)
            }
            DownloadStatus.Failed(t)
        } finally {
            downloadEvent -= listener
            downloadStatus -= parentId
            VideoDownloadManager.downloadConnections.remove(parentId)
            VideoDownloadManager.downloadSpeed.remove(parentId)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun remuxToMp4IfNeeded(
        context: Context,
        srcFile: File,
        tempDir: File
    ): File {
        val remuxed = File(tempDir, "remuxed_${srcFile.nameWithoutExtension}.mp4")
        val done = CompletableDeferred<Boolean>()
        return try {
            withContext(Dispatchers.Main) {
                val transformer = Transformer.Builder(context)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            done.complete(true)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            Log.w(TAG, "Media3 remux failed, falling back to raw stream", exportException)
                            done.complete(false)
                        }
                    })
                    .build()
                transformer.start(MediaItem.fromUri(Uri.fromFile(srcFile)), remuxed.absolutePath)
            }
            if (done.await() && remuxed.exists() && remuxed.length() > 0L) {
                remuxed
            } else {
                remuxed.delete()
                srcFile
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Media3 remux unavailable, falling back to raw stream", t)
            remuxed.delete()
            srcFile
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun remuxVideoAndAudioToMp4(
        context: Context,
        videoFile: File,
        audioFile: File,
        tempDir: File
    ): File {
        val remuxed = File(tempDir, "muxed_${videoFile.nameWithoutExtension}.mp4")
        val done = CompletableDeferred<Boolean>()
        return try {
            withContext(Dispatchers.Main) {
                val transformer = Transformer.Builder(context)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            done.complete(true)
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            Log.w(TAG, "Media3 A/V mux failed, falling back to video-only remux", exportException)
                            done.complete(false)
                        }
                    })
                    .build()
                val videoSeq = EditedMediaItemSequence.Builder(
                    listOf(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(videoFile))).build())
                ).build()
                val audioSeq = EditedMediaItemSequence.Builder(
                    listOf(EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(audioFile))).build())
                ).build()
                val composition = Composition.Builder(listOf(videoSeq, audioSeq)).build()
                transformer.start(composition, remuxed.absolutePath)
            }
            if (done.await() && remuxed.exists() && remuxed.length() > 0L) {
                remuxed
            } else {
                remuxed.delete()
                remuxToMp4IfNeeded(context, videoFile, tempDir)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Media3 A/V mux unavailable, falling back to video-only remux", t)
            remuxed.delete()
            remuxToMp4IfNeeded(context, videoFile, tempDir)
        }
    }

    private data class HlsResolvedStreams(
        val videoUrl: String,
        val audioUrl: String?,
    )

    private suspend fun resolveHlsStreams(
        link: ExtractorLink,
        userAgent: String
    ): HlsResolvedStreams? = try {
        val headers = link.headers.appendAndDontOverride(
            mapOf("user-agent" to userAgent) +
                if (link.referer.isNotBlank()) mapOf("referer" to link.referer) else emptyMap()
        )
        val playlistText = app.get(link.url, headers = headers, verify = false).text
        val info = M3u8Helper2.parseMasterInfo(link.url, playlistText) ?: return null
        val targetQuality = link.quality
        val selectedVariant = if (targetQuality > 0) {
            info.variants.firstOrNull { it.first == targetQuality }
                ?: info.variants.maxByOrNull { it.first }
        } else {
            info.variants.maxByOrNull { it.first }
        } ?: return null

        HlsResolvedStreams(
            videoUrl = selectedVariant.second,
            audioUrl = info.defaultAudioUrl
        )
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to resolve master HLS playlist, using original URL", t)
        null
    }

    private suspend fun downloadAuxiliaryHls(
        audioUrl: String,
        link: ExtractorLink,
        tempDir: File,
        connections: Int,
        userAgent: String
    ): File? = try {
        val audioDir = File(tempDir, "audio_dl").apply { mkdirs() }
        val audioResume = File(audioDir, "audio_resume.json")
        val audioJobId = nextJobId.getAndIncrement()
        val audioLink = object : ExtractorLink(
            source = link.source,
            name = "${link.name}_audio",
            url = audioUrl,
            referer = link.referer,
            quality = link.quality,
            type = ExtractorLinkType.M3U8,
            headers = link.headers,
            extractorData = link.extractorData,
        ) {}
        val audioReq = buildRequestJson(
            link = audioLink,
            tempDir = audioDir,
            fileName = "audio_stream.ts",
            connections = connections,
            isMedia = true,
            userAgent = userAgent
        )
        val done = CompletableDeferred<String?>()
        val cb = object : PrismProgressCallback {
            override fun onProgress(downloaded: Long, total: Long, speed: Long, state: Int) {}
            override fun onComplete(success: Boolean, path: String?, error: String?) {
                done.complete(if (success) path else null)
            }
        }
        val started = nativeStartDownload(
            jobId = audioJobId,
            requestJson = audioReq,
            resumePath = audioResume.absolutePath,
            isMedia = true,
            tryResume = false,
            callback = cb
        )
        if (!started) null else done.await()?.let { File(it) }
    } catch (t: Throwable) {
        Log.w(TAG, "Auxiliary audio HLS download failed", t)
        null
    }
}
