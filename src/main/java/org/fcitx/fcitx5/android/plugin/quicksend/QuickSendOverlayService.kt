package org.fcitx.fcitx5.android.plugin.quicksend

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.common.ipc.IInputWindowStateListener
import org.fcitx.fcitx5.android.common.ipc.IQuickSendService
import org.fcitx.fcitx5.android.plugin.quicksend.data.QuickSendManager
import org.fcitx.fcitx5.android.plugin.quicksend.data.db.QuickSendEntry
import org.fcitx.fcitx5.android.plugin.quicksend.ui.SegmentFormatter

/**
 * 悬浮窗触发：仅在输入法软键盘弹出时显示一个边缘小按钮，点击展开快捷发送列表；
 * 输入法收起时自动隐藏按钮与列表。
 *
 * 可见性来源：本服务自行绑定主项目 [IQuickSendService] 并注册
 * [IInputWindowStateListener]，由主项目在 `onWindowShown/onWindowHidden` 时回调，
 * 因此不依赖轮询、也无需常驻按钮。
 *
 * 列表数据来自本进程 [QuickSendManager]；选中条目后通过 [QuickSendExecutor]
 * 跨进程调用主项目完成实际发送。需 SYSTEM_ALERT_WINDOW 权限
 * （[android.provider.Settings.canDrawOverlays]）。
 */
class QuickSendOverlayService : android.app.Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fcitxAppId get() = BuildConfig.FCITX_APP_ID

    private var windowManager: WindowManager? = null
    private var buttonView: View? = null
    private var listPopup: View? = null
    private var adapter: ArrayAdapter<QuickSendEntry>? = null
    private var collectJob: Job? = null

    private var snapRight = OverlayPosition.DEFAULT_SNAP_RIGHT
    private var yRatio = OverlayPosition.DEFAULT_Y_RATIO
    private var positionLoaded = false

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartLayoutX = 0
    private var dragStartLayoutY = 0
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var isDragging = false
    private var snapAnimator: ValueAnimator? = null
    private val localBinder = Binder()

    private var remoteService: IQuickSendService? = null
    @Volatile private var registered = false
    private var isBound = false
    @Volatile private var destroyed = false
    private var reconnectAttempts = 0
    private var reconnectRunnable: Runnable? = null

    private val prefs by lazy { getSharedPreferences(QuickSendPrefs.FILE, MODE_PRIVATE) }

    private val colorKeys = setOf(
        QuickSendPrefs.OVERLAY_BG_COLOR,
        QuickSendPrefs.OVERLAY_TEXT_COLOR,
        QuickSendPrefs.OVERLAY_BG_COLOR_NIGHT,
        QuickSendPrefs.OVERLAY_TEXT_COLOR_NIGHT
    )
    private val positionKeys = setOf(
        QuickSendPrefs.OVERLAY_SNAP_RIGHT,
        QuickSendPrefs.OVERLAY_Y_RATIO
    )

    private val prefsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when {
            key in colorKeys -> {
                mainHandler.post {
                    if (destroyed) return@post
                    (buttonView as? TextView)?.let { applyButtonColors(it) }
                }
            }
            key == QuickSendPrefs.BUTTON_TEXT -> {
                mainHandler.post {
                    if (destroyed) return@post
                    val btn = buttonView as? TextView ?: return@post
                    btn.text = prefs.getString(
                        QuickSendPrefs.BUTTON_TEXT,
                        QuickSendPrefs.BUTTON_TEXT_DEFAULT
                    )
                    btn.post { if (!destroyed) repositionButton(btn) }
                }
            }
            key in positionKeys -> {
                mainHandler.post {
                    if (destroyed || isDragging) return@post
                    val newSnapRight = prefs.getBoolean(QuickSendPrefs.OVERLAY_SNAP_RIGHT, OverlayPosition.DEFAULT_SNAP_RIGHT)
                    val newYRatio = prefs.getFloat(QuickSendPrefs.OVERLAY_Y_RATIO, OverlayPosition.DEFAULT_Y_RATIO)
                    if (positionLoaded && newSnapRight == snapRight && newYRatio == yRatio) return@post
                    snapRight = newSnapRight
                    yRatio = newYRatio.coerceIn(0f, 1f)
                    positionLoaded = true
                    buttonView?.let { repositionButton(it) }
                }
            }
        }
    }

    private fun isNightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun resolveButtonColors(): Pair<Int, Int> {
        val isNight = isNightMode()
        val bgKey = if (isNight) QuickSendPrefs.OVERLAY_BG_COLOR_NIGHT else QuickSendPrefs.OVERLAY_BG_COLOR
        val textKey = if (isNight) QuickSendPrefs.OVERLAY_TEXT_COLOR_NIGHT else QuickSendPrefs.OVERLAY_TEXT_COLOR
        val bg = prefs.getInt(bgKey, QuickSendPrefs.DEFAULT_BG_COLOR)
        val text = prefs.getInt(textKey, QuickSendPrefs.DEFAULT_TEXT_COLOR)
        return bg to text
    }

    private fun applyButtonColors(btn: TextView, dragging: Boolean = isDragging) {
        val (bg, text) = resolveButtonColors()
        btn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bg)
            val size = dp(48)
            setSize(size, size)
            if (dragging) {
                setStroke(dp(2), Color.argb(200, 255, 255, 255))
            }
        }
        btn.setTextColor(text)
    }

    /** 由主项目回调（binder 线程），转发到主线程操作窗口视图。 */
    private val listener = object : IInputWindowStateListener.Stub() {
        override fun onInputWindowShown() {
            mainHandler.post { showButton() }
        }

        override fun onInputWindowHidden() {
            mainHandler.post {
                hideList()
                hideButton()
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            cancelReconnect()
            reconnectAttempts = 0
            val s = IQuickSendService.Stub.asInterface(service)
            remoteService = s
            scope.launch(Dispatchers.IO) {
                val ok = runCatching { s.registerInputWindowStateListener(listener) }.isSuccess
                mainHandler.post {
                    if (destroyed || remoteService !== s) return@post
                    if (ok) {
                        registered = true
                    } else {
                        AppLog.w(TAG, "registerInputWindowStateListener failed, reconnecting")
                        handleDeadBinding()
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            registered = false
            remoteService = null
            mainHandler.post {
                hideList()
                hideButton()
            }
        }

        override fun onBindingDied(name: ComponentName) {
            AppLog.w(TAG, "Binding died for QuickSendService, reconnecting")
            handleDeadBinding()
        }

        override fun onNullBinding(name: ComponentName) {
            AppLog.w(TAG, "Null binding for QuickSendService")
            handleDeadBinding()
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        if (!isBound && !destroyed) {
            bindRemote()
        }
        return localBinder
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        prefs.registerOnSharedPreferenceChangeListener(prefsChangeListener)
        bindRemote()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null && !OverlayRestarter.isOverlayActiveConfig(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!isBound && !destroyed) {
            bindRemote()
        }
        // 保持 Service 常驻以维持输入法状态监听；按钮本身由 listener 回调按需显隐。
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hideList()
        buttonView?.let { btn ->
            if (btn.isAttachedToWindow) {
                applyButtonColors(btn as TextView)
                repositionButton(btn)
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        cancelReconnect()
        cancelSnapAnimation()
        removeAll()
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefsChangeListener) }
        val serviceToUnregister = if (registered) remoteService else null
        registered = false
        if (serviceToUnregister != null) {
            // 避免主线程阻塞在可能卡顿的跨进程 Binder 上
            Thread({
                runCatching { serviceToUnregister.unregisterInputWindowStateListener(listener) }
            }, "qs-overlay-unreg").apply { isDaemon = true; start() }
        }
        unbindRemote()
        scope.cancel()
        super.onDestroy()
    }

    private fun bindRemote() {
        if (isBound || destroyed) return
        cancelReconnect()
        try {
            val ok = bindService(
                Intent("$fcitxAppId.quicksend.IPC").setPackage(fcitxAppId),
                connection,
                Context.BIND_AUTO_CREATE
            )
            if (ok) {
                isBound = true
            } else {
                runCatching { unbindService(connection) }
                AppLog.w(TAG, "bindService returned false")
                handleDeadBinding()
            }
        } catch (e: SecurityException) {
            runCatching { unbindService(connection) }
            AppLog.e(TAG, "bindService denied", e)
        }
    }

    private fun unbindRemote() {
        remoteService = null
        if (isBound) {
            runCatching { unbindService(connection) }
            isBound = false
        }
    }

    private fun handleDeadBinding() {
        registered = false
        unbindRemote()
        mainHandler.post {
            hideList()
            hideButton()
        }
        if (destroyed) return
        val idx = reconnectAttempts.coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)
        val delayMs = RECONNECT_DELAYS_MS[idx]
        reconnectAttempts++
        cancelReconnect()
        val task = Runnable {
            reconnectRunnable = null
            if (!destroyed) bindRemote()
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun safeUpdateViewLayout(view: View, lp: WindowManager.LayoutParams) {
        if (!view.isAttachedToWindow) return
        runCatching { windowManager?.updateViewLayout(view, lp) }
    }

    private fun showButton() {
        if (destroyed || buttonView != null) return
        val wm = windowManager ?: return
        if (!positionLoaded) loadPosition()

        val btn = TextView(this).apply {
            text = prefs.getString(QuickSendPrefs.BUTTON_TEXT, QuickSendPrefs.BUTTON_TEXT_DEFAULT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minWidth = dp(48)
            minHeight = dp(48)
            val p = dp(10)
            setPadding(p, p, p, p)
        }
        applyButtonColors(btn)
        btn.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val diameter = maxOf(btn.measuredWidth, btn.measuredHeight, dp(48))
        val (initX, initY) = OverlayPosition.resolvePosition(
            bounds = getSafeBounds(),
            btnW = diameter,
            btnH = diameter,
            marginPx = dp(EDGE_MARGIN_DP),
            snapRight = snapRight,
            yRatio = yRatio
        )

        val lp = createOverlayLayoutParams(
            width = diameter,
            height = diameter,
            x = initX,
            y = initY
        )
        btn.setOnTouchListener { view, event -> onButtonTouch(view, event) }
        val added = runCatching { wm.addView(btn, lp) }
            .onFailure { AppLog.w(TAG, "addView(button) failed: ${it.message}") }
            .isSuccess
        if (!added) return
        buttonView = btn

        collectJob = scope.launch {
            QuickSendManager.items.collect { list ->
                adapter?.apply { clear(); addAll(list); notifyDataSetChanged() }
            }
        }
    }

    private fun hideButton() {
        cancelSnapAnimation()
        isDragging = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        buttonView?.let { runCatching { windowManager?.removeView(it) } }
        buttonView = null
        collectJob?.cancel()
        collectJob = null
    }

    private fun loadPosition() {
        positionLoaded = true
        snapRight = prefs.getBoolean(QuickSendPrefs.OVERLAY_SNAP_RIGHT, OverlayPosition.DEFAULT_SNAP_RIGHT)
        yRatio = prefs.getFloat(QuickSendPrefs.OVERLAY_Y_RATIO, OverlayPosition.DEFAULT_Y_RATIO).coerceIn(0f, 1f)
    }

    private fun savePosition() {
        prefs.edit()
            .putBoolean(QuickSendPrefs.OVERLAY_SNAP_RIGHT, snapRight)
            .putFloat(QuickSendPrefs.OVERLAY_Y_RATIO, yRatio)
            .apply()
    }

    @SuppressLint("RtlHardcoded")
    private fun createOverlayLayoutParams(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        extraFlags: Int = 0
    ): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                extraFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 必须使用物理 Gravity.LEFT（而非受 RTL 反转的 Gravity.START），与 rawX / WindowMetrics 物理坐标一致
            gravity = Gravity.LEFT or Gravity.TOP
            this.x = x
            this.y = y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 统一使用屏幕物理坐标系（与 WindowMetrics.bounds / rawX / rawY 完全一致），
                // 避免系统自动叠加状态栏偏移造成拖动瞬移；安全区边界由 getSafeBounds() 精确约束。
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

    private fun getSafeBounds(): OverlayPosition.SafeBounds {
        val wm = windowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return OverlayPosition.SafeBounds(
                left = insets.left,
                top = insets.top,
                right = b.width() - insets.right,
                bottom = b.height() - insets.bottom
            )
        }
        val d = resources.displayMetrics
        val statusBarH = resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }
            ?.let { resources.getDimensionPixelSize(it) } ?: 0
        return OverlayPosition.SafeBounds(
            left = 0,
            top = statusBarH,
            right = d.widthPixels,
            bottom = d.heightPixels
        )
    }

    @SuppressLint("RtlHardcoded")
    private fun repositionButton(btn: View) {
        if (!btn.isAttachedToWindow) return
        cancelSnapAnimation()
        val lp = btn.layoutParams as WindowManager.LayoutParams
        btn.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val diameter = maxOf(btn.measuredWidth, btn.measuredHeight, dp(48))
        val (x, y) = OverlayPosition.resolvePosition(
            bounds = getSafeBounds(),
            btnW = diameter,
            btnH = diameter,
            marginPx = dp(EDGE_MARGIN_DP),
            snapRight = snapRight,
            yRatio = yRatio
        )
        lp.width = diameter
        lp.height = diameter
        lp.gravity = Gravity.LEFT or Gravity.TOP
        lp.x = x
        lp.y = y
        safeUpdateViewLayout(btn, lp)
    }

    private fun onButtonTouch(view: View, event: MotionEvent): Boolean {
        val lp = view.layoutParams as WindowManager.LayoutParams
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelSnapAnimation()
                activePointerId = event.getPointerId(0)
                dragStartRawX = event.rawX
                dragStartRawY = event.rawY
                dragStartLayoutX = lp.x
                dragStartLayoutY = lp.y
                isDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID ||
                    event.findPointerIndex(activePointerId) < 0
                ) return true
                val dx = event.rawX - dragStartRawX
                val dy = event.rawY - dragStartRawY
                if (!isDragging) {
                    val slop = maxOf(ViewConfiguration.get(this).scaledTouchSlop, dp(DRAG_SLOP_DP))
                    if (dx * dx + dy * dy < slop * slop) return true
                    isDragging = true
                    if (listPopup != null) hideList()
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    (view as? TextView)?.let { applyButtonColors(it, dragging = true) }
                    view.animate().alpha(0.86f).setDuration(90L).start()
                }
                val btnW = view.width.takeIf { it > 0 } ?: dp(48)
                val btnH = view.height.takeIf { it > 0 } ?: dp(48)
                val (nx, ny) = OverlayPosition.clampDrag(
                    bounds = getSafeBounds(),
                    btnW = btnW,
                    btnH = btnH,
                    rawX = dragStartLayoutX + dx.toInt(),
                    rawY = dragStartLayoutY + dy.toInt()
                )
                lp.x = nx
                lp.y = ny
                safeUpdateViewLayout(view, lp)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                if (pointerId == activePointerId) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (isDragging) finishDragAndSnap(view)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (isDragging) {
                    finishDragAndSnap(view)
                } else {
                    if (listPopup != null) hideList() else showList()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (isDragging) {
                    finishDragAndSnap(view)
                }
                return true
            }
        }
        return false
    }

    private fun finishDragAndSnap(view: View) {
        isDragging = false
        (view as? TextView)?.let { applyButtonColors(it, dragging = false) }
        view.animate().alpha(1f).setDuration(140L).start()
        val lp = view.layoutParams as WindowManager.LayoutParams
        val btnW = view.width.takeIf { it > 0 } ?: dp(48)
        val btnH = view.height.takeIf { it > 0 } ?: dp(48)
        val target = OverlayPosition.snapResult(
            bounds = getSafeBounds(),
            btnW = btnW,
            btnH = btnH,
            marginPx = dp(EDGE_MARGIN_DP),
            currentX = lp.x,
            currentY = lp.y
        )
        snapRight = target.snapRight
        yRatio = target.yRatio
        savePosition()
        animateButtonTo(view, lp.x, lp.y, target.targetX, target.targetY)
    }

    private fun animateButtonTo(view: View, fromX: Int, fromY: Int, toX: Int, toY: Int) {
        cancelSnapAnimation()
        if (fromX == toX && fromY == toY) return
        val lp = view.layoutParams as WindowManager.LayoutParams
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SNAP_ANIM_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (!view.isAttachedToWindow) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val f = anim.animatedValue as Float
                lp.x = fromX + ((toX - fromX) * f).toInt()
                lp.y = fromY + ((toY - fromY) * f).toInt()
                safeUpdateViewLayout(view, lp)
            }
            start()
        }
    }

    private fun cancelSnapAnimation() {
        snapAnimator?.cancel()
        snapAnimator = null
    }

    private fun showList() {
        if (destroyed || listPopup != null) return
        val wm = windowManager ?: return
        val items = QuickSendManager.items.value
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.empty_list, Toast.LENGTH_SHORT).show()
            return
        }
        val safe = getSafeBounds()
        val margin = dp(EDGE_MARGIN_DP)
        val availW = (safe.right - safe.left - margin * 2).coerceAtLeast(dp(160))
        val availH = (safe.bottom - safe.top - margin * 2).coerceAtLeast(dp(120))
        val popupW = minOf(dp(280), availW)
        val maxPopupH = minOf(dp(420), availH)
        val maxListH = (maxPopupH - dp(56)).coerceAtLeast(dp(72))

        val lv = object : ListView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxListH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, capped)
            }
        }.apply {
            divider = ColorDrawable(resolveColor(R.color.qs_overlay_divider))
            dividerHeight = dp(1)
            setPadding(dp(6), dp(4), dp(6), dp(8))
        }
        val ad = object : ArrayAdapter<QuickSendEntry>(
            this@QuickSendOverlayService,
            android.R.layout.simple_list_item_1,
            items.toMutableList()
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                getItem(position)?.let { tv.text = SegmentFormatter.displayLabel(context, it) }
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                tv.setTextColor(resolveColor(R.color.qs_text_primary))
                return tv
            }
        }
        adapter = ad
        lv.adapter = ad
        lv.setOnItemClickListener { _, _, position, _ ->
            ad.getItem(position)?.let { sendEntry(it) }
        }

        val title = TextView(this).apply {
            text = getString(R.string.overlay_list_title)
            setTextColor(resolveColor(R.color.qs_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(resolveColor(R.color.qs_overlay_close))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(12), dp(6), dp(10), dp(6))
            contentDescription = getString(R.string.overlay_close)
            setOnClickListener { hideList() }
        }
        val settingsBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            contentDescription = getString(R.string.overlay_open_settings)
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(this@QuickSendOverlayService, PluginActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
                hideList()
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(2), dp(6))
            addView(
                title,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT).apply { weight = 1f }
            )
            addView(settingsBtn)
            addView(closeBtn)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(resolveColor(R.color.qs_surface))
                cornerRadius = dp(12).toFloat()
                setStroke(1, resolveColor(R.color.qs_divider))
            }
            elevation = dp(6).toFloat()
            addView(header)
            addView(
                View(this@QuickSendOverlayService).apply { setBackgroundColor(resolveColor(R.color.qs_overlay_divider)) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            )
            addView(
                lv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            // 点击列表外部空白区自动收起浮窗
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    hideList()
                    true
                } else {
                    false
                }
            }
        }

        val btnLp = buttonView?.layoutParams as? WindowManager.LayoutParams
        val btnW = buttonView?.width?.takeIf { it > 0 } ?: dp(48)
        val btnH = buttonView?.height?.takeIf { it > 0 } ?: dp(48)
        val btnX = btnLp?.x ?: safe.left
        val btnY = btnLp?.y ?: safe.top
        val btnCenterX = btnX + btnW / 2
        val btnCenterY = btnY + btnH / 2

        val estimatedPopupH = minOf(maxPopupH, dp(56) + items.size * dp(44) + dp(12))
        val isLeftSide = btnCenterX < (safe.left + safe.right) / 2

        val minPopupX = safe.left + margin
        val maxPopupX = (safe.right - margin - popupW).coerceAtLeast(minPopupX)
        val px = if (isLeftSide) {
            (btnX + btnW + margin).coerceIn(minPopupX, maxPopupX)
        } else {
            (btnX - margin - popupW).coerceIn(minPopupX, maxPopupX)
        }
        val minPopupY = safe.top + margin
        val maxPopupY = (safe.bottom - margin - estimatedPopupH).coerceAtLeast(minPopupY)
        val py = (btnCenterY - estimatedPopupH / 2).coerceIn(minPopupY, maxPopupY)

        val popupLp = createOverlayLayoutParams(
            width = popupW,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            x = px,
            y = py,
            extraFlags = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        )
        val added = runCatching { wm.addView(container, popupLp) }
            .onFailure { AppLog.w(TAG, "addView(listPopup) failed: ${it.message}") }
            .isSuccess
        if (!added) {
            adapter = null
            return
        }
        listPopup = container
    }

    private fun hideList() {
        listPopup?.let { runCatching { windowManager?.removeView(it) } }
        listPopup = null
        adapter = null
    }

    private fun sendEntry(entry: QuickSendEntry) {
        // 用悬浮窗自身已建立的连接发送，不依赖输入法主动绑定插件 MainService
        // （更新插件后输入法未重连时，RemoteServiceHolder 可能为空，但本连接仍可用）。
        val remote = remoteService
        scope.launch {
            val ok = withContext(Dispatchers.IO) { QuickSendExecutor.execute(entry, remote) }
            if (!ok) {
                Toast.makeText(applicationContext, R.string.send_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        hideList()
    }

    private fun removeAll() {
        hideList()
        hideButton()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 解析语义颜色：随系统深色模式取 values/values-night 对应值。悬浮窗虽是 Service
     *  上下文，但其资源配置同样反映当前 uiMode，故可正确切换日夜。 */
    private fun resolveColor(id: Int): Int = ContextCompat.getColor(this, id)

    companion object {
        private const val TAG = "QuickSendOverlayService"
        private const val DRAG_SLOP_DP = 10
        private const val EDGE_MARGIN_DP = 6
        private const val SNAP_ANIM_DURATION_MS = 180L
        private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)
        const val ACTION_HIDE = "org.fcitx.fcitx5.android.plugin.quicksend.HIDE"
    }
}

/**
 * 悬浮按钮安全区坐标与边缘吸附的纯计算逻辑，便于单元测试与横竖屏一致还原。
 */
internal object OverlayPosition {
    const val DEFAULT_SNAP_RIGHT = true
    const val DEFAULT_Y_RATIO = 0.58f

    data class SafeBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
    data class SnapTarget(val snapRight: Boolean, val targetX: Int, val targetY: Int, val yRatio: Float)

    fun clampDrag(bounds: SafeBounds, btnW: Int, btnH: Int, rawX: Int, rawY: Int): Pair<Int, Int> {
        val minX = bounds.left
        val maxX = (bounds.right - btnW).coerceAtLeast(minX)
        val minY = bounds.top
        val maxY = (bounds.bottom - btnH).coerceAtLeast(minY)
        return rawX.coerceIn(minX, maxX) to rawY.coerceIn(minY, maxY)
    }

    fun resolvePosition(
        bounds: SafeBounds,
        btnW: Int,
        btnH: Int,
        marginPx: Int,
        snapRight: Boolean,
        yRatio: Float
    ): Pair<Int, Int> {
        val minX = bounds.left + marginPx
        val maxX = (bounds.right - marginPx - btnW).coerceAtLeast(minX)
        val minY = bounds.top + marginPx
        val maxY = (bounds.bottom - marginPx - btnH).coerceAtLeast(minY)
        val x = if (snapRight) maxX else minX
        val y = minY + ((maxY - minY) * yRatio.coerceIn(0f, 1f)).toInt()
        return x to y
    }

    fun snapResult(
        bounds: SafeBounds,
        btnW: Int,
        btnH: Int,
        marginPx: Int,
        currentX: Int,
        currentY: Int
    ): SnapTarget {
        val centerX = currentX + btnW / 2
        val midX = (bounds.left + bounds.right) / 2
        val snapRight = centerX >= midX
        val minX = bounds.left + marginPx
        val maxX = (bounds.right - marginPx - btnW).coerceAtLeast(minX)
        val minY = bounds.top + marginPx
        val maxY = (bounds.bottom - marginPx - btnH).coerceAtLeast(minY)
        val targetX = if (snapRight) maxX else minX
        val targetY = currentY.coerceIn(minY, maxY)
        val ratio = if (maxY > minY) {
            ((targetY - minY).toFloat() / (maxY - minY)).coerceIn(0f, 1f)
        } else {
            DEFAULT_Y_RATIO
        }
        return SnapTarget(snapRight = snapRight, targetX = targetX, targetY = targetY, yRatio = ratio)
    }
}
