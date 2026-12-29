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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun appendStableAndSetPartial_accumulatesMultiSentenceText() {
        val rec = FakeWsRecognizer()
        assertEquals("第一句。", rec.triggerStable("第一句。"))
        assertEquals("第一句。第二", rec.triggerPartial("第二"))
        assertEquals("第一句。第二句。", rec.triggerStable("第二句。"))
    }
}
