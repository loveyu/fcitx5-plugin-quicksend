/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPositionTest {

    private val portraitBounds = OverlayPosition.SafeBounds(
        left = 0,
        top = 100,
        right = 1080,
        bottom = 2280
    )

    @Test
    fun resolvePosition_placesButtonAtRequestedSideAndRatio() {
        val (rx, ry) = OverlayPosition.resolvePosition(
            bounds = portraitBounds,
            btnW = 144,
            btnH = 144,
            marginPx = 18,
            snapRight = true,
            yRatio = 0.5f
        )
        assertEquals(1080 - 18 - 144, rx)
        assertEquals(118 + (2280 - 18 - 144 - 118) / 2, ry)

        val (lx, _) = OverlayPosition.resolvePosition(
            bounds = portraitBounds,
            btnW = 144,
            btnH = 144,
            marginPx = 18,
            snapRight = false,
            yRatio = 0f
        )
        assertEquals(18, lx)
    }

    @Test
    fun snapResult_snapsToNearestSideAndPreservesRatioAcrossResolutions() {
        val leftSnap = OverlayPosition.snapResult(
            bounds = portraitBounds,
            btnW = 144,
            btnH = 144,
            marginPx = 18,
            currentX = 200,
            currentY = 600
        )
        assertFalse(leftSnap.snapRight)
        assertEquals(18, leftSnap.targetX)
        assertEquals(600, leftSnap.targetY)

        val rightSnap = OverlayPosition.snapResult(
            bounds = portraitBounds,
            btnW = 144,
            btnH = 144,
            marginPx = 18,
            currentX = 700,
            currentY = 20
        )
        assertTrue(rightSnap.snapRight)
        assertEquals(1080 - 18 - 144, rightSnap.targetX)
        // 超过顶部安全区时自动收敛到安全区顶部 + margin
        assertEquals(118, rightSnap.targetY)
        assertEquals(0f, rightSnap.yRatio, 0.001f)
    }

    @Test
    fun clampDrag_handlesTinyOrDegenerateBoundsWithoutCrash() {
        val tiny = OverlayPosition.SafeBounds(left = 50, top = 80, right = 100, bottom = 120)
        val (x, y) = OverlayPosition.clampDrag(tiny, btnW = 144, btnH = 144, rawX = -20, rawY = 500)
        assertEquals(50, x)
        assertEquals(80, y)
    }
}
