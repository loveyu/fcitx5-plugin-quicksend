package org.fcitx.fcitx5.android.plugin.quicksend

/**
 * 共享偏好文件名、键名与默认值。设置页与悬浮窗服务共用，
 * 避免键名/默认值分散在多处导致不一致。
 */
object QuickSendPrefs {

    const val FILE = "quicksend_prefs"

    /** 是否启用悬浮发送按钮 */
    const val OVERLAY_ENABLED = "overlay_enabled"

    /** 悬浮按钮上显示的文字（单个字符观感最佳），默认「发」 */
    const val BUTTON_TEXT = "button_text"
    const val BUTTON_TEXT_DEFAULT = "发"

    /** 悬浮按钮贴靠边：true=右侧，false=左侧 */
    const val OVERLAY_SNAP_RIGHT = "overlay_snap_right"

    /** 悬浮按钮在安全区内的纵向比例（0f..1f） */
    const val OVERLAY_Y_RATIO = "overlay_y_ratio"

    // 旧版像素/四象限坐标键（保留常量仅用于重置清理）
    const val OVERLAY_GRAVITY = "overlay_gravity"
    const val OVERLAY_X = "overlay_x"
    const val OVERLAY_Y = "overlay_y"

    /** 悬浮按钮背景色 (ARGB)，日间模式 */
    const val OVERLAY_BG_COLOR = "overlay_bg_color"

    /** 悬浮按钮文字色 (ARGB)，日间模式 */
    const val OVERLAY_TEXT_COLOR = "overlay_text_color"

    /** 悬浮按钮背景色 (ARGB)，夜间模式 */
    const val OVERLAY_BG_COLOR_NIGHT = "overlay_bg_color_night"

    /** 悬浮按钮文字色 (ARGB)，夜间模式 */
    const val OVERLAY_TEXT_COLOR_NIGHT = "overlay_text_color_night"

    /** 默认背景色 #E61976D2，默认文字色白色 */
    const val DEFAULT_BG_COLOR = 0xE61976D2.toInt()
    const val DEFAULT_TEXT_COLOR = 0xFFFFFFFF.toInt()

    // ===== 语音输入 =====

    /** 模型下载 base URL（默认 HuggingFace，可改镜像） */
    const val VOICE_MODEL_BASE_URL = "voice_model_base_url"

    /** 本地语音识别 .so 下载地址（构建期按当前版本/ABI 生成默认值，用户可改）。
     *  空串表示用默认值。与模型下载共用同一个代理（VOICE_PROXY_URI）。 */
    const val VOICE_NATIVE_LIB_URL = "voice_native_lib_url"

    /** 代理（单个 URI 字符串，如 http://127.0.0.1:7890、socks5://user:pass@host:1080；空=不用） */
    const val VOICE_PROXY_URI = "voice_proxy_uri"

    // 旧版多字段代理（仅用于迁移到 VOICE_PROXY_URI），新代码不再写入
    const val VOICE_PROXY_ENABLED_LEGACY = "voice_proxy_enabled"
    const val VOICE_PROXY_TYPE_LEGACY = "voice_proxy_type"
    const val VOICE_PROXY_HOST_LEGACY = "voice_proxy_host"
    const val VOICE_PROXY_PORT_LEGACY = "voice_proxy_port"
    const val VOICE_PROXY_USER_LEGACY = "voice_proxy_user"
    const val VOICE_PROXY_PASS_LEGACY = "voice_proxy_pass"

    /** 模型文件名（默认 zh 14M int8，可改以适配其它流式模型） */
    const val VOICE_NAME_ENCODER = "voice_name_encoder"
    const val VOICE_NAME_DECODER = "voice_name_decoder"
    const val VOICE_NAME_JOINER = "voice_name_joiner"
    const val VOICE_NAME_TOKENS = "voice_name_tokens"

    // ===== 识别参数 =====

    const val VOICE_DECODING_METHOD = "voice_decoding_method"
    const val VOICE_MAX_ACTIVE_PATHS = "voice_max_active_paths"
    const val VOICE_BLANK_PENALTY = "voice_blank_penalty"
    const val VOICE_ENDPOINT_SILENCE = "voice_endpoint_silence"
    const val VOICE_ENDPOINT_MAX_UTTER = "voice_endpoint_max_utter"
    const val VOICE_NUM_THREADS = "voice_num_threads"
    const val VOICE_PROVIDER = "voice_provider"

    /** 开启语音聆听时自动暂停后台音视频播放，完成/关闭后恢复。默认关闭。 */
    const val VOICE_AUTO_PAUSE_MEDIA = "voice_auto_pause_media"

    // ===== 远端 ASR =====

    /** 远端 ASR 后端列表（JSON 数组，[org.fcitx.fcitx5.android.plugin.quicksend.voice.remote.RemoteBackendStore]）。
     *  替代旧的 voice_remote_enabled/url/token 三个键（旧配置不保留、不迁移）。 */
    const val VOICE_REMOTE_BACKENDS = "voice_remote_backends"

    // ===== 调试日志 =====

    /** 是否开启 DEBUG 级日志（同时落盘 + logcat）。默认关闭，仅记录 WARN 及以上。 */
    const val LOG_DEBUG_ENABLED = "log_debug_enabled"
}
