/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.ProxyConfig
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.VoiceHttp
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.SherpaModelFiles
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.SherpaModelNames
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException

/**
 * 模型下载状态。
 */
sealed interface DownloadState {
    object Idle : DownloadState
    data class Downloading(val percent: Int, val label: String = "") : DownloadState // 0..100；-1 表示未知总大小
    object Ready : DownloadState
    data class Failed(val message: String) : DownloadState
}

/**
 * 运行时下载 + 管理 Sherpa 中文流式模型。
 *
 * 默认下载 `.tar.bz2` 压缩包（GitHub Releases），解压到 `sherpa/zh-large-2025/`。
 * 同时也兼容旧版逐文件下载（HuggingFace base URL）。
 */
object VoiceModelManager {

    private const val TAG = "VoiceModel"

    const val MODEL_DIR_NAME = "sherpa/zh-large-2025"

    /** 默认下载源（GitHub Releases .tar.bz2）。用户可在设置页改为镜像或 HuggingFace URL。 */
    const val DEFAULT_BASE_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30.tar.bz2"

    fun modelDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, MODEL_DIR_NAME)

    fun isReady(context: Context, names: SherpaModelNames = SherpaModelNames()): Boolean = try {
        SherpaModelFiles.resolve(modelDir(context), names)
        true
    } catch (e: Exception) {
        false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioMutex = Mutex()
    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()
    private var job: Job? = null

    /** 启动下载（若进行中则先取消）。状态经 [state] 流出。 */
    fun download(context: Context, baseUrl: String, names: SherpaModelNames, proxy: ProxyConfig) {
        val appCtx = context.applicationContext
        val prev = job
        VoiceLog.i(
            TAG,
            "download: baseUrl=${baseUrl.trimEnd('/')}, proxy=${if (proxy.enabled) "${proxy.type} ${proxy.host}:${proxy.port}" else "none"}"
        )
        job = scope.launch {
            prev?.cancelAndJoin()
            _state.value = DownloadState.Downloading(0)
            try {
                ioMutex.withLock {
                    if (baseUrl.endsWith(".tar.bz2", ignoreCase = true)) {
                        downloadAndExtractTarBz2(appCtx, baseUrl, names, proxy)
                    } else {
                        downloadIndividualFiles(appCtx, baseUrl.trimEnd('/'), names, proxy)
                    }
                }
                val ready = isReady(appCtx, names)
                _state.value = if (ready) DownloadState.Ready
                else DownloadState.Failed("Model files incomplete after download")
                VoiceLog.i(TAG, "download finished, ready=$ready")
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (_state.value is DownloadState.Downloading) _state.value = DownloadState.Idle
                throw e
            } catch (t: Throwable) {
                VoiceLog.e(TAG, "download failed: ${t.message}", t)
                _state.value = DownloadState.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        if (_state.value is DownloadState.Downloading) _state.value = DownloadState.Idle
    }

    fun delete(context: Context, names: SherpaModelNames = SherpaModelNames()) {
        val appCtx = context.applicationContext
        val prev = job
        job = scope.launch {
            prev?.cancelAndJoin()
            ioMutex.withLock {
                val dir = modelDir(appCtx)
                (names.all() + names.all().map { "$it.part" } + listOf("model.tar.bz2.part"))
                    .forEach { runCatching { File(dir, it).delete() } }
            }
            _state.value = DownloadState.Idle
        }
    }

    /** 下载完成或删除后，刷新就绪态（设置页 onResume 调用）。 */
    fun refresh(context: Context, names: SherpaModelNames = SherpaModelNames()) {
        val appCtx = context.applicationContext
        if (_state.value !is DownloadState.Downloading) {
            _state.value = if (isReady(appCtx, names)) DownloadState.Ready else DownloadState.Idle
        }
    }

    private suspend fun downloadAndExtractTarBz2(
        context: Context,
        url: String,
        names: SherpaModelNames,
        proxy: ProxyConfig
    ) {
        val dir = modelDir(context)
        dir.mkdirs()
        val client = VoiceHttp.client(proxy)
        var total = contentLength(client, url)
        VoiceLog.i(TAG, "download tar.bz2: $url, total≈$total bytes → ${dir.absolutePath}")

        val tmp = File(dir, "model.tar.bz2.part")
        var downloaded = 0L
        try {
            streamToFile(client, url, tmp, onContentLength = { len ->
                if (total <= 0L && len > 0L) total = len
            }) { delta ->
                downloaded += delta
                if (total > 0L) {
                    val pct = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                    _state.value = DownloadState.Downloading(pct, "下载中 $pct%")
                } else {
                    _state.value = DownloadState.Downloading(-1, "下载中 ${downloaded / 1024} KB")
                }
            }
            VoiceLog.i(TAG, "download done (${tmp.length()} bytes), extracting...")
            _state.value = DownloadState.Downloading(-1, "解压中…")
            extractTarBz2(tmp, dir, names)
            VoiceLog.i(TAG, "extraction complete")
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /** 解压 .tar.bz2 → [destDir]，仅提取 [names.all()] 中的普通文件，写入 .part 后整组原子替换。 */
    private suspend fun extractTarBz2(archive: File, destDir: File, names: SherpaModelNames) =
        withContext(Dispatchers.IO) {
            val wanted = names.all().map { SherpaModelNames.sanitizeFileName(it, it) }.toSet()
            val maxTotalBytes = 1024L * 1024 * 1024 // 1 GB 上限防解压炸弹
            var totalBytes = 0L
            val staged = HashMap<String, File>()
            try {
                BZip2CompressorInputStream(BufferedInputStream(archive.inputStream())).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        while (true) {
                            ensureActive()
                            val entry: TarArchiveEntry = tarIn.nextEntry ?: break
                            // 仅提取普通文件，跳过目录/软链/硬链防止覆盖真文件
                            if (!entry.isFile) continue
                            val name = File(entry.name).name
                            if (name !in wanted) continue
                            val part = File(destDir, "$name.part")
                            part.outputStream().buffered().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    ensureActive()
                                    val n = tarIn.read(buf)
                                    if (n <= 0) break
                                    totalBytes += n
                                    if (totalBytes > maxTotalBytes) {
                                        throw IOException("Archive exceeds maximum allowed uncompressed size")
                                    }
                                    out.write(buf, 0, n)
                                }
                            }
                            staged[name] = part
                            VoiceLog.d(TAG, "staged: $name (${part.length()} bytes)")
                        }
                    }
                }
                if (staged.size < wanted.size) {
                    throw IOException("Archive missing files: expected $wanted, found ${staged.keys}")
                }
                for ((name, part) in staged) {
                    val target = File(destDir, name)
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) {
                        throw IOException("Failed to finalize $name")
                    }
                }
            } finally {
                staged.values.forEach { if (it.exists()) runCatching { it.delete() } }
            }
        }

    private suspend fun downloadIndividualFiles(
        context: Context,
        baseUrl: String,
        names: SherpaModelNames,
        proxy: ProxyConfig
    ) = withContext(Dispatchers.IO) {
        val dir = modelDir(context)
        dir.mkdirs()
        val client = VoiceHttp.client(proxy)
        val total = names.all().sumOf { contentLength(client, "$baseUrl/$it") }
        VoiceLog.i(TAG, "download: ${names.all().size} files, total≈$total bytes → ${dir.absolutePath}")
        var downloaded = 0L
        val count = names.all().size
        for ((i, rawName) in names.all().withIndex()) {
            ensureActive()
            val name = SherpaModelNames.sanitizeFileName(rawName, rawName)
            val target = File(dir, name)
            val part = File(dir, "$name.part")
            VoiceLog.d(TAG, "download file: $name")
            try {
                streamToFile(client, "$baseUrl/$name", part) { delta ->
                    downloaded += delta
                    if (total > 0L) {
                        val pct = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                        _state.value = DownloadState.Downloading(pct, "下载中 ($pct%) · $name · ${i + 1}/$count")
                    } else {
                        _state.value = DownloadState.Downloading(-1, "下载中 · $name · ${i + 1}/$count")
                    }
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    throw IOException("Failed to finalize $name")
                }
            } finally {
                if (part.exists()) runCatching { part.delete() }
            }
            VoiceLog.d(TAG, "download file done: $name (${target.length()} bytes)")
        }
        SherpaModelFiles.resolve(dir, names)
    }

    private fun contentLength(client: okhttp3.OkHttpClient, url: String): Long =
        runCatching {
            client.newCall(Request.Builder().url(url).head().build()).execute().use { resp ->
                resp.body?.contentLength() ?: 0L
            }
        }.getOrDefault(0L).coerceAtLeast(0L)

    private suspend fun streamToFile(
        client: okhttp3.OkHttpClient,
        url: String,
        dest: File,
        onContentLength: (Long) -> Unit = {},
        onProgress: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        val call = client.newCall(Request.Builder().url(url).build())
        val response = suspendCancellableCoroutine<Response> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response) else response.close()
                }
            })
        }
        response.use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $url")
            val body = resp.body ?: throw IOException("Empty body for $url")
            val len = body.contentLength()
            if (len > 0L) onContentLength(len)
            val input = body.byteStream()
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    onProgress(n.toLong())
                }
            }
        }
    }
}
