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
    private var generation: Long = 0L

    /** 获取或加载模型并借出一次会话租约；调用方必须在 native 线程彻底结束访问后调用 [Lease.release]。 */
    suspend fun acquire(
        modelDir: File,
        names: SherpaModelNames = SherpaModelNames(),
        config: RecognitionConfig = RecognitionConfig()
    ): Lease = withContext(Dispatchers.IO) {
        val sig = config.toSignature()
        var existingMatch: ManagedRecognizer? = null
        var genAtStart = 0L
        synchronized(lock) {
            val existing = current
            if (existing != null && !existing.retired &&
                loadedModelDir == modelDir && loadedNames == names && loadedConfigSig == sig
            ) {
                existing.activeSessions++
                existingMatch = existing
            } else {
                genAtStart = generation
            }
        }
        if (existingMatch != null) {
            val matched = existingMatch!!
            return@withContext Lease(matched.instance) { releaseLease(matched) }
        }

        // 耗时原生模型加载放在锁外执行，避免阻塞 releaseAsync / releaseLease 1~5s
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
        val newInstance = OnlineRecognizer(config = recognizerConfig)
        val created = ManagedRecognizer(newInstance)

        var toDispose: OnlineRecognizer? = null
        val chosen: ManagedRecognizer
        synchronized(lock) {
            val existing = current
            if (existing != null && !existing.retired &&
                loadedModelDir == modelDir && loadedNames == names && loadedConfigSig == sig
            ) {
                // 并发加载同一配置时复用已入槽实例，释放本次重复构造的实例
                existing.activeSessions++
                chosen = existing
                toDispose = newInstance
            } else {
                if (existing != null) {
                    existing.retired = true
                    if (existing.activeSessions == 0) {
                        toDispose = existing.instance
                    }
                }
                created.activeSessions = 1
                // 若加载期间已被 releaseAsync 递增代次，仍允许本次租约正常使用，结束时自动释放
                if (generation != genAtStart) {
                    created.retired = true
                } else {
                    current = created
                    loadedModelDir = modelDir
                    loadedNames = names
                    loadedConfigSig = sig
                }
                chosen = created
            }
        }
        VoiceLog.i(TAG, "model loaded into memory")
        toDispose?.let { disposeAsync(it, "superseded model released") }
        Lease(chosen.instance) { releaseLease(chosen) }
    }

    /**
     * 同步标记当前模型退役并在后台释放（锁内仅做微秒级状态切换，消除异步获锁乱序 retire 新模型的竞态）。
     */
    fun releaseAsync() {
        var toDispose: OnlineRecognizer? = null
        synchronized(lock) {
            generation++
            val existing = current ?: return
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
        toDispose?.let { disposeAsync(it, "model released") }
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
        toDispose?.let { disposeAsync(it, "deferred model released") }
    }

    private fun disposeAsync(instance: OnlineRecognizer, logMsg: String) {
        ioScope.launch {
            runCatching { instance.release() }
            VoiceLog.i(TAG, logMsg)
        }
    }

    private const val TAG = "ModelHolder"
}
