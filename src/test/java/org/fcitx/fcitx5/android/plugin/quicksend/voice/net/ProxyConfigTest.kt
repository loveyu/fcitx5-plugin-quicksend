/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyConfigTest {

    @Test
    fun fromUri_parsesValidHttpAndSocks5() {
        val http = ProxyConfig.fromUri("http://127.0.0.1:7890")
        assertTrue(http.enabled)
        assertEquals(ProxyType.HTTP, http.type)
        assertEquals("127.0.0.1", http.host)
        assertEquals(7890, http.port)

        val socks = ProxyConfig.fromUri("socks5://user:pass@proxy.local")
        assertTrue(socks.enabled)
        assertEquals(ProxyType.SOCKS, socks.type)
        assertEquals("proxy.local", socks.host)
        assertEquals(1080, socks.port)
        assertEquals("user", socks.user)
        assertEquals("pass", socks.pass)
    }

    @Test
    fun fromUri_rejectsUnsupportedSchemesAndInvalidPorts() {
        assertEquals(ProxyConfig.NONE, ProxyConfig.fromUri("ftp://127.0.0.1:21"))
        assertEquals(ProxyConfig.NONE, ProxyConfig.fromUri("http://127.0.0.1:0"))
        assertEquals(ProxyConfig.NONE, ProxyConfig.fromUri("http://127.0.0.1:70000"))
        assertEquals(ProxyConfig.NONE, ProxyConfig.fromUri("http://"))

        assertTrue(ProxyConfig.isValidUriOrEmpty(""))
        assertTrue(ProxyConfig.isValidUriOrEmpty("   "))
        assertTrue(ProxyConfig.isValidUriOrEmpty("https://127.0.0.1:8443"))
        assertFalse(ProxyConfig.isValidUriOrEmpty("ftp://127.0.0.1:21"))
        assertFalse(ProxyConfig.isValidUriOrEmpty("http://127.0.0.1:99999"))
    }
}
