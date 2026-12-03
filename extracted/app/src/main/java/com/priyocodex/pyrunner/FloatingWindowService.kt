package com.priyocodex.pyrunner

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.abs

class FloatingWindowService : Service(), PythonRunnerListener, ConsoleUpdateObserver {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var inputMethodManager: InputMethodManager
    private var touchSlop = 12

    private var bubbleView: View? = null
    private var bubbleSymbol: TextView? = null
    private var panelView: View? = null
    private var panelStatusBadge: TextView? = null
    private var btnPowerToggle: Button? = null
    private var scrollFloatingLogs: ScrollView? = null
    private var tvFloatingLogs: TextView? = null
    private var etFloatingCommand: EditText? = null
    private var btnFloatingSend: Button? = null

    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var isOverlayAttached = false
    private var isPanelExpanded = false
    private var isPanelInputFocused = false
    private var pendingPanelAutoScroll = false

    private var bubbleX = 0
    private var bubbleY = 0
    private var panelX = 0
    private var panelY = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ConsoleLogStore.init(applicationContext)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        inputMethodManager = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        startAsForeground()
        PythonBridge.addListener(this)
        ConsoleLogStore.addObserver(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_FLOATING) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        ensureOverlayAttached()
        updateStatusUi(PythonBridge.currentStatus)
        updateLogsUi(ConsoleLogStore.getSnapshot())
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        detachOverlay()
        if (PythonBridge.isScriptRunning()) {
            PythonBridge.stopScript(applicationContext)
        }
        stopSelfCleanly()
    }

    override fun onDestroy() {
        ConsoleLogStore.removeObserver(this)
        PythonBridge.removeListener(this)
        detachOverlay()
        super.onDestroy()
    }

    private fun stopSelfCleanly() {
        detachOverlay()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.floating_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(getString(R.string.floating_notif_title))
            .setContentText(getString(R.string.floating_notif_text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun ensureOverlayAttached() {
        if (isOverlayAttached || !Settings.canDrawOverlays(this)) return

        val inflater = LayoutInflater.from(this)
        val bubble = inflater.inflate(R.layout.layout_floating_bubble, null)
        val panel = inflater.inflate(R.layout.layout_floating_panel, null)

        bubbleView = bubble
        bubbleSymbol = bubble.findViewById(R.id.tvFloatingBubbleSymbol)

        panelView = panel
        val panelHeader = panel.findViewById<View>(R.id.floatingPanelHeader)
        panelStatusBadge = panel.findViewById(R.id.tvFloatingStatusBadge)
        btnPowerToggle = panel.findViewById(R.id.btnFloatingPowerToggle)
        val btnClose = panel.findViewById<View>(R.id.btnCloseFloatingPanel)
        scrollFloatingLogs = panel.findViewById(R.id.scrollFloatingLogs)
        tvFloatingLogs = panel.findViewById(R.id.tvFloatingLogs)
        etFloatingCommand = panel.findViewById(R.id.etFloatingCommand)
        btnFloatingSend = panel.findViewById(R.id.btnFloatingSend)

        val bounds = getScreenBounds()
        bubbleX = (bounds.first - dp(68)).coerceAtLeast(dp(12))
        bubbleY = dp(140).coerceAtMost((bounds.second - dp(80)).coerceAtLeast(dp(24)))
        panelX = ((bounds.first - dp(320)) / 2).coerceAtLeast(dp(8))
        panelY = dp(100)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val bParams = WindowManager.LayoutParams(
            dp(52),
            dp(52),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bubbleX
            y = bubbleY
        }

        val pParams = WindowManager.LayoutParams(
            dp(320),
            dp(300),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = panelX
            y = panelY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        bubbleParams = bParams
        panelParams = pParams

        tvFloatingLogs?.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (pendingPanelAutoScroll && bottom != oldBottom) {
                pendingPanelAutoScroll = false
                scrollPanelToBottom()
            }
        }

        setupTouchAndControls(bubble, panel, panelHeader, btnClose)

        bubble.visibility = if (isPanelExpanded) View.GONE else View.VISIBLE
        panel.visibility = if (isPanelExpanded) View.VISIBLE else View.GONE

        windowManager.addView(bubble, bParams)
        windowManager.addView(panel, pParams)
        isOverlayAttached = true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchAndControls(
        bubble: View,
        panel: View,
        panelHeader: View,
        btnClose: View
    ) {
        bubble.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var dragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = bubbleX
                        startY = bubbleY
                        dragging = false
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            val bounds = getScreenBounds()
                            val maxX = (bounds.first - dp(52)).coerceAtLeast(0)
                            val maxY = (bounds.second - dp(52)).coerceAtLeast(0)
                            bubbleX = (startX + dx).coerceIn(0, maxX)
                            bubbleY = (startY + dy).coerceIn(0, maxY)
                            bubbleParams?.let { params ->
                                params.x = bubbleX
                                params.y = bubbleY
                                if (bubble.isAttachedToWindow) {
                                    windowManager.updateViewLayout(bubble, params)
                                }
                            }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!dragging) {
                            togglePanel(expand = true)
                        }
                        return true
                    }
                }
                return false
            }
        })

        panelHeader.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = panelX
                        startY = panelY
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        val bounds = getScreenBounds()
                        val maxX = (bounds.first - dp(320)).coerceAtLeast(0)
                        val maxY = (bounds.second - dp(300)).coerceAtLeast(0)
                        panelX = (startX + dx).coerceIn(0, maxX)
                        panelY = (startY + dy).coerceIn(0, maxY)
                        panelParams?.let { params ->
                            params.x = panelX
                            params.y = panelY
                            if (panel.isAttachedToWindow) {
                                windowManager.updateViewLayout(panel, params)
                            }
                        }
                        return true
                    }
                }
                return false
            }
        })

        panel.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && isPanelInputFocused) {
                setPanelKeyboardFocus(false)
            }
            false
        }

        btnClose.setOnClickListener {
            setPanelKeyboardFocus(false)
            togglePanel(expand = false)
        }

        btnPowerToggle?.setOnClickListener {
            if (PythonBridge.isScriptRunning()) {
                PythonBridge.stopScript(applicationContext)
            } else {
                PythonBridge.startScript(applicationContext)
            }
        }

        etFloatingCommand?.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                setPanelKeyboardFocus(true)
                view.post {
                    view.requestFocus()
                    inputMethodManager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            false
        }

        etFloatingCommand?.setOnEditorActionListener { _, actionId, event ->
            val isSend = actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSend) {
                submitFloatingCommand()
                true
            } else {
                false
            }
        }

        btnFloatingSend?.setOnClickListener {
            submitFloatingCommand()
        }
    }

    private fun submitFloatingCommand() {
        val input = etFloatingCommand ?: return
        val cmd = input.text?.toString() ?: ""
        input.setText("")
        val sent = PythonBridge.sendStdinInput(cmd)
        if (!sent) {
            PythonBridge.emitLog(
                LogStream.SYSTEM,
                "[PRN_CODEX] Process is not running. Tap ON first.\n"
            )
        }
        setPanelKeyboardFocus(false)
    }

    private fun setPanelKeyboardFocus(focusable: Boolean) {
        val panel = panelView ?: return
        val params = panelParams ?: return
        if (isPanelInputFocused == focusable) return
        isPanelInputFocused = focusable

        if (focusable) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            etFloatingCommand?.let { edit ->
                edit.clearFocus()
                inputMethodManager.hideSoftInputFromWindow(edit.windowToken, 0)
            }
        }
        if (panel.isAttachedToWindow) {
            windowManager.updateViewLayout(panel, params)
        }
    }

    private fun togglePanel(expand: Boolean) {
        isPanelExpanded = expand
        val bubble = bubbleView ?: return
        val panel = panelView ?: return
        if (expand) {
            val bounds = getScreenBounds()
            val maxX = (bounds.first - dp(320) - dp(8)).coerceAtLeast(dp(8))
            val maxY = (bounds.second - dp(300) - dp(16)).coerceAtLeast(dp(24))
            panelX = bubbleX.coerceIn(dp(8), maxX)
            panelY = bubbleY.coerceIn(dp(24), maxY)
            panelParams?.let { params ->
                params.x = panelX
                params.y = panelY
                if (panel.isAttachedToWindow) {
                    windowManager.updateViewLayout(panel, params)
                }
            }
            bubble.visibility = View.GONE
            panel.visibility = View.VISIBLE
            updateStatusUi(PythonBridge.currentStatus)
            updateLogsUi(ConsoleLogStore.getSnapshot())
        } else {
            setPanelKeyboardFocus(false)
            panel.visibility = View.GONE
            bubble.visibility = View.VISIBLE
        }
    }

    private fun detachOverlay() {
        if (!isOverlayAttached) return
        try {
            bubbleView?.let { if (it.isAttachedToWindow) windowManager.removeViewImmediate(it) }
        } catch (_: Throwable) {
        }
        try {
            panelView?.let { if (it.isAttachedToWindow) windowManager.removeViewImmediate(it) }
        } catch (_: Throwable) {
        }
        bubbleView = null
        panelView = null
        isOverlayAttached = false
        isPanelInputFocused = false
    }

    override fun onLog(stream: LogStream, text: String) {
        // Handled through ConsoleLogStore observer
    }

    override fun onStatusChanged(status: RunnerStatus, activeEntry: String) {
        mainHandler.post {
            updateStatusUi(status)
        }
    }

    override fun onConsoleUpdated(snapshot: CharSequence) {
        mainHandler.post {
            updateLogsUi(snapshot)
        }
    }

    private fun updateStatusUi(status: RunnerStatus) {
        when (status) {
            RunnerStatus.RUNNING -> {
                bubbleView?.setBackgroundResource(R.drawable.bg_floating_bubble_running)
                bubbleSymbol?.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald_light))
                panelStatusBadge?.text = getString(R.string.status_running)
                panelStatusBadge?.setBackgroundResource(R.drawable.bg_badge_running)
                panelStatusBadge?.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald_light))

                btnPowerToggle?.text = getString(R.string.floating_power_on)
                btnPowerToggle?.setBackgroundResource(R.drawable.bg_btn_start)
                btnPowerToggle?.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald_light))
            }

            RunnerStatus.STOPPED -> {
                bubbleView?.setBackgroundResource(R.drawable.bg_floating_bubble_stopped)
                bubbleSymbol?.setTextColor(ContextCompat.getColor(this, R.color.status_stopped_text))
                panelStatusBadge?.text = getString(R.string.status_stopped)
                panelStatusBadge?.setBackgroundResource(R.drawable.bg_badge_stopped)
                panelStatusBadge?.setTextColor(ContextCompat.getColor(this, R.color.status_stopped_text))

                btnPowerToggle?.text = getString(R.string.floating_power_off)
                btnPowerToggle?.setBackgroundResource(R.drawable.bg_btn_stop)
                btnPowerToggle?.setTextColor(ContextCompat.getColor(this, R.color.status_stopped_text))
            }

            RunnerStatus.NO_FILE -> {
                bubbleView?.setBackgroundResource(R.drawable.bg_floating_bubble_no_file)
                bubbleSymbol?.setTextColor(ContextCompat.getColor(this, R.color.status_no_file_text))
                panelStatusBadge?.text = getString(R.string.status_no_file)
                panelStatusBadge?.setBackgroundResource(R.drawable.bg_badge_no_file)
                panelStatusBadge?.setTextColor(ContextCompat.getColor(this, R.color.status_no_file_text))

                btnPowerToggle?.text = getString(R.string.floating_power_off)
                btnPowerToggle?.setBackgroundResource(R.drawable.bg_btn_stop)
                btnPowerToggle?.setTextColor(ContextCompat.getColor(this, R.color.status_stopped_text))
            }
        }
    }

    private fun updateLogsUi(snapshot: CharSequence) {
        if (!isPanelExpanded) return
        val logTv = tvFloatingLogs ?: return
        pendingPanelAutoScroll = true
        if (snapshot.isEmpty()) {
            logTv.text = getString(R.string.floating_empty_logs)
        } else {
            logTv.setText(snapshot, TextView.BufferType.SPANNABLE)
        }
        scrollFloatingLogs?.post {
            if (pendingPanelAutoScroll) {
                pendingPanelAutoScroll = false
                scrollPanelToBottom()
            }
        }
    }

    private fun scrollPanelToBottom() {
        val scroll = scrollFloatingLogs ?: return
        val child = scroll.getChildAt(0) ?: return
        val maxScrollY = (child.height + scroll.paddingTop + scroll.paddingBottom - scroll.height)
            .coerceAtLeast(0)
        scroll.scrollTo(scroll.scrollX, maxScrollY)
    }

    private fun getScreenBounds(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val CHANNEL_ID = "priyo_codex_floating_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP_FLOATING = "com.priyocodex.pyrunner.ACTION_STOP_FLOATING"

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, FloatingWindowService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingWindowService::class.java))
        }
    }
}
