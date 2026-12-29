package org.fcitx.fcitx5.android.plugin.quicksend

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import org.fcitx.fcitx5.android.common.ipc.IQuickSendService

private const val TAG = "QuickSendMainService"
private val FCITX_APP_ID get() = BuildConfig.FCITX_APP_ID
private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)

/**
 * 插件 Service：fcitx5-android 主程序会 bind 本 Service。
 *
 * 被 bind 时，本服务反向 bind 主程序的 [IQuickSendService]，并将代理存入
 * [RemoteServiceHolder]，供 [QuickSendExecutor] 发送按键 / 文本。
 */
class MainService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val messenger by lazy { Messenger(mainHandler) }

    private var fcitxBound = false
    private var isBound = false
    private var reconnectAttempts = 0
    private var reconnectRunnable: Runnable? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            cancelReconnect()
            reconnectAttempts = 0
            RemoteServiceHolder.service = IQuickSendService.Stub.asInterface(service)
            AppLog.i(TAG, "Connected to fcitx5-android")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            RemoteServiceHolder.service = null
            AppLog.w(TAG, "Disconnected from fcitx5-android")
        }

        override fun onBindingDied(name: ComponentName) {
            AppLog.w(TAG, "Binding died for fcitx5-android, reconnecting")
            handleDeadBinding("binding died")
        }

        override fun onNullBinding(name: ComponentName) {
            AppLog.w(TAG, "Null binding from fcitx5-android")
            handleDeadBinding("null binding")
        }
    }

    override fun onBind(intent: Intent): IBinder {
        fcitxBound = true
        AppLog.i(TAG, "Bound by fcitx5-android")
        OverlayRestarter.startIfEnabled(this)
        bindRemote("onBind")
        return messenger.binder
    }

    override fun onRebind(intent: Intent?) {
        fcitxBound = true
        AppLog.i(TAG, "Rebound by fcitx5-android")
        OverlayRestarter.startIfEnabled(this)
        bindRemote("onRebind")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        fcitxBound = false
        cancelReconnect()
        unbindRemote()
        AppLog.i(TAG, "Unbound from fcitx5-android")
        return true
    }

    override fun onDestroy() {
        fcitxBound = false
        cancelReconnect()
        unbindRemote()
        super.onDestroy()
    }

    private fun bindRemote(source: String) {
        if (isBound) return
        cancelReconnect()
        try {
            val ok = bindService(
                Intent("$FCITX_APP_ID.quicksend.IPC").setPackage(FCITX_APP_ID),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (ok) {
                isBound = true
            } else {
                runCatching { unbindService(connection) }
                AppLog.w(TAG, "bindService returned false ($source)")
            }
        } catch (e: SecurityException) {
            runCatching { unbindService(connection) }
            AppLog.e(TAG, "bindService denied ($source)", e)
        }
    }

    private fun unbindRemote() {
        RemoteServiceHolder.service = null
        if (isBound) {
            runCatching { unbindService(connection) }
            isBound = false
        }
    }

    private fun handleDeadBinding(reason: String) {
        unbindRemote()
        if (!fcitxBound || reconnectAttempts >= RECONNECT_DELAYS_MS.size) return
        val delayMs = RECONNECT_DELAYS_MS[reconnectAttempts++]
        cancelReconnect()
        val task = Runnable {
            reconnectRunnable = null
            if (fcitxBound) bindRemote("reconnect #$reconnectAttempts ($reason)")
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }
}
