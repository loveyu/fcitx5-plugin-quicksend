/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.alibaba

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.WebSocket
import org.fcitx.fcitx5.android.plugin.quicksend.voice.ErrorKind
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RecognitionEvent
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RemoteAsrException
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceLog
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.ProxyConfig
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.AlibabaCloudAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.BaseWsStreamingRecognizer
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 阿里云智能语音交互实时语音识别（SpeechTranscriber）。
 *
 * 官方协议文档（WebSocket API）：
 *   https://help.aliyun.com/zh/isi/developer-reference/api-reference
 *   https://help.aliyun.com/document_detail/324262.html
 *
 * 消息格式要点（截至 2026-07，以文档为准，若出问题优先查文档更新）：
 * - `message_id`：32 位随机字符串（UUID 去横线），唯一标识当前消息。如 `"05450bf69c53413f8d88aed1ee60xxxx"`。
 * - `task_id`：32 位随机字符串（UUID 去横线），同一会话所有消息保持一致。StartTranscription 时客户端生成，
 *   服务端在 TranscriptionStarted 响应的 header.task_id 中回传（可能与客户端一致或独立生成），
 *   StopTranscription 时必须传回与 TranscriptionStarted 匹配的 task_id。
 * - `appkey`：**在 header 中**，不在 payload 中。
 * - 请求体结构：`{"header": {...}, "payload": {...}}`，无需 `context` 字段。
 *
 * 流程：
 * - `wss://nls-gateway-cn-shanghai.aliyuncs.com/ws/v1?token=<TOKEN>`
 * - 客户端发 StartTranscription → 服务端回 TranscriptionStarted（status=20000000）→ 开始推流
 * - 运行中收到 TranscriptionResultChanged（中间）和 SentenceEnd（稳态句，多句累积）
 * - 客户端发 StopTranscription → 服务端回 TranscriptionComplete
 * - 多句识别：SentenceEnd 结果累积在 [appendStable]，TranscriptionComplete 时一次性 markFinal
 *
 * Token 支持两种方式（优先前者）：
 * 1. 手动填入 token 字段；
 * 2. 提供 AK/SK（accessKeyId + accessKeySecret），连接时自动调用 CreateToken API 获取。
 */
class AlibabaCloudAsrRecognizer(private val config: AlibabaCloudAsrBackend) :
    BaseWsStreamingRecognizer(config.proxy) {

    override val tag: String = "AlibabaASR"
    override val requiresListeningState: Boolean = true

    /** StartTranscription 发出的 task_id，StopTranscription 时回传匹配。 */
    @Volatile private var taskId: String = ""

    override suspend fun buildRequest(): Request {
        val baseUrl = config.url.trim()
        require(baseUrl.isNotBlank()) { "alibaba cloud url is empty" }
        require(config.appKey.isNotBlank()) { "alibaba cloud appKey is empty" }
        val token = resolveToken() ?: throw IllegalStateException("alibaba cloud token is empty and AK/SK not provided")
        val sep = if ('?' in baseUrl) '&' else '?'
        val wsUrl = "$baseUrl${sep}token=${URLEncoder.encode(token, "UTF-8")}"
        VoiceLog.i(tag, "wss to ${baseUrl.take(40)}... appKey=${config.appKey.takeMasked()}")
        return Request.Builder().url(wsUrl).build()
    }

    /**
     * 解析 Token：手动填入优先，否则用 AK/SK 自动获取（进程级按 accessKeyId 缓存，过期自动刷新）。
     */
    private suspend fun resolveToken(): String? {
        if (config.token.isNotBlank()) return config.token
        if (!config.canAutoFetchToken) return null

        val cacheKey = config.accessKeyId
        val cached = tokenCache[cacheKey]
        if (cached != null && cached.isValid) {
            VoiceLog.d(tag, "using cached token, expires at ${cached.expireTime} " +
                "(remaining ${(cached.expireTime - System.currentTimeMillis() / 1000)}s)")
            return cached.id
        }

        VoiceLog.i(tag, "auto-fetching token via CreateToken API")
        val result = withContext(Dispatchers.IO) {
            AlibabaCreateToken.fetchToken(
                config.accessKeyId,
                config.accessKeySecret,
                ProxyConfig.fromUri(config.proxy)
            )
        }
        if (result != null && result.isValid) {
            tokenCache[cacheKey] = result
            VoiceLog.i(tag, "token fetched, expires at ${result.expireTime}")
            return result.id
        }
        VoiceLog.w(tag, "token fetch failed")
        return null
    }

    override fun sendStart(webSocket: WebSocket) {
        // message_id / task_id 必须为 32 位随机字符串（UUID 去横线）
        val msgId = UUID.randomUUID().toString().replace("-", "")
        taskId = msgId
        val startMsg = JSONObject().apply {
            put("header", JSONObject().apply {
                put("appkey", config.appKey)
                put("namespace", "SpeechTranscriber")
                put("name", "StartTranscription")
                put("message_id", msgId)
                put("task_id", taskId)
            })
            put("payload", JSONObject().apply {
                put("format", "pcm")
                // 录音线程固定采集 16kHz PCM，此处与实际采样率保持一致
                put("sample_rate", sampleRate)
                if (config.enableIntermediateResult) put("enable_intermediate_result", true)
                if (config.enablePunctuationPrediction) put("enable_punctuation_prediction", true)
                if (config.enableInverseTextNormalization) put("enable_inverse_text_normalization", true)
            })
        }
        webSocket.send(startMsg.toString())
    }

    override fun sendFinish(webSocket: WebSocket) {
        val msgId = UUID.randomUUID().toString().replace("-", "")
        val stopMsg = JSONObject().apply {
            put("header", JSONObject().apply {
                put("appkey", config.appKey)
                put("namespace", "SpeechTranscriber")
                put("name", "StopTranscription")
                put("message_id", msgId)
                put("task_id", taskId.ifBlank { msgId })
            })
            put("payload", JSONObject())
        }
        webSocket.send(stopMsg.toString())
    }

    override fun handleMessage(webSocket: WebSocket, obj: JSONObject) {
        val header = obj.optJSONObject("header")
        val payload = obj.optJSONObject("payload")
        val name = header?.optString("name", "") ?: ""
        val status = header?.optInt("status", 0) ?: 0

        if (status != 0 && status != 20000000) {
            val statusText = header?.optString("status_text", "unknown error") ?: "unknown error"
            VoiceLog.w(tag, "alibaba error status=$status: $statusText")
            // 40000004 为客户端空闲超时 → 软结束保留已识别内容
            if (status == 40000004) {
                markFinal(RecognitionEvent.Final(lastPartialText))
                return
            }
            if (status == 40000001 && config.accessKeyId.isNotBlank()) {
                tokenCache.remove(config.accessKeyId)
            }
            val kind = classifyStatusCode(status)
            failSession(
                RemoteAsrException("alibaba asr $status: $statusText", kind),
                kind
            )
            return
        }

        taskId = header?.optString("task_id", taskId) ?: taskId

        when (name) {
            "TranscriptionStarted" -> {
                VoiceLog.i(tag, "transcription started (taskId=$taskId)")
                markReady()
                markListening()
            }
            "SentenceBegin" -> {
                VoiceLog.d(tag, "sentence begin: index=${payload?.optInt("index", -1)}")
            }
            "TranscriptionResultChanged" -> {
                val result = payload?.optString("result", "") ?: ""
                if (result.isNotEmpty()) {
                    val display = setPartial(result)
                    eventChannel.trySend(RecognitionEvent.Partial(display))
                }
            }
            "SentenceEnd" -> {
                val result = payload?.optString("result", "") ?: ""
                if (result.isNotEmpty()) {
                    val display = appendStable(result)
                    eventChannel.trySend(RecognitionEvent.Partial(display))
                }
            }
            "TranscriptionComplete" -> {
                VoiceLog.i(tag, "transcription complete")
                markFinal(RecognitionEvent.Final(lastPartialText))
            }
        }
    }

    /** WS 升级失败：401/403 → 鉴权；5xx → 过载。 */
    override fun classifyFailure(t: Throwable, code: Int, body: String?): ErrorKind {
        return when {
            code == 401 || code == 403 -> ErrorKind.RemoteAuth
            code in 500..599 -> ErrorKind.RemoteOverload
            else -> ErrorKind.Generic
        }
    }

    private fun classifyStatusCode(status: Int): ErrorKind = when (status) {
        40000001 -> ErrorKind.RemoteAuth       // Token 过期/无效
        40000002 -> ErrorKind.Generic          // 消息无效
        40000003 -> ErrorKind.Generic          // 参数无效
        40000005 -> ErrorKind.RemoteOverload   // 并发过多
        40000010 -> ErrorKind.RemoteAuth       // 试用期结束 / 欠费（与腾讯 4004/4005 语义统一）
        else -> ErrorKind.Generic
    }

    private fun String.takeMasked(): String =
        if (length <= 4) "***" else take(4) + "***"

    private companion object {
        /** 阿里云成功状态码。 */
        internal const val OK = 20000000
        /** 进程级 Token 缓存（按 accessKeyId 索引），跨会话复用直至过期。 */
        private val tokenCache = ConcurrentHashMap<String, AlibabaCreateToken.TokenResult>()
    }
}
