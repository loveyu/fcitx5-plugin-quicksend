/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.common.ipc.IInputWindowStateListener
import org.fcitx.fcitx5.android.common.ipc.IQuickSendService
import org.fcitx.fcitx5.android.plugin.quicksend.AppLog
import org.fcitx.fcitx5.android.plugin.quicksend.BuildConfig
import org.fcitx.fcitx5.android.plugin.quicksend.QuickSendPrefs
import org.fcitx.fcitx5.android.plugin.quicksend.R
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackendStore
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.recognizer
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.LoadResult
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.NativeLibManager
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.SherpaModelHolder
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.SherpaModelNames
import org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa.SherpaRecognizer
import java.io.File

class VoiceOverlayService : Service() {

    private val crashHandler = CoroutineExceptionHandler { _, t ->
        // 任何协程未捕获异常（网络/识别/回退等）在此捕获：记日志 + 主线程 Toast，
        // 避免进程崩溃导致整个语音 UI 挂掉；用户可再次点麦克风重试。
        AppLog.e(TAG, "uncaught coroutine exception", t)
        mainHandler.post {
            Toast.makeText(this, getString(R.string.voice_crash_toast), Toast.LENGTH_LONG).show()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + crashHandler)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fcitxAppId get() = BuildConfig.FCITX_APP_ID

    private var windowManager: android.view.WindowManager? = null
    private var overlayView: View? = null
    private var partialText: TextView? = null
    private var partialScroll: MaxHeightScrollView? = null
    private var statusText: TextView? = null
    private var buttonRow: LinearLayout? = null
    private var promptView: TextView? = null
    private var pauseBtn: TextView? = null
    private var backspaceBtn: TextView? = null
    private var finishBtn: TextView? = null
    private var forceLocalToggle: TextView? = null

    private var controller: VoiceController? = null
    private var collectJob: Job? = null
    private var remoteService: IQuickSendService? = null
    private var bound = false
    @Volatile private var registered = false
    @Volatile private var destroyed = false
    private var closing = false

    private var voiceMode = VoiceMode.LOCAL
    private var currentPrefs: SharedPreferences? = null

    /** 远端后端优先级链（仅 enable && tested），[queueIndex] 指向当前正在尝试的后端。 */
    private var remoteQueue: List<RemoteBackend> = emptyList()
    private var queueIndex = -1

    /** 单后端测试模式：从设置页拉起，[testBackend] 之外的判断跳过，final 回写 tested。 */
    private var inTestMode = false
    private var testBackend: RemoteBackend? = null

    /** 聆听时自动暂停音视频：使用标准 AudioFocus 按整个服务会话持有，onDestroy 统一释放。 */
    private var audioFocusHeld = false
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { }

    private val backendJson = Json { ignoreUnknownKeys = true }

    private enum class VoiceMode { LOCAL, REMOTE, REMOTE_FALLBACK_LOCAL }

    private val inputWindowListener = object : IInputWindowStateListener.Stub() {
        override fun onInputWindowShown() {}

        override fun onInputWindowHidden() {
            if (inTestMode) return // 测试模式：不因输入窗隐藏而关闭测试浮层
            VoiceLog.i(TAG, "input window hidden, closing voice overlay")
            mainHandler.post { closeAndStop() }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            VoiceLog.i(TAG, "bound to fcitx IQuickSendService")
            val s = IQuickSendService.Stub.asInterface(service)
            remoteService = s
            runCatching {
                s.registerInputWindowStateListener(inputWindowListener)
                registered = true
            }
            evaluateAndStart()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            VoiceLog.w(TAG, "fcitx IQuickSendService disconnected")
            registered = false
            remoteService = null
            if (!inTestMode) mainHandler.post { closeAndStop() }
        }

        override fun onBindingDied(name: ComponentName) {
            VoiceLog.w(TAG, "fcitx IQuickSendService binding died")
            registered = false
            remoteService = null
            if (!inTestMode) mainHandler.post { closeAndStop() }
        }

        override fun onNullBinding(name: ComponentName) {
            VoiceLog.w(TAG, "fcitx IQuickSendService null binding")
            registered = false
            remoteService = null
            if (!inTestMode) mainHandler.post { closeAndStop() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        closing = false
        VoiceLog.i(TAG, "onCreate")
        windowManager = getSystemService(WINDOW_SERVICE) as? android.view.WindowManager
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val container = overlayView ?: return
        if (!container.isAttachedToWindow) return
        partialScroll?.maxHeightPx = maxPartialHeightPx()
        val lp = container.layoutParams as? android.view.WindowManager.LayoutParams ?: return
        lp.width = overlayWidthPx()
        lp.y = overlayBottomOffsetPx()
        runCatching { windowManager?.updateViewLayout(container, lp) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VoiceLog.i(TAG, "onStartCommand action=${intent?.action}")
        if (intent?.action != ACTION_START) {
            // 经 startForegroundService 启动时，即使立即退出也需先以 shortService 满足 5s 前台契约
            startForegroundCompat(useShortService = true)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Android 14+ foregroundServiceType=microphone 要求先具备 RECORD_AUDIO 权限；
        // 无权限时先以 shortService 满足 startForegroundService 契约再提示退出，杜绝 5s 超时崩服。
        if (!hasRecordAudio()) {
            VoiceLog.w(TAG, "onStartCommand: RECORD_AUDIO not granted")
            startForegroundCompat(useShortService = true)
            Toast.makeText(this, getString(R.string.voice_need_record_permission), Toast.LENGTH_LONG).show()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!startForegroundCompat(useShortService = false)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // 单后端测试模式：优先按 backendId 读取（避免在 Intent 中传递明文密钥），保留 JSON 兼容。
        val wantTestMode = intent.getBooleanExtra(EXTRA_TEST_MODE, false)
        if (wantTestMode) {
            val byId = intent.getStringExtra(EXTRA_TEST_BACKEND_ID)?.let { id ->
                RemoteBackendStore.list(this).find { it.id == id }
            }
            val byJson = if (byId == null) {
                intent.getStringExtra(EXTRA_TEST_BACKEND_JSON)?.let {
                    runCatching { backendJson.decodeFromString<RemoteBackend>(it) }.getOrNull()
                }
            } else null
            val resolved = byId ?: byJson
            if (resolved == null) {
                VoiceLog.w(TAG, "test mode requested but backend missing/invalid")
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (controller != null) teardownCurrentController()
            testBackend = resolved
            inTestMode = true
            VoiceLog.i(TAG, "test mode for backend id=${resolved.id}")
        } else if (inTestMode) {
            // 从测试模式切回正常模式时重建会话
            if (controller != null) teardownCurrentController()
            inTestMode = false
            testBackend = null
        }
        // 单后端测试模式不依赖 host IPC，避免主程序未运行/重启误杀测试浮层
        if (!inTestMode && !bound) {
            bound = runCatching {
                bindService(
                    Intent("$fcitxAppId.quicksend.IPC").setPackage(fcitxAppId),
                    connection,
                    Context.BIND_AUTO_CREATE
                )
            }.getOrDefault(false)
            if (!bound) {
                runCatching { unbindService(connection) }
            }
            VoiceLog.i(TAG, "bindService result=$bound (target=$fcitxAppId)")
        }
        if (!showOverlay()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        evaluateAndStart()
        return START_NOT_STICKY
    }

    private fun evaluateAndStart() {
        if (overlayView == null) return
        if (controller != null) return
        if (!hasRecordAudio()) {
            VoiceLog.w(TAG, "evaluate: RECORD_AUDIO not granted")
            showPrompt(getString(R.string.voice_need_record_permission))
            return
        }
        val prefs = getSharedPreferences(QuickSendPrefs.FILE, MODE_PRIVATE)
        currentPrefs = prefs

        // 测试模式：只跑指定后端，跳过「启用/模型就绪」判断，final 回写 tested。
        if (inTestMode) {
            val tb = testBackend
            if (tb == null) {
                stopSelf()
                return
            }
            VoiceLog.i(TAG, "evaluate: test mode, backend=${tb.name}(${tb.id})")
            remoteQueue = listOf(tb)
            queueIndex = 0
            voiceMode = VoiceMode.REMOTE
            promptView?.visibility = View.GONE
            buttonRow?.visibility = View.VISIBLE
            runOnUiThread { updateUi(VoiceUiState.Initializing) }
            createAndStartController(onFinal = { text -> onTestFinal(text) }) { tb.recognizer() }
            return
        }

        // 正常模式：构建优先级链（enable && tested），在 IO 线程检查模型与 .so 引擎就绪态
        remoteQueue = RemoteBackendStore.activeBackends(this)
        if (remoteQueue.isNotEmpty()) {
            VoiceLog.i(TAG, "evaluate: ok, remote chain size=${remoteQueue.size}")
            startVoice(prefs)
            return
        }
        val modelNames = SherpaModelNames.fromPrefs(prefs)
        scope.launch {
            val (modelReady, libReady) = withContext(Dispatchers.IO) {
                VoiceModelManager.isReady(applicationContext, modelNames) to
                    NativeLibManager.isReady(applicationContext)
            }
            if (destroyed || overlayView == null || controller != null) return@launch
            when {
                !modelReady -> {
                    VoiceLog.w(TAG, "evaluate: no active remote and model not ready")
                    showPrompt(getString(R.string.voice_model_not_ready))
                }
                !libReady -> {
                    VoiceLog.w(TAG, "evaluate: no active remote and native lib not ready")
                    showPrompt(getString(R.string.voice_native_not_ready))
                }
                else -> {
                    VoiceLog.i(TAG, "evaluate: ok, local ready")
                    startVoice(prefs)
                }
            }
        }
    }

    private fun startVoice(prefs: android.content.SharedPreferences) {
        promptView?.visibility = View.GONE
        buttonRow?.visibility = View.VISIBLE
        if (remoteQueue.isNotEmpty()) {
            // 有启用的远端 → 从队首进入 REMOTE；会话内强制本地/回退由切换函数处理。
            voiceMode = VoiceMode.REMOTE
            queueIndex = 0
            updateForceLocalToggle()
            launchRemoteBackend(remoteQueue[0])
        } else {
            // 无远端 → 直接本地
            voiceMode = VoiceMode.LOCAL
            updateForceLocalToggle()
            VoiceLog.i(TAG, "no active remote, using local Sherpa")
            createAndStartController { makeLocalRecognizer(prefs) }
        }
    }

    /** 按 [remoteQueue] 的第 [queueIndex] 个后端创建并启动识别器。 */
    private fun launchRemoteBackend(backend: RemoteBackend) {
        VoiceLog.i(TAG, "using remote backend #${queueIndex + 1}/${remoteQueue.size}: ${backend.name}(${backend.id})")
        createAndStartController { backend.recognizer() }
    }

    /**
     * 尝试链中下一个后端（当前后端失败、但链未耗尽时）。teardown 后立即显示「初始化中」，
     * 避免状态冻结（与切本地对称的真空期处理，见 tech-debt #2）。
     */
    private fun switchToNextRemote() {
        val next = queueIndex + 1
        if (next >= remoteQueue.size) return
        VoiceLog.i(TAG, "switch to next remote #$next")
        queueIndex = next
        teardownCurrentController()
        runOnUiThread { updateUi(VoiceUiState.Initializing) }
        launchRemoteBackend(remoteQueue[next])
    }

    /**
     * 切换到本地模型。[displayMode] 决定前缀显示：手动切换为 [VoiceMode.LOCAL]（[L]），
     * 远端失败自动回退为 [VoiceMode.REMOTE_FALLBACK_LOCAL]（[NL]，红色 N 提示）。
     * 显式预加载模型：失败时 Toast 提示并关闭，避免裸异常。
     */
    private fun switchToLocalMode(displayMode: VoiceMode, reason: String) {
        val prefs = currentPrefs ?: return
        val modelNames = SherpaModelNames.fromPrefs(prefs)
        scope.launch {
            val (modelReady, libReady) = withContext(Dispatchers.IO) {
                VoiceModelManager.isReady(applicationContext, modelNames) to
                    NativeLibManager.isReady(applicationContext)
            }
            if (destroyed || overlayView == null) return@launch
            if (!modelReady || !libReady) {
                AppLog.e(TAG, "cannot switch to local, modelReady=$modelReady libReady=$libReady ($reason)")
                Toast.makeText(
                    this@VoiceOverlayService,
                    getString(if (!libReady) R.string.voice_native_not_ready else R.string.voice_fallback_failed),
                    Toast.LENGTH_LONG
                ).show()
                closeAndStop()
                return@launch
            }
            VoiceLog.i(TAG, "switch to local: $reason (mode=$displayMode)")
            voiceMode = displayMode
            updateForceLocalToggle()
            teardownCurrentController()
            updateUi(VoiceUiState.Initializing)
            // 直接复用 createAndStartController，避免独立未管理协程在切回/销毁时泄漏 Lease
            createAndStartController { makeLocalRecognizer(prefs) }
        }
    }

    /** 切回网络模式（用户点击强制本地开关关闭时）：从链首重入。 */
    private fun switchToRemoteMode() {
        if (remoteQueue.isEmpty()) {
            VoiceLog.w(TAG, "switch to remote: no active backend")
            showPrompt(getString(R.string.voice_no_active_remote))
            return
        }
        VoiceLog.i(TAG, "switch to remote (user toggled back), from head")
        voiceMode = VoiceMode.REMOTE
        queueIndex = 0
        updateForceLocalToggle()
        teardownCurrentController()
        // 与切本地对称：teardown 后到新 controller 接管前先显示「[N]初始化中」，
        // 避免冻结在切换前的本地状态文案；WebSocket 握手期间亦同。
        runOnUiThread { updateUi(VoiceUiState.Initializing) }
        launchRemoteBackend(remoteQueue[0])
    }

    /** 悬浮窗顶部的「强制本地」开关：仅在远端（网络）模式可用时显示，仅当前会话生效。 */
    private fun onForceLocalClicked() {
        if (voiceMode == VoiceMode.REMOTE) {
            switchToLocalMode(VoiceMode.LOCAL, "user toggle")
        } else {
            switchToRemoteMode()
        }
    }

    private fun teardownCurrentController() {
        collectJob?.cancel()
        collectJob = null
        controller?.destroy()
        controller = null
    }

    /** 强制本地开关的显隐与状态：无可用远端 / 测试模式时隐藏；当前为本地（手动/回退）时高亮。 */
    private fun updateForceLocalToggle() {
        val btn = forceLocalToggle ?: return
        val remoteAvailable = !inTestMode && remoteQueue.isNotEmpty()
        btn.visibility = if (remoteAvailable) View.VISIBLE else View.GONE
        val active = voiceMode != VoiceMode.REMOTE
        val color = if (active) resolveColor(R.color.qs_accent) else resolveColor(R.color.qs_text_secondary)
        val d = ContextCompat.getDrawable(this, R.drawable.ic_local_mode)?.mutate()
        d?.setTint(color)
        btn.setCompoundDrawablesRelativeWithIntrinsicBounds(d, null, null, null)
    }

    private suspend fun makeLocalRecognizer(prefs: SharedPreferences): SpeechRecognizer {
        // 先确保 .so 已加载（APK 不再打包 native 库，需运行时按需下载）。失败抛出，
        // 由调用方（startVoice / switchToLocalMode）捕获并提示 / 关闭浮层。
        when (val r = NativeLibManager.loadIfReady(this)) {
            LoadResult.Loaded -> Unit
            LoadResult.NotDownloaded ->
                throw IllegalStateException(getString(R.string.voice_native_not_ready))
            is LoadResult.NeedsRestart ->
                throw IllegalStateException(getString(R.string.voice_native_needs_restart))
            is LoadResult.Failed ->
                throw IllegalStateException(r.message)
        }
        val dir = File(getExternalFilesDir(null) ?: filesDir, VoiceModelManager.MODEL_DIR_NAME)
        val recConfig = RecognitionConfig(
            decodingMethod = prefs.getString(QuickSendPrefs.VOICE_DECODING_METHOD, RecognitionConfig.DEFAULT_DECODING_METHOD) ?: RecognitionConfig.DEFAULT_DECODING_METHOD,
            maxActivePaths = readIntPref(prefs, QuickSendPrefs.VOICE_MAX_ACTIVE_PATHS, RecognitionConfig.DEFAULT_MAX_ACTIVE_PATHS),
            blankPenalty = readFloatPref(prefs, QuickSendPrefs.VOICE_BLANK_PENALTY, RecognitionConfig.DEFAULT_BLANK_PENALTY),
            endpointSilence = readFloatPref(prefs, QuickSendPrefs.VOICE_ENDPOINT_SILENCE, RecognitionConfig.DEFAULT_ENDPOINT_SILENCE),
            endpointMaxUtterance = readFloatPref(prefs, QuickSendPrefs.VOICE_ENDPOINT_MAX_UTTER, RecognitionConfig.DEFAULT_ENDPOINT_MAX_UTTERANCE),
            numThreads = readIntPref(prefs, QuickSendPrefs.VOICE_NUM_THREADS, RecognitionConfig.DEFAULT_NUM_THREADS),
            provider = prefs.getString(QuickSendPrefs.VOICE_PROVIDER, RecognitionConfig.DEFAULT_PROVIDER) ?: RecognitionConfig.DEFAULT_PROVIDER
        )
        val names = SherpaModelNames.fromPrefs(prefs)
        val lease = SherpaModelHolder.acquire(dir, names, recConfig)
        return SherpaRecognizer(lease)
    }

    // 设置页识别参数经编辑框以「字符串」写入 SharedPreferences，但此处需要强类型值。
    // 直接 getInt/getFloat 在值实际为 String 时会抛 ClassCastException（远端失败回退本地时崩溃），
    // 这里按存储类型兼容读取，解析失败回退默认值。
    private fun readIntPref(prefs: SharedPreferences, key: String, default: Int): Int =
        when (val v = prefs.all[key]) {
            null -> default
            is Int -> v
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    private fun readFloatPref(prefs: SharedPreferences, key: String, default: Float): Float =
        when (val v = prefs.all[key]) {
            null -> default
            is Number -> v.toFloat()
            is String -> v.toFloatOrNull() ?: default
            else -> default
        }

    private fun createAndStartController(
        onFinal: ((String) -> Unit)? = null,
        factory: suspend () -> SpeechRecognizer
    ) {
        val ctrl = VoiceController(
            recognizerFactory = factory,
            remote = { remoteService },
            onSessionEnd = { mainHandler.post { stopSelf() } },
            onFinalResult = onFinal
        )
        controller = ctrl
        collectJob?.cancel()
        collectJob = scope.launch {
            ctrl.state.collect { state ->
                runOnUiThread { updateUi(state) }
                handleMediaAutoPause(state)
            }
        }
        ctrl.start()
    }

    private fun updateUi(state: VoiceUiState) {
        val pt = partialText ?: return
        val st = statusText ?: return
        when (state) {
            VoiceUiState.Idle -> { /* 会话结束，服务将 stopSelf */ }
            VoiceUiState.Initializing -> {
                pt.text = ""
                st.text = buildStatusText(getString(R.string.voice_initializing))
                pauseBtn?.text = getString(R.string.voice_pause)
                backspaceBtn?.visibility = View.VISIBLE
                finishBtn?.visibility = View.VISIBLE
            }
            VoiceUiState.Listening -> {
                st.text = buildStatusText(getString(R.string.voice_listening))
                pauseBtn?.text = getString(R.string.voice_pause)
                backspaceBtn?.visibility = View.VISIBLE
                finishBtn?.visibility = View.VISIBLE
            }
            is VoiceUiState.Partial -> {
                pt.text = state.text
                scrollPartialToBottom()
                st.text = buildStatusText(getString(R.string.voice_listening))
                pauseBtn?.text = getString(R.string.voice_pause)
                backspaceBtn?.visibility = View.VISIBLE
                finishBtn?.visibility = View.VISIBLE
            }
            is VoiceUiState.Paused -> {
                pt.text = state.text
                scrollPartialToBottom()
                st.text = buildStatusText(getString(R.string.voice_paused))
                pauseBtn?.text = getString(R.string.voice_resume)
                backspaceBtn?.visibility = View.VISIBLE
                finishBtn?.visibility = View.VISIBLE
            }
            VoiceUiState.Finishing -> {
                st.text = buildStatusText(getString(R.string.voice_committing))
                pauseBtn?.visibility = View.GONE
                backspaceBtn?.visibility = View.GONE
                finishBtn?.visibility = View.GONE
            }
            is VoiceUiState.Error -> {
                // 链式策略——
                //   链未耗尽：当前后端失败即试下一个（不论错误类型）；
                //   链已耗尽：鉴权/满载不静默回退本地（明确提示），用户可点「强制本地」；其它（网络不通等）自动回退本地（[NL]）；
                //   测试模式：提示失败并关闭；
                //   已在本地模式的错误直接展示文案。
                when {
                    inTestMode -> {
                        st.text = state.message
                        Toast.makeText(
                            this,
                            getString(R.string.voice_test_failed_msg, state.message),
                            Toast.LENGTH_LONG
                        ).show()
                        mainHandler.post { closeAndStop() }
                    }
                    voiceMode == VoiceMode.REMOTE && queueIndex < remoteQueue.lastIndex -> {
                        switchToNextRemote()
                        return
                    }
                    voiceMode == VoiceMode.REMOTE && state.kind == ErrorKind.RemoteAuth -> {
                        // 优先用服务端原始消息（如腾讯「资源包耗尽，请开通后付费…」），更可操作
                        val msg = state.message.ifBlank { getString(R.string.voice_remote_auth_error) }
                        st.text = buildStatusText(msg)
                        pauseBtn?.visibility = View.GONE
                        backspaceBtn?.visibility = View.GONE
                        finishBtn?.visibility = View.GONE
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                    voiceMode == VoiceMode.REMOTE && state.kind == ErrorKind.RemoteOverload -> {
                        val msg = state.message.ifBlank { getString(R.string.voice_remote_overload_error) }
                        st.text = buildStatusText(msg)
                        pauseBtn?.visibility = View.GONE
                        backspaceBtn?.visibility = View.GONE
                        finishBtn?.visibility = View.GONE
                    }
                    voiceMode == VoiceMode.REMOTE -> {
                        switchToLocalMode(VoiceMode.REMOTE_FALLBACK_LOCAL, "all remotes failed (${state.kind})")
                        return
                    }
                    else -> {
                        st.text = state.message
                        pauseBtn?.visibility = View.GONE
                        backspaceBtn?.visibility = View.GONE
                        finishBtn?.visibility = View.GONE
                    }
                }
            }
            VoiceUiState.NotReady -> showPrompt(getString(R.string.voice_model_not_ready))
        }
    }

    private fun handleMediaAutoPause(state: VoiceUiState) {
        val prefs = currentPrefs ?: return
        if (!prefs.getBoolean(QuickSendPrefs.VOICE_AUTO_PAUSE_MEDIA, false)) return
        // 使用标准 AudioFocus 按整个语音会话持有并在 onDestroy() 统一释放，
        // 避免全局 dispatchMediaKeyEvent 误唤醒无关音乐 App 及远端切换期间媒体闪烁。
        if (state is VoiceUiState.Listening || state is VoiceUiState.Partial) {
            requestVoiceAudioFocus()
        }
    }

    private fun requestVoiceAudioFocus() {
        if (audioFocusHeld) return
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        audioFocusHeld = granted
        VoiceLog.i(TAG, "requestVoiceAudioFocus granted=$granted")
    }

    private fun abandonVoiceAudioFocus() {
        if (!audioFocusHeld) return
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(audioFocusChangeListener) }
        }
        audioFocusHeld = false
    }

    private fun buildStatusText(text: String): CharSequence {
        // 仅给模式前缀 [L]/[N]/[NL] 上色；状态正文（"正在聆听"等）保持 TextView 默认
        // qs_text_secondary 不被染色。前缀用 qs_accent（蓝，随日夜切换、不过亮、与整体协调）；
        // 回退模式下 N 用 qs_danger（红，提示远端失败）、L 用 qs_accent。
        val accent = ContextCompat.getColor(this, R.color.qs_accent)
        val danger = ContextCompat.getColor(this, R.color.qs_danger)
        return when (voiceMode) {
            VoiceMode.LOCAL -> prefixed("[L] ", text, accent)
            VoiceMode.REMOTE -> prefixed("[N] ", text, accent)
            VoiceMode.REMOTE_FALLBACK_LOCAL -> SpannableStringBuilder().apply {
                append("[")
                append("N")
                setSpan(ForegroundColorSpan(danger), 1, 2, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("L")
                setSpan(ForegroundColorSpan(accent), 2, 3, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("] ")
                append(text)
            }
        }
    }

    private fun prefixed(prefix: String, text: String, color: Int): SpannableStringBuilder =
        SpannableStringBuilder().apply {
            append(prefix)
            setSpan(ForegroundColorSpan(color), 0, prefix.length, SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(text)
        }

    private fun showOverlay(): Boolean {
        if (overlayView != null) return true
        if (!android.provider.Settings.canDrawOverlays(this)) {
            VoiceLog.w(TAG, "showOverlay: SYSTEM_ALERT_WINDOW not granted")
            Toast.makeText(this, getString(R.string.voice_need_overlay_permission), Toast.LENGTH_LONG).show()
            return false
        }
        val wm = windowManager ?: return false

        val title = TextView(this).apply {
            text = getString(R.string.voice_overlay_title)
            setTextColor(resolveColor(R.color.qs_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(resolveColor(R.color.qs_overlay_close))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12), dp(6), dp(10), dp(6))
            setOnClickListener { closeAndStop() }
        }
        // 强制本地开关：仅当远端（网络）模式可用时显示，仅当前会话生效（关闭语音后随服务重置）。
        val forceToggle = TextView(this).apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_local_mode, 0, 0, 0)
            contentDescription = getString(R.string.voice_force_local_desc)
            setPadding(dp(10), dp(8), dp(6), dp(8))
            visibility = View.GONE
            setOnClickListener { onForceLocalClicked() }
        }
        forceLocalToggle = forceToggle
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(2), dp(6))
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT).apply { weight = 1f })
            addView(forceToggle)
            addView(closeBtn)
        }

        val pt = TextView(this).apply {
            text = ""
            setTextColor(resolveColor(R.color.qs_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setMinHeight(dp(40))
            setPadding(dp(14), dp(10), dp(14), dp(4))
        }
        // 实时文本区封顶 + 可滚动：超长识别文本（如多句累积）不会把浮层顶出屏幕，
        // 超过最大高度后内部滚动，且新文本追加时自动滚到底部（见 scrollPartialToBottom）。
        val partialScrollV = MaxHeightScrollView(this).apply {
            maxHeightPx = maxPartialHeightPx()
            addView(pt)
        }
        partialScroll = partialScrollV
        val st = TextView(this).apply {
            text = getString(R.string.voice_listening)
            setTextColor(resolveColor(R.color.qs_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(0), dp(14), dp(8))
        }
        partialText = pt
        statusText = st

        val prompt = TextView(this).apply {
            visibility = View.GONE
            setTextColor(resolveColor(R.color.qs_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        promptView = prompt

        val stopBtn = makeButton(getString(R.string.voice_pause), secondary = true) {
            if (controller?.state?.value is VoiceUiState.Paused) {
                controller?.start()
            } else {
                controller?.pause()
            }
        }
        val delBtn = makeButton(getString(R.string.voice_backspace), secondary = true) {
            controller?.backspace()
        }
        val finishBtnView = makeButton(getString(R.string.voice_finish), secondary = false) {
            controller?.finish()
        }
        pauseBtn = stopBtn
        backspaceBtn = delBtn
        finishBtn = finishBtnView
        val gap = dp(6)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(10), dp(4), dp(10), dp(10))
            addView(stopBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
            addView(delBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = gap })
            addView(finishBtnView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        buttonRow = row

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(resolveColor(R.color.qs_surface))
                cornerRadius = dp(12).toFloat()
                setStroke(1, resolveColor(R.color.qs_divider))
            }
            elevation = dp(6).toFloat()
            addView(header)
            addView(
                View(this@VoiceOverlayService).apply { setBackgroundColor(resolveColor(R.color.qs_overlay_divider)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            )
            addView(prompt)
            addView(partialScrollV)
            addView(st)
            addView(row)
        }

        val lp = android.view.WindowManager.LayoutParams(
            overlayWidthPx(),
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = overlayBottomOffsetPx()
        }
        val added = runCatching { wm.addView(container, lp) }
            .onFailure { VoiceLog.e(TAG, "showOverlay addView failed: ${it.message}", it) }
            .isSuccess
        if (!added) {
            return false
        }
        overlayView = container
        return true
    }

    private fun makeButton(text: String, secondary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            val p = dp(10)
            setPadding(p, dp(10), p, dp(10))
            if (secondary) {
                setTextColor(resolveColor(R.color.qs_text_primary))
                background = GradientDrawable().apply {
                    setColor(resolveColor(R.color.qs_overlay_divider))
                    cornerRadius = dp(8).toFloat()
                }
            } else {
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(resolveColor(R.color.qs_accent_overlay_bg))
                    cornerRadius = dp(8).toFloat()
                }
            }
            setOnClickListener { onClick() }
        }

    private fun showPrompt(message: String) {
        promptView?.apply {
            text = message
            visibility = View.VISIBLE
        }
        buttonRow?.visibility = View.GONE
        buttonRow?.removeAllViews()
        buttonRow?.addView(
            makeButton(getString(R.string.voice_open_settings), secondary = false) { openSettings() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        buttonRow?.visibility = View.VISIBLE
        partialText?.text = ""
        statusText?.text = ""
    }

    /** 测试模式收到最终结果：判定是否含「测试」→ 回写 tested → 提示 → 关闭。 */
    private fun onTestFinal(text: String) {
        val pass = text.contains("测试")
        val tb = testBackend
        if (tb != null) RemoteBackendStore.setTested(this, tb.id, pass)
        val msg = if (pass) getString(R.string.voice_test_passed)
        else getString(R.string.voice_test_failed_msg, text.ifBlank { getString(R.string.voice_test_no_result) })
        VoiceLog.i(TAG, "test final len=${text.length} → pass=$pass")
        mainHandler.post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            closeAndStop()
        }
    }

    private fun closeAndStop() {
        if (closing) return
        closing = true
        val ctrl = controller
        if (ctrl == null) {
            stopSelf()
            return
        }
        // 等待 controller.close() 完成 setComposingText("") 清理后由 onSessionEnd 触发 stopSelf()；
        // 配 500ms 兜底防异常卡住不关闭。
        runCatching { ctrl.close() }
        mainHandler.postDelayed({ if (!destroyed) stopSelf() }, 500L)
    }

    private fun openSettings() {
        runCatching {
            startActivity(
                Intent(this, VoiceSettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        stopSelf()
    }

    private fun hasRecordAudio(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun removeOverlay() {
        overlayView?.let { runCatching { windowManager?.removeView(it) } }
        overlayView = null
        partialText = null
        partialScroll = null
        statusText = null
        buttonRow = null
        promptView = null
        pauseBtn = null
        backspaceBtn = null
        finishBtn = null
        forceLocalToggle = null
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        VoiceLog.i(TAG, "onDestroy")
        abandonVoiceAudioFocus()
        val remoteToUnreg = if (registered) remoteService else null
        registered = false
        if (remoteToUnreg != null) {
            Thread({
                runCatching { remoteToUnreg.unregisterInputWindowStateListener(inputWindowListener) }
            }, "voice-overlay-unreg").apply { isDaemon = true; start() }
        }
        collectJob?.cancel()
        collectJob = null
        controller?.destroy()
        controller = null
        removeOverlay()
        // 异步按引用计数释放本地模型内存，避免在主线程阻塞等锁或与活跃 native 线程撞车产生 UAF。
        runCatching { SherpaModelHolder.releaseAsync() }
        runCatching { if (bound) { unbindService(connection); bound = false } }
        remoteService = null
        scope.cancel()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun startForegroundCompat(useShortService: Boolean = false): Boolean {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.voice_channel_name), NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_voice_mic)
            .setContentTitle(getString(R.string.voice_notif_title))
            .setContentText(getString(R.string.voice_notif_text))
            .setOngoing(true)
            .build()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val type = if (useShortService) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID, notif, type)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (e: SecurityException) {
            VoiceLog.e(TAG, "startForeground denied (short=$useShortService): ${e.message}", e)
            false
        } catch (e: IllegalStateException) {
            VoiceLog.e(TAG, "startForeground not allowed (short=$useShortService): ${e.message}", e)
            false
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun resolveColor(id: Int): Int = ContextCompat.getColor(this, id)

    private fun safeScreenSize(): Pair<Int, Int> {
        val wm = windowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return (b.width() - insets.left - insets.right).coerceAtLeast(dp(200)) to
                (b.height() - insets.top - insets.bottom).coerceAtLeast(dp(200))
        }
        val d = resources.displayMetrics
        return d.widthPixels to d.heightPixels
    }

    private fun overlayWidthPx(): Int {
        val (safeW, _) = safeScreenSize()
        return minOf(dp(320), (safeW - dp(24)).coerceAtLeast(dp(200)))
    }

    private fun overlayBottomOffsetPx(): Int {
        val (_, safeH) = safeScreenSize()
        return if (safeH < dp(500)) dp(16) else dp(48)
    }

    /** 实时文本区最大高度：按当前安全区高度动态封顶，横屏下不把标题栏顶出屏幕。 */
    private fun maxPartialHeightPx(): Int {
        val (_, safeH) = safeScreenSize()
        val cap = (safeH * 0.30f).toInt()
        return cap.coerceIn(dp(72), dp(280))
    }

    /** 文本持续追加时让实时文本区滚到底部，展示最新识别内容。 */
    private fun scrollPartialToBottom() {
        partialScroll?.post { partialScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun runOnUiThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    /**
     * 限制最大高度的 [ScrollView]：`onMeasure` 把高度封到 [maxHeightPx]（AT_MOST）。
     * 子 View 不足时按内容收缩、超过时封顶并启用内部滚动。普通 ScrollView 配 wrap_content
     * 会随子 View 无限增高不滚动，故需此子类主动封顶。
     */
    private class MaxHeightScrollView(context: Context) : ScrollView(context) {
        var maxHeightPx: Int = Int.MAX_VALUE
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST))
        }
    }

    companion object {
        const val ACTION_START = "org.fcitx.fcitx5.android.plugin.quicksend.voice.START"
        /** 单后端测试模式开关（intent extra，boolean）。 */
        const val EXTRA_TEST_MODE = "test_mode"
        /** 待测后端 ID（推荐，避免在 Intent extras 中传明文密钥）。 */
        const val EXTRA_TEST_BACKEND_ID = "test_backend_id"
        /** 待测后端 JSON（兼容旧调用）。 */
        const val EXTRA_TEST_BACKEND_JSON = "test_backend_json"
        private const val CHANNEL_ID = "voice_input"
        private const val NOTIF_ID = 0x7e01
        private const val TAG = "VoiceOverlay"
    }
}
