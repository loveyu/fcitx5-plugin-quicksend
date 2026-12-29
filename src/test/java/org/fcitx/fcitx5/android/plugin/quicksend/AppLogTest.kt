/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class AppLogTest {

    @Test
    fun redactSensitive_masksUrlUserInfoQuerySecretsAndAuthHeaders() {
        val raw = "proxy=socks5://alice:s3cr3t@127.0.0.1:1080 " +
            "url=wss://example.com/ws?token=abc123&engine=16k_zh&signature=xyz%3D " +
            "Authorization: Bearer top-secret-token"
        val redacted = AppLog.redactSensitive(raw)

        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz%3D"))
        assertFalse(redacted.contains("top-secret-token"))
        assertTrue(redacted.contains("socks5://***@127.0.0.1:1080"))
        assertTrue(redacted.contains("token=***"))
        assertTrue(redacted.contains("engine=16k_zh"))
        assertTrue(redacted.contains("signature=***"))
        assertTrue(redacted.contains("Authorization: Bearer ***"))
    }

    @Test
    fun redactSensitive_keepsOrdinaryMessageIntact() {
        val msg = "ws opened (101), latency=42ms"
        assertEquals(msg, AppLog.redactSensitive(msg))
    }

    @Test
    fun formatTimestamp_isThreadSafeUnderConcurrency() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val pattern = Regex("""\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}""")
            val tasks = (1..200).map { i ->
                Callable {
                    val ts = AppLog.formatTimestamp(Date(1_700_000_000_000L + i * 1000L))
                    assertTrue("invalid timestamp: $ts", pattern.matches(ts))
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
