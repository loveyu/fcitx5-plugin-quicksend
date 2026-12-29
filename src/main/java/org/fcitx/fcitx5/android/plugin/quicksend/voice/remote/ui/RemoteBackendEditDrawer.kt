/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.plugin.quicksend.R
import org.fcitx.fcitx5.android.plugin.quicksend.voice.VoiceOverlayService
import org.fcitx.fcitx5.android.plugin.quicksend.voice.net.ProxyConfig
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.AlibabaCloudAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.BaiduAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.GlmAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackendStore
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.StreamingAsrServerBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.TencentAsrBackend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.TencentAsrV1Backend
import org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.TencentAsrV2Backend

/**
 * 从下往上弹出的编辑抽屉。按后端类型渲染对应表单，支持保存/删除/单后端测试。
 * 测试：先保存（拿到稳定 id 供 tested 回写）→ 序列化 → 拉起 [VoiceOverlayService] 测试模式 → 关闭抽屉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteBackendEditDrawer(
    backend: RemoteBackend,
    onSave: (RemoteBackend) -> Unit,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // 以 backend.id 为 key，切换编辑对象时整体重置表单状态
    val streaming = backend as? StreamingAsrServerBackend
    val tencentV2 = backend as? TencentAsrV2Backend
    val tencentV1 = backend as? TencentAsrV1Backend
    val alibaba = backend as? AlibabaCloudAsrBackend
    val glm = backend as? GlmAsrBackend
    // V1/V2 字段同构，取实际后端的值；都没有时按各自默认（仅影响新建瞬时态）
    val tencent: TencentAsrBackend? = tencentV1 ?: tencentV2

    var name by rememberSaveable(backend.id) { mutableStateOf(backend.name) }
    var enable by rememberSaveable(backend.id) { mutableStateOf(backend.enable) }
    var proxy by rememberSaveable(backend.id) { mutableStateOf(backend.proxy) }
    var baseUrl by rememberSaveable(backend.id) { mutableStateOf(tencent?.baseUrl ?: "") }
    var url by rememberSaveable(backend.id) { mutableStateOf(streaming?.url ?: alibaba?.url ?: "") }
    var token by rememberSaveable(backend.id) { mutableStateOf(streaming?.token ?: "") }
    var appId by rememberSaveable(backend.id) { mutableStateOf(tencent?.appId ?: "") }
    var secretId by rememberSaveable(backend.id) { mutableStateOf(tencent?.secretId ?: "") }
    var secretKey by rememberSaveable(backend.id) { mutableStateOf(tencent?.secretKey ?: "") }
    var engine by rememberSaveable(backend.id) {
        mutableStateOf(tencent?.engineModelType ?: if (tencentV1 != null) "16k_zh" else "16k_zh_en_2.0")
    }
    var voiceFormat by rememberSaveable(backend.id) { mutableStateOf((tencent?.voiceFormat ?: 1).toString()) }
    var needVad by rememberSaveable(backend.id) { mutableStateOf((tencent?.needVad ?: 1).toString()) }
    var filterDirty by rememberSaveable(backend.id) { mutableStateOf((tencent?.filterDirty ?: 0).toString()) }
    var filterModal by rememberSaveable(backend.id) { mutableStateOf((tencent?.filterModal ?: 0).toString()) }
    var filterPunc by rememberSaveable(backend.id) { mutableStateOf((tencentV1?.filterPunc ?: 0).toString()) }
    var convertNum by rememberSaveable(backend.id) { mutableStateOf((tencent?.convertNumMode ?: 1).toString()) }
    var hotword by rememberSaveable(backend.id) { mutableStateOf(tencent?.hotwordList ?: "") }
    var appKey by rememberSaveable(backend.id) { mutableStateOf(alibaba?.appKey ?: "") }
    var alibabaToken by rememberSaveable(backend.id) { mutableStateOf(alibaba?.token ?: "") }
    var alibabaAkId by rememberSaveable(backend.id) { mutableStateOf(alibaba?.accessKeyId ?: "") }
    var alibabaAkSecret by rememberSaveable(backend.id) { mutableStateOf(alibaba?.accessKeySecret ?: "") }
    var alibabaSampleRate by rememberSaveable(backend.id) { mutableStateOf((alibaba?.sampleRate ?: 16000).toString()) }
    var alibabaIntermediate by rememberSaveable(backend.id) { mutableStateOf(alibaba?.enableIntermediateResult ?: true) }
    var alibabaPunctuation by rememberSaveable(backend.id) { mutableStateOf(alibaba?.enablePunctuationPrediction ?: true) }
    var alibabaItn by rememberSaveable(backend.id) { mutableStateOf(alibaba?.enableInverseTextNormalization ?: true) }
    var glmApiKey by rememberSaveable(backend.id) { mutableStateOf(glm?.apiKey ?: "") }
    var glmBaseUrl by rememberSaveable(backend.id) { mutableStateOf(glm?.baseUrl ?: GlmAsrBackend.DEFAULT_BASE_URL) }
    var glmHotwords by rememberSaveable(backend.id) { mutableStateOf(glm?.hotwords ?: "") }
    val baidu = backend as? BaiduAsrBackend
    var baiduUrl by rememberSaveable(backend.id) { mutableStateOf(baidu?.url ?: BaiduAsrBackend.DEFAULT_URL) }
    var baiduAppId by rememberSaveable(backend.id) { mutableStateOf(baidu?.appId ?: "") }
    var baiduAppKey by rememberSaveable(backend.id) { mutableStateOf(baidu?.appKey ?: "") }
    var baiduDevPid by rememberSaveable(backend.id) { mutableStateOf((baidu?.devPid ?: BaiduAsrBackend.DEFAULT_DEV_PID).toString()) }

    val proxyValid = ProxyConfig.isValidUriOrEmpty(proxy)
    val baiduAppIdValid = baidu == null || baiduAppId.isBlank() || baiduAppId.trim().toIntOrNull() != null

    fun buildSaved(): RemoteBackend? {
        if (!proxyValid) return null
        val trimmedProxy = proxy.trim()
        return when (backend) {
            is StreamingAsrServerBackend -> {
                if (url.isBlank()) null
                else {
                    val newUrl = url.trim()
                    val newToken = token.trim()
                    val credChanged = newUrl != backend.url || newToken != backend.token || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "streaming-asr-server" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        url = newUrl,
                        token = newToken
                    )
                }
            }
            is TencentAsrV2Backend -> {
                if (baseUrl.isBlank() || appId.isBlank() || secretId.isBlank() || secretKey.isBlank()) null
                else {
                    val newBase = baseUrl.trim()
                    val newAppId = appId.trim()
                    val newSid = secretId.trim()
                    val newSkey = secretKey.trim()
                    val credChanged = newBase != backend.baseUrl || newAppId != backend.appId ||
                        newSid != backend.secretId || newSkey != backend.secretKey || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "tencent-asr-v2" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        baseUrl = newBase,
                        appId = newAppId,
                        secretId = newSid,
                        secretKey = newSkey,
                        engineModelType = engine.trim().ifBlank { "16k_zh_en_2.0" },
                        voiceFormat = voiceFormat.toIntOrNull() ?: 1,
                        needVad = needVad.toIntOrNull() ?: 1,
                        filterDirty = filterDirty.toIntOrNull() ?: 0,
                        filterModal = filterModal.toIntOrNull() ?: 0,
                        convertNumMode = convertNum.toIntOrNull() ?: 1,
                        hotwordList = hotword.trim(),
                    )
                }
            }
            is TencentAsrV1Backend -> {
                if (baseUrl.isBlank() || appId.isBlank() || secretId.isBlank() || secretKey.isBlank()) null
                else {
                    val newBase = baseUrl.trim()
                    val newAppId = appId.trim()
                    val newSid = secretId.trim()
                    val newSkey = secretKey.trim()
                    val credChanged = newBase != backend.baseUrl || newAppId != backend.appId ||
                        newSid != backend.secretId || newSkey != backend.secretKey || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "tencent-asr-v1" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        baseUrl = newBase,
                        appId = newAppId,
                        secretId = newSid,
                        secretKey = newSkey,
                        engineModelType = engine.trim().ifBlank { "16k_zh" },
                        voiceFormat = voiceFormat.toIntOrNull() ?: 1,
                        needVad = needVad.toIntOrNull() ?: 1,
                        filterDirty = filterDirty.toIntOrNull() ?: 0,
                        filterModal = filterModal.toIntOrNull() ?: 0,
                        filterPunc = filterPunc.toIntOrNull() ?: 0,
                        convertNumMode = convertNum.toIntOrNull() ?: 1,
                        hotwordList = hotword.trim(),
                    )
                }
            }
            is AlibabaCloudAsrBackend -> {
                if (url.isBlank() || appKey.isBlank()) null
                else {
                    val newUrl = url.trim()
                    val newAppKey = appKey.trim()
                    val newTok = alibabaToken.trim()
                    val newAkId = alibabaAkId.trim()
                    val newAkSec = alibabaAkSecret.trim()
                    val credChanged = newUrl != backend.url || newAppKey != backend.appKey ||
                        newTok != backend.token || newAkId != backend.accessKeyId ||
                        newAkSec != backend.accessKeySecret || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "alibaba-asr" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        url = newUrl,
                        appKey = newAppKey,
                        token = newTok,
                        accessKeyId = newAkId,
                        accessKeySecret = newAkSec,
                        enableIntermediateResult = alibabaIntermediate,
                        enablePunctuationPrediction = alibabaPunctuation,
                        enableInverseTextNormalization = alibabaItn,
                        sampleRate = alibabaSampleRate.toIntOrNull() ?: 16000,
                    )
                }
            }
            is GlmAsrBackend -> {
                if (glmApiKey.isBlank()) null
                else {
                    val newKey = glmApiKey.trim()
                    val newBase = glmBaseUrl.trim().ifBlank { GlmAsrBackend.DEFAULT_BASE_URL }
                    val credChanged = newKey != backend.apiKey || newBase != backend.baseUrl || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "glm-asr" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        apiKey = newKey,
                        baseUrl = newBase,
                        hotwords = glmHotwords.trim(),
                    )
                }
            }
            is BaiduAsrBackend -> {
                val trimmedId = baiduAppId.trim()
                if (trimmedId.isBlank() || trimmedId.toIntOrNull() == null || baiduAppKey.isBlank()) null
                else {
                    val newUrl = baiduUrl.trim().ifBlank { BaiduAsrBackend.DEFAULT_URL }
                    val newKey = baiduAppKey.trim()
                    val credChanged = newUrl != backend.url || trimmedId != backend.appId ||
                        newKey != backend.appKey || trimmedProxy != backend.proxy
                    backend.copy(
                        name = name.trim().ifBlank { "baidu-asr" },
                        enable = enable,
                        tested = if (credChanged) false else backend.tested,
                        proxy = trimmedProxy,
                        url = newUrl,
                        appId = trimmedId,
                        appKey = newKey,
                        devPid = baiduDevPid.toIntOrNull() ?: BaiduAsrBackend.DEFAULT_DEV_PID,
                    )
                }
            }
        }
    }

    fun startTest(saved: RemoteBackend) {
        val hasRecord = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasRecord) {
            android.widget.Toast.makeText(
                context,
                org.fcitx.fcitx5.android.plugin.quicksend.R.string.voice_need_record_permission,
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        if (!android.provider.Settings.canDrawOverlays(context)) {
            android.widget.Toast.makeText(
                context,
                org.fcitx.fcitx5.android.plugin.quicksend.R.string.voice_need_overlay_permission,
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        // 先 upsert（保证 tested 能按 id 回写），仅传 backendId 避免在 Intent 中暴露明文密钥
        onSave(saved)
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, VoiceOverlayService::class.java)
                    .setAction(VoiceOverlayService.ACTION_START)
                    .putExtra(VoiceOverlayService.EXTRA_TEST_MODE, true)
                    .putExtra(VoiceOverlayService.EXTRA_TEST_BACKEND_ID, saved.id)
            )
        } catch (e: SecurityException) {
            android.widget.Toast.makeText(
                context,
                org.fcitx.fcitx5.android.plugin.quicksend.R.string.voice_need_record_permission,
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        } catch (e: IllegalStateException) {
            android.widget.Toast.makeText(
                context,
                e.message ?: "无法启动测试语音服务",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(text = typeLabel(backend), style = androidx.compose.material3.MaterialTheme.typography.titleMedium)

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.remote_field_name)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.size(8.dp))
                Checkbox(checked = enable, onCheckedChange = { enable = it })
                Text(stringResource(R.string.remote_field_enable))
            }

            when (backend) {
                is StreamingAsrServerBackend -> {
                    OutlinedTextField(
                        value = url, onValueChange = { url = it },
                        label = { Text(stringResource(R.string.streaming_field_url)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = token, onValueChange = { token = it },
                        label = { Text(stringResource(R.string.streaming_field_token)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                is TencentAsrV1Backend, is TencentAsrV2Backend -> {
                    OutlinedTextField(
                        value = baseUrl, onValueChange = { baseUrl = it },
                        label = { Text(stringResource(R.string.tencent_field_baseurl)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = {
                        val defaultUrl = if (tencentV1 != null) TencentAsrV1Backend.DEFAULT_BASE_URL
                        else TencentAsrV2Backend.DEFAULT_BASE_URL
                        clipboard.setText(AnnotatedString(defaultUrl))
                        toast(context, R.string.tencent_default_copied)
                    }) { Text(stringResource(R.string.tencent_copy_default)) }
                    OutlinedTextField(value = appId, onValueChange = { appId = it }, label = { Text(stringResource(R.string.tencent_field_appid)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = secretId, onValueChange = { secretId = it }, label = { Text(stringResource(R.string.tencent_field_secretid)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = secretKey, onValueChange = { secretKey = it }, label = { Text(stringResource(R.string.tencent_field_secretkey)) }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = engine, onValueChange = { engine = it }, label = { Text(stringResource(if (tencentV1 != null) R.string.tencent_field_engine_v1 else R.string.tencent_field_engine)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = voiceFormat, onValueChange = { voiceFormat = it }, label = { Text(stringResource(R.string.tencent_field_voice_format)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = needVad, onValueChange = { needVad = it }, label = { Text(stringResource(R.string.tencent_field_needvad)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = filterDirty, onValueChange = { filterDirty = it }, label = { Text(stringResource(R.string.tencent_field_filter_dirty)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = filterModal, onValueChange = { filterModal = it }, label = { Text(stringResource(R.string.tencent_field_filter_modal)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    if (tencentV1 != null) {
                        OutlinedTextField(value = filterPunc, onValueChange = { filterPunc = it }, label = { Text(stringResource(R.string.tencent_field_filter_punc)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(value = convertNum, onValueChange = { convertNum = it }, label = { Text(stringResource(R.string.tencent_field_convert_num)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = hotword, onValueChange = { hotword = it }, label = { Text(stringResource(R.string.tencent_field_hotword)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                is AlibabaCloudAsrBackend -> {
                    OutlinedTextField(
                        value = url, onValueChange = { url = it },
                        label = { Text(stringResource(R.string.alibaba_field_url)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(AlibabaCloudAsrBackend.DEFAULT_URL))
                        toast(context, R.string.alibaba_default_copied)
                    }) { Text(stringResource(R.string.alibaba_copy_default)) }
                    OutlinedTextField(
                        value = appKey, onValueChange = { appKey = it },
                        label = { Text(stringResource(R.string.alibaba_field_appkey)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = alibabaToken, onValueChange = { alibabaToken = it },
                        label = { Text(stringResource(R.string.alibaba_field_token)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(R.string.alibaba_token_or_ak),
                        style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                    )
                    OutlinedTextField(
                        value = alibabaAkId, onValueChange = { alibabaAkId = it },
                        label = { Text(stringResource(R.string.alibaba_field_accesskey_id)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = alibabaAkSecret, onValueChange = { alibabaAkSecret = it },
                        label = { Text(stringResource(R.string.alibaba_field_accesskey_secret)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = alibabaSampleRate, onValueChange = { alibabaSampleRate = it },
                        label = { Text(stringResource(R.string.alibaba_field_sample_rate)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = alibabaIntermediate, onCheckedChange = { alibabaIntermediate = it })
                        Text(stringResource(R.string.alibaba_field_intermediate))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = alibabaPunctuation, onCheckedChange = { alibabaPunctuation = it })
                        Text(stringResource(R.string.alibaba_field_punctuation))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = alibabaItn, onCheckedChange = { alibabaItn = it })
                        Text(stringResource(R.string.alibaba_field_itn))
                    }
                }
                is GlmAsrBackend -> {
                    OutlinedTextField(
                        value = glmApiKey, onValueChange = { glmApiKey = it },
                        label = { Text(stringResource(R.string.glm_field_apikey)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = glmBaseUrl, onValueChange = { glmBaseUrl = it },
                        label = { Text(stringResource(R.string.glm_field_baseurl)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = glmHotwords, onValueChange = { glmHotwords = it },
                        label = { Text(stringResource(R.string.glm_field_hotwords)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                }
                is BaiduAsrBackend -> {
                    OutlinedTextField(
                        value = baiduUrl, onValueChange = { baiduUrl = it },
                        label = { Text(stringResource(R.string.baidu_field_url)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(BaiduAsrBackend.DEFAULT_URL))
                        toast(context, R.string.baidu_default_copied)
                    }) { Text(stringResource(R.string.baidu_copy_default)) }
                    OutlinedTextField(
                        value = baiduAppId, onValueChange = { baiduAppId = it },
                        label = { Text(stringResource(R.string.baidu_field_appid)) },
                        singleLine = true,
                        isError = !baiduAppIdValid,
                        supportingText = if (!baiduAppIdValid) {
                            { Text(stringResource(R.string.baidu_appid_invalid)) }
                        } else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = baiduAppKey, onValueChange = { baiduAppKey = it },
                        label = { Text(stringResource(R.string.baidu_field_appkey)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = baiduDevPid, onValueChange = { baiduDevPid = it },
                        label = { Text(stringResource(R.string.baidu_field_devpid)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(R.string.baidu_devpid_hint),
                        style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                    )
                }
            }

            OutlinedTextField(
                value = proxy, onValueChange = { proxy = it },
                label = { Text(stringResource(R.string.remote_field_proxy)) },
                singleLine = true,
                isError = !proxyValid,
                supportingText = if (!proxyValid) {
                    { Text(stringResource(R.string.voice_proxy_invalid)) }
                } else null,
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = stringResource(R.string.remote_test_hint),
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = {
                    if (!proxyValid) {
                        toast(context, R.string.voice_proxy_invalid)
                        return@OutlinedButton
                    }
                    if (!baiduAppIdValid) {
                        toast(context, R.string.baidu_appid_invalid)
                        return@OutlinedButton
                    }
                    val saved = buildSaved()
                    if (saved == null) {
                        toast(context, R.string.remote_required_missing)
                        return@OutlinedButton
                    }
                    onSave(saved)
                    scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
                }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.save)) }

                Button(onClick = {
                    if (!proxyValid) {
                        toast(context, R.string.voice_proxy_invalid)
                        return@Button
                    }
                    if (!baiduAppIdValid) {
                        toast(context, R.string.baidu_appid_invalid)
                        return@Button
                    }
                    val saved = buildSaved() ?: run {
                        toast(context, R.string.remote_required_missing); return@Button
                    }
                    startTest(saved)
                }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.remote_test)) }
            }

            TextButton(onClick = {
                onDelete(backend.id)
                scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
            }) { Text(stringResource(R.string.remote_delete)) }

            Spacer(Modifier.size(8.dp))
        }
    }
}

internal fun typeLabel(backend: RemoteBackend): String = when (backend) {
    is StreamingAsrServerBackend -> "streaming-asr-server"
    is TencentAsrV1Backend -> "tencent-asr-v1"
    is TencentAsrV2Backend -> "tencent-asr-v2"
    is AlibabaCloudAsrBackend -> "alibaba-asr"
    is BaiduAsrBackend -> "baidu-asr"
    is GlmAsrBackend -> "glm-asr"
}

@Composable
private fun stringResource(id: Int): String = androidx.compose.ui.res.stringResource(id)
