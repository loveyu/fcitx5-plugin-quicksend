/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RecognitionConfig
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceLog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局单例：进程内保持 Sherpa [OnlineRecognizer] 加载状态，并通过引用计数防止 native UAF。
 *
 * 只有当指向同一原生实例的活跃 [SherpaRecognizer] 会话计数降为 0 时，才在后台线程释放 C++ 句柄；
 * 避免 [VoiceOverlayService.onDestroy] 在主线程阻塞等锁（ANR）或在 `sherpa-native` 线程尚未退出时
 * 释放 `OnlineRecognizer` 造成 SIGSEGV。
 */
object SherpaModelHolder {

    private class ManagedRecognizer(val instance: OnlineRecognizer) {
        var activeSessions = 0
        var retired = false
    }

    class Lease internal constructor(
        val recognizer: OnlineRecognizer,
        private val onRelease: () -> Unit
    ) {
        private val closed = AtomicBoolean(false)
        fun release() {
            if (closed.compareAndSet(false, true)) {
                onRelease()
            }
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private var current: ManagedRecognizer? = null
    private var loadedModelDir: File? = null
    private var loadedNames: SherpaModelNames? = null
    private var loadedConfigSig: String? = null

    /** 获取或加载模型并借出一次会话租约；调用方必须在 native 线程彻底结束访问后调用 [Lease.release]。 */
    suspend fun acquire(
        modelDir: File,
        names: SherpaModelNames = SherpaModelNames(),
        config: RecognitionConfig = RecognitionConfig()
    ): Lease = withContext(Dispatchers.IO) {
        val sig = config.toSignature()
        val managed: ManagedRecognizer
        var toDispose: OnlineRecognizer? = null
        synchronized(lock) {
            val existing = current
            if (existing != null && !existing.retired &&
                loadedModelDir == modelDir && loadedNames == names && loadedConfigSig == sig
            ) {
                existing.activeSessions++
                managed = existing
            } else {
                if (existing != null) {
                    existing.retired = true
                    if (existing.activeSessions == 0) {
                        toDispose = existing.instance
                    }
                    current = null
                    loadedModelDir = null
                    loadedNames = null
                    loadedConfigSig = null
                }
                VoiceLog.i(TAG, "loading model from $modelDir (config=$sig)")
                val files = SherpaModelFiles.resolve(modelDir, names)
                val recognizerConfig = OnlineRecognizerConfig(
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = files.encoder,
                            decoder = files.decoder,
                            joiner = files.joiner
                        ),
                        tokens = files.tokens,
                        numThreads = config.numThreads,
                        debug = false,
                        provider = config.provider
                    ),
                    enableEndpoint = true,
                    decodingMethod = config.decodingMethod,
                    maxActivePaths = config.maxActivePaths,
                    blankPenalty = config.blankPenalty,
                    endpointConfig = EndpointConfig(
                        rule1 = EndpointRule(false, 2.4f, 0.0f),
                        rule2 = EndpointRule(true, config.endpointSilence, 0.0f),
                        rule3 = EndpointRule(false, 0.0f, config.endpointMaxUtterance)
                    )
                )
                val created = ManagedRecognizer(OnlineRecognizer(config = recognizerConfig))
                created.activeSessions = 1
                current = created
                loadedModelDir = modelDir
                loadedNames = names
                loadedConfigSig = sig
                VoiceLog.i(TAG, "model loaded into memory")
                managed = created
            }
        }
        toDispose?.let { runCatching { it.release() } }
        Lease(managed.instance) { releaseLease(managed) }
    }

    /**
     * 异步释放当前加载的模型（不阻塞主线程，且等待活跃会话全部退出后再释放原生句柄）。
     */
    fun releaseAsync() {
        ioScope.launch {
            var toDispose: OnlineRecognizer? = null
            synchronized(lock) {
                val existing = current ?: return@launch
                existing.retired = true
                current = null
                loadedModelDir = null
                loadedNames = null
                loadedConfigSig = null
                if (existing.activeSessions == 0) {
                    toDispose = existing.instance
                } else {
                    VoiceLog.i(TAG, "model retired, deferring native release (active=${existing.activeSessions})")
                }
            }
            if (toDispose != null) {
                runCatching { toDispose!!.release() }
                VoiceLog.i(TAG, "model released")
            }
        }
    }

    private fun releaseLease(managed: ManagedRecognizer) {
        var toDispose: OnlineRecognizer? = null
        synchronized(lock) {
            if (managed.activeSessions > 0) {
                managed.activeSessions--
            }
            if (managed.retired && managed.activeSessions == 0) {
                toDispose = managed.instance
            }
        }
        if (toDispose != null) {
            ioScope.launch {
                runCatching { toDispose!!.release() }
                VoiceLog.i(TAG, "deferred model released")
            }
        }
    }

    private const val TAG = "ModelHolder"
}
