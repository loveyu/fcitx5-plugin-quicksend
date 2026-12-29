/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa

import android.content.SharedPreferences
import org.fcitx.fcitx5.android.plugin.quicksend.QuickSendPrefs
import java.io.File

/**
 * Sherpa 流式 Zipformer-transducer 模型的 4 个必需文件名。
 */
data class SherpaModelNames(
    val encoder: String = DEFAULT_ENCODER,
    val decoder: String = DEFAULT_DECODER,
    val joiner: String = DEFAULT_JOINER,
    val tokens: String = DEFAULT_TOKENS
) {
    /** 用于下载/校验的有序文件列表。 */
    fun all(): List<String> = listOf(encoder, decoder, joiner, tokens)

    companion object {
        const val DEFAULT_ENCODER = "encoder.int8.onnx"
        const val DEFAULT_DECODER = "decoder.onnx"
        const val DEFAULT_JOINER = "joiner.int8.onnx"
        const val DEFAULT_TOKENS = "tokens.txt"

        fun sanitizeFileName(raw: String?, fallback: String): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return fallback
            if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) {
                return fallback
            }
            return trimmed
        }

        fun fromPrefs(prefs: SharedPreferences): SherpaModelNames = SherpaModelNames(
            encoder = sanitizeFileName(prefs.getString(QuickSendPrefs.VOICE_NAME_ENCODER, null), DEFAULT_ENCODER),
            decoder = sanitizeFileName(prefs.getString(QuickSendPrefs.VOICE_NAME_DECODER, null), DEFAULT_DECODER),
            joiner = sanitizeFileName(prefs.getString(QuickSendPrefs.VOICE_NAME_JOINER, null), DEFAULT_JOINER),
            tokens = sanitizeFileName(prefs.getString(QuickSendPrefs.VOICE_NAME_TOKENS, null), DEFAULT_TOKENS)
        )
    }
}

/**
 * 解析模型目录，返回 4 个文件的绝对路径并校验存在与路径安全。
 */
data class SherpaModelFiles(
    val encoder: String,
    val decoder: String,
    val joiner: String,
    val tokens: String
) {
    companion object {
        fun resolve(modelDir: File, names: SherpaModelNames = SherpaModelNames()): SherpaModelFiles {
            val canonicalDir = modelDir.canonicalFile
            fun path(name: String): String {
                require(!name.contains('/') && !name.contains('\\') && !name.contains("..")) {
                    "Invalid model file name: $name"
                }
                val f = File(modelDir, name)
                require(f.canonicalFile.parentFile == canonicalDir) {
                    "Model path escapes modelDir: $name"
                }
                require(f.exists() && f.length() > 0) { "Sherpa model file missing or empty: ${f.absolutePath}" }
                return f.absolutePath
            }
            return SherpaModelFiles(
                encoder = path(names.encoder),
                decoder = path(names.decoder),
                joiner = path(names.joiner),
                tokens = path(names.tokens)
            )
        }
    }
}
