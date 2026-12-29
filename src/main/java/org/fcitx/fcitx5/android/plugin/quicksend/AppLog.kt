/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 全应用统一的日志基础设施：logcat + 私有文件持久化（自动滚动，单文件上限 2 MB）。
 *
 * 级别策略：
 * - 默认（[debugEnabled] = false）：仅 **WARN / ERROR** 写 logcat 并落盘，同时保留关键生命周期标记。
 * - 开启调试日志（[debugEnabled] = true）：DEBUG / INFO / WARN / ERROR 全部写 logcat 并落盘。
 * - 所有落盘与 logcat 内容自动经过 [redactSensitive] 脱敏，过滤 URL 账密、常见密钥/Token Query 与授权头。
 */
object AppLog {

    private const val TAG = "AppLog"
    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val FILE_NAME = "app.log"
    private const val DIR_NAME = "logs"

    private val executor =
        Executors.newSingleThreadExecutor { r -> Thread(r, "app-log").apply { isDaemon = true } }

    // SimpleDateFormat 非线程安全，按线程隔离避免多线程并发格式化崩溃或时间错乱
    private val fmtThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    private val urlUserInfoRegex = Regex("""(https?|wss?|socks[45]?)://[^/\s@]+@""", RegexOption.IGNORE_CASE)
    private val sensitiveQueryRegex = Regex(
        """([?&](?:token|access_token|secret|secretid|secretkey|apikey|api_key|appkey|signature|accesskeyid|accesskeysecret|key|password|pass)=)[^&\s"'}\]]+""",
        RegexOption.IGNORE_CASE
    )
    private val authHeaderRegex = Regex("""((?:Authorization|Proxy-Authorization)\s*:\s*(?:Bearer|Basic)\s+)\S+""", RegexOption.IGNORE_CASE)

    @Volatile
    private var file: File? = null

    @Volatile
    private var debugEnabled = false

    fun init(context: Context) {
        val appCtx = context.applicationContext
        file = resolveFile(appCtx)
        debugEnabled = appCtx
            .getSharedPreferences(QuickSendPrefs.FILE, Context.MODE_PRIVATE)
            .getBoolean(QuickSendPrefs.LOG_DEBUG_ENABLED, false)
        writeAsyncRaw(
            "I/$TAG: ----- process started " +
                "(pid=${android.os.Process.myPid()}, debug=$debugEnabled) -----"
        )
    }

    fun setDebugEnabled(context: Context, enabled: Boolean) {
        debugEnabled = enabled
        context.applicationContext
            .getSharedPreferences(QuickSendPrefs.FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(QuickSendPrefs.LOG_DEBUG_ENABLED, enabled).apply()
        writeAsyncRaw("I/$TAG: debug logging ${if (enabled) "enabled" else "disabled"}")
    }

    fun isDebugEnabled(): Boolean = debugEnabled

    /** 日志文件绝对路径（应在 IO 线程调用，避免主线程触发目录检查）。 */
    fun path(context: Context): String = resolveFile(context).absolutePath

    /** 日志文件（用于分享）；不存在或为空则返回 null。 */
    fun file(context: Context): File? =
        resolveFile(context).takeIf { it.exists() && it.length() > 0 }

    /** 清空日志（当前文件 + 滚动历史），并留一条操作记录。 */
    fun clear(context: Context) {
        val f = resolveFile(context)
        executor.execute {
            runCatching {
                File(f.parentFile, "$FILE_NAME.old").delete()
                f.delete()
            }
        }
        writeAsyncRaw("I/$TAG: log cleared")
    }

    /** 清空日志并等待写入队列落盘，避免 UI 紧接读取到清空前旧内容。 */
    suspend fun clearAndWait(context: Context) = withContext(Dispatchers.IO) {
        clear(context)
        val latch = CountDownLatch(1)
        executor.execute { latch.countDown() }
        runCatching { latch.await(3, TimeUnit.SECONDS) }
    }

    /** 仅从文件尾部读取最多 [maxBytes] 字节并截取最后 [maxLines] 行，避免整文件读入内存。 */
    fun readTail(context: Context, maxLines: Int, maxBytes: Int = 64 * 1024): String {
        val f = file(context) ?: return ""
        return runCatching {
            val bytes = RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val toRead = minOf(len, maxBytes.toLong()).toInt()
                if (toRead <= 0) return ""
                raf.seek(len - toRead)
                ByteArray(toRead).also { raf.readFully(it) }
            }
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.lineSequence().toList()
            val trimmed = if (f.length() > maxBytes && lines.size > 1) lines.drop(1) else lines
            trimmed.takeLast(maxLines).joinToString("\n")
        }.getOrDefault("")
    }

    fun d(tag: String, msg: String) = log("D", tag, msg, null)
    fun i(tag: String, msg: String) = log("I", tag, msg, null)
    fun w(tag: String, msg: String, t: Throwable? = null) = log("W", tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = log("E", tag, msg, t)

    /** 安装未捕获异常钩子：同步写入崩溃栈，再交还原默认处理。 */
    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val trace = redactSensitive(Log.getStackTraceString(throwable))
                val banner = "\n$ts E/$TAG: " +
                    "===== FATAL: uncaught exception on ${thread.name} =====\n" +
                    trace + "\n"
                writeSyncRaw(banner)
            } catch (_: Throwable) {
                // 崩溃钩子里绝不能再抛
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** 脱敏 URL 中的 userinfo、常见敏感 query 参数与 Authorization 头。 */
    internal fun redactSensitive(text: String): String {
        if (text.isEmpty()) return text
        var result = urlUserInfoRegex.replace(text, "$1://***@")
        result = sensitiveQueryRegex.replace(result, "$1***")
        result = authHeaderRegex.replace(result, "$1***")
        return result
    }

    internal fun formatTimestamp(now: Date = Date()): String =
        (fmtThreadLocal.get() ?: SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)).format(now)

    private fun log(level: String, tag: String, msg: String, t: Throwable?) {
        if (!debugEnabled && (level == "D" || level == "I")) return
        val safeMsg = redactSensitive(msg)
        val safeTrace = t?.let { "\n" + redactSensitive(Log.getStackTraceString(it)) }.orEmpty()
        val logcatPayload = if (safeTrace.isEmpty()) safeMsg else "$safeMsg$safeTrace"
        when (level) {
            "D" -> Log.d(tag, logcatPayload)
            "I" -> Log.i(tag, logcatPayload)
            "W" -> Log.w(tag, logcatPayload)
            "E" -> Log.e(tag, logcatPayload)
        }
        val f = file ?: return
        val line = try {
            "${formatTimestamp()} $level/$tag: $logcatPayload\n"
        } catch (_: Throwable) {
            return
        }
        executor.execute {
            try {
                if (f.exists() && f.length() > MAX_BYTES) {
                    File(f.parentFile, "$FILE_NAME.old").let { old ->
                        if (old.exists()) old.delete()
                        f.renameTo(old)
                    }
                }
                FileOutputStream(f, true).use { it.write(line.toByteArray()) }
            } catch (_: Throwable) {
                // 日志失败不应影响主流程
            }
        }
    }

    private fun writeAsyncRaw(line: String) {
        val f = file ?: return
        val stamped = try {
            "${formatTimestamp()} ${redactSensitive(line)}\n"
        } catch (_: Throwable) {
            return
        }
        executor.execute {
            try {
                FileOutputStream(f, true).use { it.write(stamped.toByteArray()) }
            } catch (_: Throwable) {
            }
        }
    }

    private fun writeSyncRaw(line: String) {
        val f = file ?: return
        try {
            FileOutputStream(f, true).use { it.write(line.toByteArray()) }
        } catch (_: Throwable) {
        }
    }

    // 统一落盘到应用内部私有目录 filesDir/logs，避免外部存储被第三方读取；FileProvider 已配置 files-path。
    private fun resolveFile(context: Context): File =
        File(File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }, FILE_NAME)
}
