/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.sherpa

import android.content.Context
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceLog
import java.io.File

/**
 * 动态加载 Sherpa-ONNX 的 4 个原生库（不再随 APK 打包）。
 *
 * - 加载前确保每个 `.so` 只读（`setWritable(false, false)`），满足 Android 14+ SAFER_DYNAMIC_CODE_LOADING；
 * - 一个进程内 `.so` 只能加载一次、不可卸载；更换版本需重启 App。
 */
object NativeLibLoader {

    private const val TAG = "NativeLib"

    /** 依赖加载顺序（DT_NEEDED）：onnxruntime ← c-api ← cxx-api ← jni。 */
    private val LIB_LOAD_ORDER = listOf(
        "libonnxruntime.so",
        "libsherpa-onnx-c-api.so",
        "libsherpa-onnx-cxx-api.so",
        "libsherpa-onnx-jni.so"
    )

    @Volatile
    private var loadedVersion: String? = null

    @Volatile
    var lastError: String? = null
        private set

    private val lock = Any()

    /** 是否已在本进程内加载过 .so。 */
    val isLoaded: Boolean get() = loadedVersion != null

    /** 已加载的版本标识；未加载返回 null。 */
    fun loadedVersion(): String? = loadedVersion

    fun ensureLoaded(context: Context, libDir: File, version: String): Boolean {
        synchronized(lock) {
            val current = loadedVersion
            if (current == version) return true
            if (current != null) {
                VoiceLog.w(
                    TAG,
                    "already loaded '$current', cannot hot-swap to '$version' — restart required"
                )
                return false
            }
            lastError = null
            return try {
                // 1) 注入目录到类加载器，使 OnlineRecognizer 静态块的 loadLibrary 能找到 jni 库
                val cl = context.classLoader ?: ClassLoader.getSystemClassLoader()
                if (!injectNativeLibDir(cl, libDir)) {
                    val msg = "inject native lib dir failed: $libDir"
                    lastError = msg
                    VoiceLog.e(TAG, msg)
                    return false
                }
                // 2) 按依赖顺序 System.load 全部 .so；加载前强制只读兼容 Android 14+ DCL
                for (name in LIB_LOAD_ORDER) {
                    val f = File(libDir, name)
                    require(f.isFile && f.length() > 0) { "missing or empty native lib: ${f.absolutePath}" }
                    if (f.canWrite()) {
                        f.setWritable(false, false)
                    }
                    VoiceLog.i(TAG, "System.load(${f.name})")
                    System.load(f.absolutePath)
                }
                loadedVersion = version
                VoiceLog.i(TAG, "native libs loaded (version=$version)")
                true
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                VoiceLog.e(TAG, "native lib load failed: ${t.message}", t)
                false
            }
        }
    }

    /**
     * 反射把 [dir] 加入 [dalvik.system.BaseDexClassLoader] 的 `nativeLibraryPathElements`。
     * 兼容 `old` 为空数组的情况（APK 排除全部内置 `.so` 时可能出现）。
     */
    private fun injectNativeLibDir(loader: ClassLoader, dir: File): Boolean {
        return try {
            val baseCls = Class.forName("dalvik.system.BaseDexClassLoader")
            val pathListField = baseCls.getDeclaredField("pathList").apply { isAccessible = true }
            val pathList = pathListField.get(loader) ?: return false
            val plc = pathList.javaClass

            val elemsField = plc.getDeclaredField("nativeLibraryPathElements").apply { isAccessible = true }
            val old = elemsField.get(pathList) as? Array<*> ?: emptyArray<Any>()

            val elemCls = old.javaClass.componentType
                ?.takeIf { it != Any::class.java }
                ?: Class.forName("dalvik.system.DexPathList\$NativeLibraryElement")

            if (anyElementPointsTo(elemCls, old, dir)) return true

            val newElem = runCatching {
                elemCls.getDeclaredConstructor(File::class.java).apply { isAccessible = true }.newInstance(dir)
            }.getOrElse {
                elemCls.getDeclaredConstructor(File::class.java, String::class.java)
                    .apply { isAccessible = true }.newInstance(dir, null)
            }

            @Suppress("UNCHECKED_CAST")
            val merged = java.lang.reflect.Array.newInstance(elemCls, old.size + 1) as Array<Any?>
            merged[0] = newElem
            for (i in old.indices) merged[i + 1] = old[i]
            elemsField.set(pathList, merged)

            runCatching {
                val dirsField = plc.getDeclaredField("nativeLibraryDirectories").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                (dirsField.get(pathList) as? MutableList<File>)?.let { dirs ->
                    if (dirs.none { it.absolutePath == dir.absolutePath }) dirs.add(0, dir)
                }
            }
            VoiceLog.i(TAG, "injected native lib dir: $dir")
            true
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            VoiceLog.e(TAG, "injectNativeLibDir failed: ${t.message}", t)
            false
        }
    }

    private fun anyElementPointsTo(elemCls: Class<*>, elements: Array<*>, dir: File): Boolean = runCatching {
        val pathField = elemCls.getDeclaredField("path").apply { isAccessible = true }
        elements.any { (pathField.get(it) as? File)?.absolutePath == dir.absolutePath }
    }.getOrDefault(false)
}
