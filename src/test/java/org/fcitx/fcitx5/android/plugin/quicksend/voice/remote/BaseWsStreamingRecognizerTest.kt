/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.remote

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.WebSocket
import org.fcitx.fcitx5.android.plugin.quicksend.voice.ErrorKind
import org.fcitx.fcitx5.android.plugin.quicksend.voice.RecognitionEvent
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.glm.GlmAsrRecognizer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BaseWsStreamingRecognizerTest {

    private class FakeWsRecognizer : BaseWsStreamingRecognizer() {
        override val tag: String = "FakeWS"
        override suspend fun buildRequest(): Request = Request.Builder().url("wss://example.com").build()
        override fun sendFinish(webSocket: WebSocket) {}
        override fun handleMessage(webSocket: WebSocket, obj: JSONObject) {}
        override fun classifyFailure(t: Throwable, code: Int, body: String?): ErrorKind = ErrorKind.Generic

        fun triggerStable(text: String): String = appendStable(text)
        fun triggerPartial(text: String): String = setPartial(text)
        fun triggerFinal(text: String) = markFinal(RecognitionEvent.Final(text))
        fun triggerAuthFailure() = failSession(RuntimeException("auth fail"), ErrorKind.RemoteAuth)
        fun ended(): Boolean = isSessionEnded
    }

    @Test
    fun stopWithEmptyText_emitsEmptyFinalOnce() = runBlocking {
        val rec = FakeWsRecognizer()
        rec.stop()

        val first = rec.events.first()
        assertEquals(RecognitionEvent.Final(""), first)

        // 再次触发不应重复下发 Final
        rec.triggerFinal("ignored")
        val second = withTimeoutOrNull(100) { rec.events.first() }
        assertNull(second)
    }

    @Test
    fun cancelAndFailSession_preventSubsequentServerCloseFinal() = runBlocking {
        val cancelledRec = FakeWsRecognizer()
        cancelledRec.triggerStable("不应该被提交")
        cancelledRec.cancel()
        assertTrue(cancelledRec.ended())
        cancelledRec.triggerFinal("不应该被提交")
        assertNull(withTimeoutOrNull(100) { cancelledRec.events.first() })

        val failedRec = FakeWsRecognizer()
        failedRec.triggerAuthFailure()
        val first = failedRec.events.first()
        assertTrue(first is RecognitionEvent.Error && first.kind == ErrorKind.RemoteAuth)
        assertTrue(failedRec.ended())
        failedRec.triggerFinal("不应该冲掉错误")
        assertNull(withTimeoutOrNull(100) { failedRec.events.first() })
    }

    @Test
    fun appendStableAndSetPartial_accumulatesMultiSentenceText() {
        val rec = FakeWsRecognizer()
        assertEquals("第一句。", rec.triggerStable("第一句。"))
        assertEquals("第一句。第二", rec.triggerPartial("第二"))
        assertEquals("第一句。第二句。", rec.triggerStable("第二句。"))
    }

    @Test
    fun glmWavHeader_hasValidRiffWaveLayout() {
        val header = GlmAsrRecognizer.buildWavHeader(dataSize = 32000, sampleRate = 16000)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
    }
}
