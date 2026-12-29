/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.ui

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import org.fcitx.fcitx5.android.plugin.quicksend.QuickSendPrefs
import org.fcitx.fcitx5.android.plugin.quicksend.R
import org.fcitx.fcitx5.android.plugin.quicksend.ui.components.QuickSendTopBar
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.AlibabaCloudAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.BaiduAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.GlmAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackendStore
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.StreamingAsrServerBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.TencentAsrV1Backend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.TencentAsrV2Backend
import kotlin.math.roundToInt

private val ROW_HEIGHT = 72.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteAsrSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var backends by remember { mutableStateOf(RemoteBackendStore.list(context)) }
    var editing by remember { mutableStateOf<RemoteBackend?>(null) }
    var showAdd by remember { mutableStateOf(false) }

    // 监听后端列表键变化（测试模式在服务里回写 tested 时实时刷新列表）
    DisposableEffect(Unit) {
        val prefs = context.getSharedPreferences(QuickSendPrefs.FILE, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == QuickSendPrefs.VOICE_REMOTE_BACKENDS) {
                backends = RemoteBackendStore.list(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun reload() { backends = RemoteBackendStore.list(context) }

    fun move(from: Int, to: Int) {
        if (from == to) return
        val list = backends.toMutableList()
        val item = list.removeAt(from)
        list.add(to.coerceIn(0, list.size), item)
        RemoteBackendStore.save(context, list)
        backends = list
    }

    fun applyEnable(b: RemoteBackend, enable: Boolean) {
        val updated = backends.map { if (it.id == b.id) it.withEnable(enable) else it }
        // 重新分区：启用在前（保留相对序）、未启用在后（保留相对序）
        val partitioned = updated.filter { it.enable } + updated.filterNot { it.enable }
        RemoteBackendStore.save(context, partitioned)
        backends = partitioned
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            QuickSendTopBar(
                title = stringResource(R.string.remote_voice_title),
                onBack = onBack
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAdd = true }) { Text("+", style = MaterialTheme.typography.titleLarge) }
        }
    ) { padding ->
        if (backends.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.remote_empty), modifier = Modifier.padding(24.dp))
            }
        } else {
            BackendList(
                backends = backends,
                modifier = Modifier.padding(padding),
                onReorder = ::move,
                onClick = { editing = it },
                onToggleEnable = ::applyEnable,
            )
        }
    }

    // 添加远端：选择类型
    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text(stringResource(R.string.remote_choose_type)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(onClick = {
                        showAdd = false
                        editing = StreamingAsrServerBackend(id = RemoteBackendStore.newId(), name = "streaming-asr-server")
                    }) { Text(stringResource(R.string.remote_type_streaming)) }
                    TextButton(onClick = {
                        showAdd = false
                        editing = TencentAsrV1Backend(id = RemoteBackendStore.newId(), name = "tencent-asr-v1")
                    }) { Text(stringResource(R.string.remote_type_tencent_v1)) }
                    TextButton(onClick = {
                        showAdd = false
                        editing = TencentAsrV2Backend(id = RemoteBackendStore.newId(), name = "tencent-asr-v2")
                    }) { Text(stringResource(R.string.remote_type_tencent)) }
                    TextButton(onClick = {
                        showAdd = false
                        editing = AlibabaCloudAsrBackend(id = RemoteBackendStore.newId(), name = "alibaba-asr")
                    }) { Text(stringResource(R.string.remote_type_alibaba)) }
                    TextButton(onClick = {
                        showAdd = false
                        editing = BaiduAsrBackend(id = RemoteBackendStore.newId(), name = "baidu-asr")
                    }) { Text(stringResource(R.string.remote_type_baidu)) }
                    TextButton(onClick = {
                        showAdd = false
                        editing = GlmAsrBackend(id = RemoteBackendStore.newId(), name = "glm-asr")
                    }) { Text(stringResource(R.string.remote_type_glm)) }
                }
            },
            confirmButton = { TextButton(onClick = { showAdd = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }

    editing?.let { b ->
        RemoteBackendEditDrawer(
            backend = b,
            onSave = { saved ->
                RemoteBackendStore.upsert(context, saved)
                // 保存后同样保持「启用在前、未启用在后」分区一致
                val all = RemoteBackendStore.list(context)
                val partitioned = all.filter { it.enable } + all.filterNot { it.enable }
                RemoteBackendStore.save(context, partitioned)
                backends = partitioned
                editing = saved // 保留稳定 id，便于后续测试回写
            },
            onDelete = { id ->
                RemoteBackendStore.remove(context, id)
                reload()
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun BackendList(
    backends: List<RemoteBackend>,
    modifier: Modifier,
    onReorder: (Int, Int) -> Unit,
    onClick: (RemoteBackend) -> Unit,
    onToggleEnable: (RemoteBackend, Boolean) -> Unit,
) {
    val density = LocalDensity.current
    // 含上下各 4.dp 卡片间距，保证拖拽换位步长与真实占位一致
    val rowStepPx = with(density) { (ROW_HEIGHT + 8.dp).toPx() }
    var dragFrom by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val latestLastIndex by rememberUpdatedState(backends.lastIndex)
    val latestOnReorder by rememberUpdatedState(onReorder)

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 88.dp)
    ) {
        itemsIndexed(backends, key = { _, b -> b.id }) { index, backend ->
            val currentIndex by rememberUpdatedState(index)
            // 捕获为局部 val，便于 smart-cast（dragFrom 是 delegated property 不能直接 smart-cast）
            val from = dragFrom
            val tgt = if (from != null) {
                (from + (dragOffset / rowStepPx).roundToInt()).coerceIn(0, backends.lastIndex)
            } else -1
            val ty = when {
                from == null -> 0f
                index == from -> dragOffset
                from < index && index <= tgt -> -rowStepPx // 被下拖挤上去
                tgt <= index && index < from -> rowStepPx  // 被上拖挤下去
                else -> 0f
            }
            OutlinedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .heightIn(min = ROW_HEIGHT)
                    .zIndex(if (index == from) 1f else 0f)
                    .clickable { onClick(backend) }
                    .graphicsLayer { translationY = ty }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .pointerInput(backend.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { dragFrom = currentIndex; dragOffset = 0f },
                                    onDrag = { _, delta -> dragOffset += delta.y },
                                    onDragEnd = {
                                        val f = dragFrom
                                        if (f != null) {
                                            val t = (f + (dragOffset / rowStepPx).roundToInt())
                                                .coerceIn(0, latestLastIndex)
                                            if (t != f) latestOnReorder(f, t)
                                        }
                                        dragFrom = null; dragOffset = 0f
                                    },
                                    onDragCancel = { dragFrom = null; dragOffset = 0f }
                                )
                            }
                            .padding(horizontal = 6.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_drag_handle),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Column(
                        Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                backend.name.ifBlank { typeLabel(backend) },
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "  " + typeLabel(backend),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            stringResource(if (backend.tested) R.string.remote_tested_yes else R.string.remote_tested_no),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = backend.enable,
                        onCheckedChange = { onToggleEnable(backend, it) }
                    )
                }
            }
        }
        item {
            Text(
                stringResource(R.string.remote_priority_hint),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
    }
}

internal fun toast(context: Context, resId: Int) {
    Toast.makeText(context, resId, Toast.LENGTH_SHORT).show()
}
