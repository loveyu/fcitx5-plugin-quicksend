/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.alibaba

import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.SimpleTimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.fcitx.fcitx5.android.plugin.quicksend.voice.ErrorKind
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RemoteAsrException
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceLog
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.ProxyConfig
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.VoiceHttp
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.applyProxy
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.Rfc4648Base64

/**
 * 阿里云智能语音交互 Token 获取（POP 协议 CreateToken API）。
 *
 * 文档：https://help.aliyun.com/zh/isi/getting-started/use-http-or-https-to-obtain-an-access-token
 *
 * 流程：HMAC-SHA1 签名 → GET https://nls-meta.cn-shanghai.aliyuncs.com/?... → 返回 Token.Id + ExpireTime。
 * 签名逻辑无 Android 依赖，纯 JVM，可单测。
 */
object AlibabaCreateToken {

    private const val TAG = "AlibabaToken"
    private const val ALGORITHM = "HmacSHA1"
    private const val UTF8 = "UTF-8"
    private const val TOKEN_API = "https://nls-meta.cn-shanghai.aliyuncs.com/"
    private const val ACTION = "CreateToken"
    private const val VERSION = "2019-02-28"

    /**
     * 获取 Token。返回 [TokenResult] 或 null（失败时）。
     *
     * @param accessKeyId     阿里云 AccessKey ID
     * @param accessKeySecret 阿里云 AccessKey Secret
     * @param proxy           可选代理配置（与后端设置保持一致）
     */
    fun fetchToken(
        accessKeyId: String,
        accessKeySecret: String,
        proxy: ProxyConfig = ProxyConfig.NONE
    ): TokenResult? {
        val params = linkedMapOf(
            "AccessKeyId" to accessKeyId,
            "Action" to ACTION,
            "Version" to VERSION,
            "Timestamp" to iso8601Utc(),
            "Format" to "JSON",
            "RegionId" to "cn-shanghai",
            "SignatureMethod" to "HMAC-SHA1",
            "SignatureVersion" to "1.0",
            "SignatureNonce" to uuid(),
        )
        val queryString = canonicalizedQuery(params)
        val stringToSign = "GET&%2F&${percentEncode(queryString)}"
        val signature = hmacSha1Base64(stringToSign, "$accessKeySecret&")
        val signedUrl = "$TOKEN_API?Signature=${percentEncode(signature)}&$queryString"

        return try {
            val request = okhttp3.Request.Builder().url(signedUrl)
                .header("Accept", "application/json")
                .get().build()
            val client = VoiceHttp.baseBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .applyProxy(proxy)
                .build()
            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    VoiceLog.w(TAG, "CreateToken HTTP ${response.code}: ${rawBody.take(120)}")
                    when (response.code) {
                        400, 401, 403 -> throw RemoteAsrException(
                            "Alibaba CreateToken auth failed (HTTP ${response.code})",
                            ErrorKind.RemoteAuth
                        )
                        in 500..599 -> throw RemoteAsrException(
                            "Alibaba CreateToken server busy (HTTP ${response.code})",
                            ErrorKind.RemoteOverload
                        )
                        else -> return null
                    }
                }
                val obj = org.json.JSONObject(rawBody)
                val tokenObj = obj.optJSONObject("Token") ?: return null
                val id = tokenObj.optString("Id", "")
                val expireTime = tokenObj.optLong("ExpireTime", 0)
                if (id.isEmpty() || expireTime == 0L) null
                else TokenResult(id, expireTime)
            }
        } catch (e: RemoteAsrException) {
            throw e
        } catch (e: Exception) {
            VoiceLog.w(TAG, "CreateToken failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    internal fun canonicalizedQuery(params: Map<String, String>): String {
        val sorted = params.entries.sortedBy { it.key }
        return sorted.joinToString("&") { (k, v) ->
            "${percentEncode(k)}=${percentEncode(v)}"
        }
    }

    internal fun buildStringToSign(params: Map<String, String>): String =
        "GET&%2F&${percentEncode(canonicalizedQuery(params))}"

    internal fun percentEncode(value: String): String {
        return URLEncoder.encode(value, UTF8)
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
    }

    internal fun hmacSha1Base64(data: String, key: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), ALGORITHM))
        return Rfc4648Base64.encode(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    internal fun iso8601Utc(): String {
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        df.timeZone = SimpleTimeZone(0, "GMT")
        return df.format(Date())
    }

    internal fun uuid(): String = UUID.randomUUID().toString()

    /** Token 获取结果，id 为空/expireTime 为 0 表示失败；预留 60s 提前刷新窗口。 */
    data class TokenResult(
        val id: String,
        /** Token 过期时间戳（秒）。 */
        val expireTime: Long,
    ) {
        val isValid: Boolean get() = id.isNotEmpty() && expireTime - 60L > System.currentTimeMillis() / 1000
    }
}
