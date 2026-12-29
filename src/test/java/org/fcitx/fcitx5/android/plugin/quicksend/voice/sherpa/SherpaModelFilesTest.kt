/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SherpaModelFilesTest {

    @Test
    fun sanitizeFileName_blocksTraversalAndBlank() {
        assertEquals("encoder.int8.onnx", SherpaModelNames.sanitizeFileName("", "encoder.int8.onnx"))
        assertEquals("encoder.int8.onnx", SherpaModelNames.sanitizeFileName("../evil.onnx", "encoder.int8.onnx"))
        assertEquals("encoder.int8.onnx", SherpaModelNames.sanitizeFileName("sub/a.onnx", "encoder.int8.onnx"))
        assertEquals("encoder.int8.onnx", SherpaModelNames.sanitizeFileName("sub\\a.onnx", "encoder.int8.onnx"))
        assertEquals("custom.onnx", SherpaModelNames.sanitizeFileName("  custom.onnx ", "encoder.int8.onnx"))
    }

    @Test
    fun resolve_validatesPresenceAndPathContainment() {
        val dir = Files.createTempDirectory("sherpa_model_test").toFile()
        try {
            val names = SherpaModelNames()
            names.all().forEach { name -> File(dir, name).writeText("dummy") }

            val resolved = SherpaModelFiles.resolve(dir, names)
            assertEquals(File(dir, names.encoder).absolutePath, resolved.encoder)

            assertThrows(IllegalArgumentException::class.java) {
                SherpaModelFiles.resolve(dir, names.copy(encoder = "../escape.onnx"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
