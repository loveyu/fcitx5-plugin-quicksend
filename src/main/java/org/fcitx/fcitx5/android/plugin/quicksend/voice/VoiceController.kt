/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.common.ipc.IQuickSendService

sealed interface VoiceUiState {
    object Idle : VoiceUiState
    object Initializing : VoiceUiState
    object Listening : VoiceUiState
    data class Partial(val text: String) : VoiceUiState
    data class Paused(val text: String) : VoiceUiState
    object Finishing : VoiceUiState
    data class Error(val message: String, val kind: ErrorKind = ErrorKind.Generic) : VoiceUiState
    object NotReady : VoiceUiState
}

class VoiceController(
    private val recognizerFactory: suspend () -> SpeechRecognizer,
    private val remote: () -> IQuickSendService?,
    private val refiner: TextRefiner = NoOpRefiner,
    private val onSessionEnd: () -> Unit = {},
    /**
     * 若非空，则收到 Final 时不经 IPC 提交到 host 输入框，改为把最终文本回调给上层
     * （用于设置页「单后端测试」：不依赖 host 输入框，由浮层服务判定是否含「测试」并回写 tested）。
     */
    private val onFinalResult: ((String) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var pendingPause = false
    @Volatile private var startJob: Job? = null
    @Volatile private var collectJob: Job? = null
    private val backspaceMutex = Mutex()
    private var committedVoiceCharCount = 0
    private var partialBackspaceOffset = 0
    private var rawPartialText = ""

    fun start() {
        val current = _state.value
        if (current is VoiceUiState.Initializing ||
            current is VoiceUiState.Listening ||
            current is VoiceUiState.Partial
        ) return
        if (current is VoiceUiState.Paused) {
            VoiceLog.i(TAG, "resume from paused")
            pendingPause = false
            val rec = recognizer
            rec?.resumeRecording()
            _state.value = if (rec != null) VoiceUiState.Listening else VoiceUiState.Initializing
            return
        }
        VoiceLog.i(TAG, "start: creating recognizer")
        _state.value = VoiceUiState.Initializing
        pendingPause = false
        committedVoiceCharCount = 0
        partialBackspaceOffset = 0
        rawPartialText = ""
        startJob?.cancel()
        startJob = scope.launch(Dispatchers.IO) {
            // 注意：recognizerFactory()/start() 都是 suspend；不能用 runCatching 包裹——
            // 它会吞掉 CancellationException，导致 destroy() 取消作用域时误报
            // "recognizer creation failed" / "recognizer start failed"。这里显式重抛取消。
            val rec = try {
                recognizerFactory()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                VoiceLog.e(TAG, "recognizer creation failed", t)
                _state.value = VoiceUiState.Error(t.message ?: "创建识别器失败", t.errorKind())
                return@launch
            }
            VoiceLog.i(TAG, "recognizer created")
            recognizer = rec
            if (pendingPause) rec.pauseRecording()
            collectJob?.cancel()
            collectJob = scope.launch {
                rec.events.collect { handle(it) }
            }
            try {
                rec.start()
            } catch (cancellation: CancellationException) {
                collectJob?.cancel()
                rec.releaseNow()
                if (recognizer === rec) recognizer = null
                throw cancellation
            } catch (t: Throwable) {
                VoiceLog.e(TAG, "recognizer start failed", t)
                collectJob?.cancel()
                rec.releaseNow()
                if (recognizer === rec) recognizer = null
                // start() 因 WS 升级失败抛 RemoteAsrException 时，透传其分类（auth/overload）。
                _state.value = VoiceUiState.Error(t.message ?: "启动识别失败", t.errorKind())
                return@launch
            }
            VoiceLog.i(TAG, "recognizer started")
            if (pendingPause || _state.value is VoiceUiState.Paused) {
                rec.pauseRecording()
            } else if (_state.value is VoiceUiState.Initializing) {
                _state.value = VoiceUiState.Listening
            }
        }
    }

    fun pause() {
        val current = _state.value
        if (current !is VoiceUiState.Initializing &&
            current !is VoiceUiState.Listening &&
            current !is VoiceUiState.Partial
        ) return
        VoiceLog.i(TAG, "pause requested")
        pendingPause = true
        recognizer?.pauseRecording()
        val text = (current as? VoiceUiState.Partial)?.text.orEmpty()
        _state.value = VoiceUiState.Paused(text)
    }

    fun backspace() {
        val current = _state.value
        if (current is VoiceUiState.Partial || current is VoiceUiState.Paused) {
            if (rawPartialText.isEmpty()) return
            partialBackspaceOffset++
            val adjusted = rawPartialText.dropLast(
                minOf(partialBackspaceOffset, rawPartialText.length)
            )
            VoiceLog.d(TAG, "backspace during stream: offset=$partialBackspaceOffset len=${adjusted.length}")
            scope.launch {
                backspaceMutex.withLock {
                    withContext(Dispatchers.IO) {
                        val r = remote()
                        if (r != null) runCatching {
                            r.setComposingText(adjusted)
                        }.onFailure { VoiceLog.w(TAG, "backspace composing update failed", it) }
                    }
                    val now = _state.value
                    when (now) {
                        is VoiceUiState.Paused -> _state.value = VoiceUiState.Paused(adjusted)
                        is VoiceUiState.Partial -> _state.value = VoiceUiState.Partial(adjusted)
                        else -> Unit
                    }
                }
            }
            return
        }
        if (committedVoiceCharCount <= 0) return
        committedVoiceCharCount--
        VoiceLog.d(TAG, "backspace ($committedVoiceCharCount remaining)")
        scope.launch {
            backspaceMutex.withLock {
                val ok = withContext(Dispatchers.IO) {
                    val r = remote() ?: return@withContext false
                    runCatching { r.sendKeyDownUpKey(android.view.KeyEvent.KEYCODE_DEL, 0) }
                        .onFailure { VoiceLog.w(TAG, "backspace failed", it) }
                        .getOrDefault(false)
                }
                if (!ok) committedVoiceCharCount++
            }
        }
    }

    private suspend fun handle(event: RecognitionEvent) {
        when (event) {
            is RecognitionEvent.Partial -> {
                rawPartialText = event.text
                val adjusted = if (partialBackspaceOffset > 0) {
                    rawPartialText.dropLast(minOf(partialBackspaceOffset, rawPartialText.length))
                } else {
                    rawPartialText
                }
                _state.value = VoiceUiState.Partial(adjusted)
                withContext(Dispatchers.IO) {
                    val r = remote()
                    if (r == null) {
                        VoiceLog.w(TAG, "partial ignored (no remote), len=${adjusted.length}")
                    } else {
                        val res = runCatching { r.setComposingText(adjusted) }
                        VoiceLog.d(
                            TAG,
                            "partial len=${event.text.length} → setComposingText len=${adjusted.length} " +
                                if (res.isSuccess) "ok" else "fail: ${res.exceptionOrNull()}"
                        )
                    }
                }
            }
            is RecognitionEvent.Final -> {
                val adjustedFinal = if (partialBackspaceOffset > 0) {
                    event.text.dropLast(minOf(partialBackspaceOffset, event.text.length))
                } else {
                    event.text
                }
                val refined = withContext(Dispatchers.Default) {
                    runCatching { refiner.refine(adjustedFinal) }.getOrDefault(adjustedFinal)
                }
                _state.value = VoiceUiState.Finishing
                val sink = onFinalResult
                if (sink != null) {
                    // 测试模式：不经 IPC 提交，把最终文本回调给上层判定
                    VoiceLog.i(TAG, "final len=${event.text.length} → onFinalResult len=${refined.length} (test mode)")
                    sink(refined)
                } else withContext(Dispatchers.IO) {
                    val r = remote()
                    if (r == null) {
                        VoiceLog.w(TAG, "final ignored (no remote), len=${refined.length}")
                    } else {
                        val res = runCatching { r.commitText(refined, -1) }
                        VoiceLog.i(
                            TAG,
                            "final len=${event.text.length} → commit len=${refined.length} " +
                                if (res.isSuccess) "ok" else "fail: ${res.exceptionOrNull()}"
                        )
                        if (res.isSuccess) committedVoiceCharCount += refined.length
                    }
                }
                endSession()
            }
            is RecognitionEvent.Error -> {
                VoiceLog.e(TAG, "recognizer error: ${event.throwable.message}", event.throwable)
                _state.value = VoiceUiState.Error(event.throwable.message ?: "识别错误", event.kind)
            }
        }
    }

    fun finish() {
        VoiceLog.i(TAG, "finish requested")
        val current = _state.value
        val rec = recognizer
        if (rec == null || current is VoiceUiState.Initializing || current is VoiceUiState.Error) {
            // 初始化中或错误态点完成：直接取消启动并回收识别器，避免永久卡在 Finishing
            startJob?.cancel()
            startJob = null
            rec?.releaseNow()
            recognizer = null
            endSession()
            return
        }
        _state.value = VoiceUiState.Finishing
        scope.launch {
            // stop() 是 suspend；正常运行时，final 结果会通过 events 回调经 handle(Final)
            // 触发 endSession()。这里只在 stop() 抛出「真实异常」时兜底结束会话；
            // 若是作用域被取消（destroy()），直接重抛，避免误报 "stop failed" 与二次 endSession。
            try {
                rec.stop()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                VoiceLog.w(TAG, "stop failed, ending session", t)
                endSession()
            }
        }
    }

    fun close() {
        VoiceLog.i(TAG, "close requested")
        startJob?.cancel()
        startJob = null
        scope.launch {
            try {
                recognizer?.cancel()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (t: Throwable) {
                VoiceLog.w(TAG, "cancel recognizer failed", t)
            }
            withContext(Dispatchers.IO) {
                val r = remote()
                if (r != null) runCatching { r.setComposingText("") }
                    .onFailure { VoiceLog.w(TAG, "clear composing failed", it) }
            }
            endSession()
        }
    }

    fun cancel() = close()

    private fun endSession() {
        VoiceLog.i(TAG, "session end")
        _state.value = VoiceUiState.Idle
        onSessionEnd()
    }

    fun destroy() {
        VoiceLog.i(TAG, "destroy")
        startJob?.cancel()
        startJob = null
        collectJob?.cancel()
        recognizer?.releaseNow()
        runCatching { scope.cancel() }
    }

    private companion object {
        const val TAG = "VoiceCtrl"
    }
}
