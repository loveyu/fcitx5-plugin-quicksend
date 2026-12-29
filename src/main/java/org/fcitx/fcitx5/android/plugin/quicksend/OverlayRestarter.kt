package org.fcitx.fcitx5.android.plugin.quicksend

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * 悬浮发送按钮服务的自启动恢复。
 *
 * - 当 [MainService] 被 fcitx5-android 绑定时，直接经 `bindService(QuickSendOverlayService)` 托管，
 *   不受 Android 12+ 后台 `startService()` 限制；
 * - 前台页面（[PluginActivity]）与受保护系统广播（[OverlayBootReceiver]）则通过 [startIfEnabled]
 *   按需拉起，捕获后台限制异常不崩溃。
 */
object OverlayRestarter {

    fun isOverlayActiveConfig(context: Context): Boolean {
        val prefs = context.getSharedPreferences(QuickSendPrefs.FILE, Context.MODE_PRIVATE)
        return prefs.getBoolean(QuickSendPrefs.OVERLAY_ENABLED, false) && Settings.canDrawOverlays(context)
    }

    fun startIfEnabled(context: Context) {
        if (!isOverlayActiveConfig(context)) return
        runCatching {
            context.startService(Intent(context, QuickSendOverlayService::class.java))
        }.onFailure { e ->
            AppLog.w("OverlayRestarter", "Failed to auto-start QuickSendOverlayService: ${e.message}")
        }
    }
}

/** 开机与覆盖更新后的悬浮服务恢复接收器（仅响应受保护系统广播）。 */
class OverlayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        OverlayRestarter.startIfEnabled(context)
    }
}
