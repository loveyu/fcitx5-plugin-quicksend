/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RecognitionEvent
import org.fcitx.fcitx5.android.plugin.quicksend.voice.SpeechRecognizer
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于 Sherpa-ONNX 的本地流式识别器（中文 Zipformer-transducer）。
 *
 * 线程模型：**所有 stream/record 原生对象只在唯一的 [nativeThread] 上创建、使用、释放**；
 * 且通过 [SherpaModelHolder.Lease] 在 `nativeThread` 彻底退出后才归还模型租约，杜绝 native UAF。
 */
class SherpaRecognizer(
    private val lease: SherpaModelHolder.Lease
) : SpeechRecognizer {

    private val onlineRec: OnlineRecognizer get() = lease.recognizer
    private val sampleRate = 16000
    private val eventChannel = Channel<RecognitionEvent>(Channel.BUFFERED)
    private val sessionLaunched = AtomicBoolean(false)

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var commitFinal = false
    @Volatile private var started = false
    @Volatile private var nativeThread: Thread? = null

    private var stream: OnlineStream? = null
    private var record: AudioRecord? = null

    override val events: Flow<RecognitionEvent> = eventChannel.receiveAsFlow()

    override suspend fun start() {
        if (started) return
        VoiceLog.i(TAG, "start: creating stream + AudioRecord")
        val ready = CompletableDeferred<Boolean>()
        running = true
        commitFinal = false
        sessionLaunched.set(true)
        val t = Thread({ runNativeSession(ready) }, "sherpa-native").apply { isDaemon = true }
        nativeThread = t
        t.start()
        if (!ready.await()) {
            VoiceLog.e(TAG, "start: initialization failed")
            throw IllegalStateException("Sherpa recognizer initialization failed")
        }
        started = true
        VoiceLog.i(TAG, "start: native ready")
    }

    private fun runNativeSession(ready: CompletableDeferred<Boolean>) {
        try {
            val st = onlineRec.createStream()
            stream = st

            val ar = createAudioRecord()
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { ar.release() }
                throw IllegalStateException("AudioRecord initialization failed")
            }
            // 先挂入字段再启动录音，避免 startRecording 抛异常时泄漏底层 AudioRecord
            record = ar
            if (!paused) {
                ar.startRecording()
            }

            ready.complete(true)

            recordingLoop(onlineRec, st, ar)

            if (commitFinal) {
                VoiceLog.i(TAG, "native: flushing final result")
                try {
                    st.inputFinished()
                    while (onlineRec.isReady(st)) onlineRec.decode(st)
                    val text = onlineRec.getResult(st).text.trim()
                    VoiceLog.i(TAG, "native: final (${text.length} chars)")
                    eventChannel.trySend(RecognitionEvent.Final(text))
                } catch (e: Throwable) {
                    VoiceLog.e(TAG, "native: flush final failed", e)
                    eventChannel.trySend(RecognitionEvent.Error(e))
                }
            }
        } catch (e: Throwable) {
            VoiceLog.e(TAG, "native session error: ${e.message}", e)
            eventChannel.trySend(RecognitionEvent.Error(e))
            ready.complete(false)
        } finally {
            cleanup()
            lease.release()
            VoiceLog.i(TAG, "native: cleanup done")
            runCatching { eventChannel.close() }
        }
    }

    private fun recordingLoop(rec: OnlineRecognizer, st: OnlineStream, ar: AudioRecord) {
        val samplesPerRead = sampleRate / 10
        val buf16 = ShortArray(samplesPerRead)
        val bufFloat = FloatArray(samplesPerRead)
        var lastPartial = ""
        while (running) {
            if (paused) {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { ar.stop() }
                }
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    if (!running) break
                }
                continue
            }
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                ar.startRecording()
            }
            val n = ar.read(buf16, 0, samplesPerRead)
            if (n < 0) {
                throw IllegalStateException("AudioRecord.read failed with error code $n")
            }
            if (n == 0) continue
            for (i in 0 until n) {
                bufFloat[i] = buf16[i] / 32768.0f
            }
            st.acceptWaveform(bufFloat.copyOfRange(0, n), sampleRate)
            while (rec.isReady(st)) rec.decode(st)
            val text = rec.getResult(st).text.trim()
            if (text != lastPartial) {
                lastPartial = text
                eventChannel.trySend(RecognitionEvent.Partial(text))
            }
            if (rec.isEndpoint(st)) {
                VoiceLog.i(TAG, "native: endpoint detected (len=${lastPartial.length})")
                if (lastPartial.isNotEmpty()) {
                    commitFinal = true
                    running = false
                    break
                } else {
                    rec.reset(st)
                }
            }
        }
    }

    override fun pauseRecording() {
        if (paused) return
        VoiceLog.i(TAG, "pauseRecording")
        paused = true
    }

    override fun resumeRecording() {
        if (!paused) return
        VoiceLog.i(TAG, "resumeRecording")
        paused = false
    }

    override suspend fun stop() {
        if (!started) return
        VoiceLog.i(TAG, "stop")
        commitFinal = true
        running = false
        nativeThread?.interrupt()
        awaitNativeThread()
        started = false
    }

    override suspend fun cancel() {
        if (!started) return
        VoiceLog.i(TAG, "cancel")
        commitFinal = false
        running = false
        nativeThread?.interrupt()
        awaitNativeThread()
        started = false
    }

    private suspend fun awaitNativeThread() {
        val t = nativeThread ?: return
        withContext(Dispatchers.IO) {
            val done = runCatching { t.join(2_000); !t.isAlive }.getOrDefault(false)
            if (!done) VoiceLog.w(TAG, "native thread still alive after join(2s)")
        }
    }

    /**
     * 非阻塞强制释放：仅通知 native 线程退出并关闭事件流，不在主线程同步 join 避免 ANR；
     * 若会话尚未启动则直接归还模型租约，已启动的会话由 native 线程退出时在 finally 归还。
     */
    override fun releaseNow() {
        VoiceLog.i(TAG, "releaseNow")
        commitFinal = false
        running = false
        nativeThread?.interrupt()
        nativeThread = null
        if (!sessionLaunched.get()) {
            lease.release()
        }
        runCatching { eventChannel.close() }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord {
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
        val bufSize = maxOf(minBuf * 2, sampleRate * 2)
        return AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            audioFormat,
            bufSize
        )
    }

    private fun cleanup() {
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        runCatching { stream?.release() }
        stream = null
    }

    private companion object {
        const val TAG = "SherpaRec"
    }
}
