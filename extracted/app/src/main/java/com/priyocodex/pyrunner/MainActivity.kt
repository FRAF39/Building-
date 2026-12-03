package com.priyocodex.pyrunner

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity(), PythonRunnerListener, ConsoleUpdateObserver {

    private lateinit var rootLayout: LinearLayout
    private lateinit var tvActiveEntry: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var btnEnableFloatingWindow: Button
    private lateinit var updateBannerCard: LinearLayout
    private lateinit var tvUpdateMessage: TextView
    private lateinit var btnUpdateModules: Button
    private lateinit var scrollTerminal: ScrollView
    private lateinit var tvTerminalOutput: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnRestart: Button
    private lateinit var btnDeleteAccounts: android.widget.ImageButton
    private lateinit var etCommandInput: EditText
    private lateinit var btnSend: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private var pendingAutoScroll = false
    private var pendingUpdates: List<PackageUpdateInfo> = emptyList()
    private var isUpdatingPackages = false
    private var waitingForOverlayPermissionResult = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        waitingForOverlayPermissionResult = false
        if (Settings.canDrawOverlays(this)) {
            setFloatingEnabledPref(true)
        }
        syncFloatingWindowState()
    }

    private val autoDismissUpdateBanner = Runnable {
        updateBannerCard.visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ConsoleLogStore.init(applicationContext)

        bindViews()
        applyEdgeToEdgeInsets()
        setupControls()

        PythonBridge.addListener(this)
        ConsoleLogStore.addObserver(this)

        updateStatusUi(PythonBridge.currentStatus, PythonBridge.activeEntryName)
        syncFloatingWindowState()

        if (savedInstanceState == null && !PythonBridge.isScriptRunning()) {
            bootstrapRunnerAndCheckUpdates()
        }
    }

    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermissionResult && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermissionResult = false
            setFloatingEnabledPref(true)
        }
        updateStatusUi(PythonBridge.currentStatus, PythonBridge.activeEntryName)
        syncFloatingWindowState()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(autoDismissUpdateBanner)
        ConsoleLogStore.removeObserver(this)
        PythonBridge.removeListener(this)
        super.onDestroy()
    }

    private fun bindViews() {
        rootLayout = findViewById(R.id.rootLayout)
        tvActiveEntry = findViewById(R.id.tvActiveEntry)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        btnEnableFloatingWindow = findViewById(R.id.btnEnableFloatingWindow)
        updateBannerCard = findViewById(R.id.updateBannerCard)
        tvUpdateMessage = findViewById(R.id.tvUpdateMessage)
        btnUpdateModules = findViewById(R.id.btnUpdateModules)
        scrollTerminal = findViewById(R.id.scrollTerminal)
        tvTerminalOutput = findViewById(R.id.tvTerminalOutput)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        btnRestart = findViewById(R.id.btnRestart)
        btnDeleteAccounts = findViewById(R.id.btnDeleteAccounts)
        etCommandInput = findViewById(R.id.etCommandInput)
        btnSend = findViewById(R.id.btnSend)

        tvTerminalOutput.typeface = Typeface.MONOSPACE
        tvTerminalOutput.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (pendingAutoScroll && bottom != oldBottom) {
                pendingAutoScroll = false
                scrollTerminalToBottom()
            }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = rootLayout.paddingLeft
        val baseTop = rootLayout.paddingTop
        val baseRight = rootLayout.paddingRight
        val baseBottom = rootLayout.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupControls() {
        btnEnableFloatingWindow.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                waitingForOverlayPermissionResult = true
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            } else {
                val nextEnabled = !isFloatingEnabledPref()
                setFloatingEnabledPref(nextEnabled)
                syncFloatingWindowState()
            }
        }

        btnStart.setOnClickListener {
            if (!isUpdatingPackages) {
                PythonBridge.startScript(this)
            }
        }

        btnStop.setOnClickListener {
            PythonBridge.stopScript(this)
        }

        btnRestart.setOnClickListener {
            if (!isUpdatingPackages) {
                lifecycleScope.launch(Dispatchers.IO) {
                    PythonBridge.restartScript(this@MainActivity)
                }
            }
        }

        btnDeleteAccounts.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                PythonBridge.deleteAccountsJson(this@MainActivity)
            }
        }

        btnSend.setOnClickListener {
            submitCommandInput()
        }

        etCommandInput.setOnEditorActionListener { _, actionId, event ->
            val isSendAction = actionId == EditorInfo.IME_ACTION_SEND ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSendAction) {
                submitCommandInput()
                true
            } else {
                false
            }
        }

        btnUpdateModules.setOnClickListener {
            mainHandler.removeCallbacks(autoDismissUpdateBanner)
            updateBannerCard.visibility = View.GONE
            val updatesToApply = pendingUpdates
            if (updatesToApply.isNotEmpty() && !isUpdatingPackages) {
                applyModuleUpdates(updatesToApply)
            }
        }
    }

    private fun syncFloatingWindowState() {
        val hasPermission = Settings.canDrawOverlays(this)
        if (!hasPermission) {
            FloatingWindowService.stop(this)
            btnEnableFloatingWindow.text = getString(R.string.btn_enable_floating_window)
            btnEnableFloatingWindow.setBackgroundResource(R.drawable.bg_btn_restart)
            btnEnableFloatingWindow.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            return
        }

        val enabled = isFloatingEnabledPref()
        if (enabled) {
            FloatingWindowService.start(this)
            btnEnableFloatingWindow.text = getString(R.string.btn_floating_window_on)
            btnEnableFloatingWindow.setBackgroundResource(R.drawable.bg_btn_start)
            btnEnableFloatingWindow.setTextColor(
                ContextCompat.getColor(this, R.color.accent_emerald_light)
            )
        } else {
            FloatingWindowService.stop(this)
            btnEnableFloatingWindow.text = getString(R.string.btn_floating_window_off)
            btnEnableFloatingWindow.setBackgroundResource(R.drawable.bg_btn_stop)
            btnEnableFloatingWindow.setTextColor(
                ContextCompat.getColor(this, R.color.status_stopped_text)
            )
        }
    }

    private fun isFloatingEnabledPref(): Boolean {
        return prefs.getBoolean(KEY_FLOATING_ENABLED, true)
    }

    private fun setFloatingEnabledPref(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_FLOATING_ENABLED, enabled).apply()
    }

    private fun submitCommandInput() {
        val command = etCommandInput.text?.toString() ?: ""
        etCommandInput.setText("")
        val sent = PythonBridge.sendStdinInput(command)
        if (!sent) {
            ConsoleLogStore.enqueue(
                LogStream.SYSTEM,
                "[PRN_CODEX] Process is not running. Tap START first.\n"
            )
        }
    }

    private fun bootstrapRunnerAndCheckUpdates() {
        ConsoleLogStore.enqueue(LogStream.SYSTEM, "[PRN_CODEX] Initializing Python 3.11 runtime...\n")

        lifecycleScope.launch(Dispatchers.IO) {
            PythonBridge.syncAssetsToInternalStorage(this@MainActivity)
            val hasEntry = PythonBridge.refreshEntryState(this@MainActivity)

            if (hasEntry) {
                PythonBridge.startScript(this@MainActivity)
            } else {
                ConsoleLogStore.enqueue(
                    LogStream.STDERR,
                    "NO FILE — Add app.py and script files inside assets/scripts/ and repack the APK.\n"
                )
            }

            // Shortly after launch, check PyPI for compatible updates to the 7 pre-bundled modules
            delay(650L)
            val available = PyPackageUpdater.checkForCompatibleUpdates(this@MainActivity)
            if (available.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    showTimedUpdateBanner(available)
                }
            }
        }
    }

    private fun showTimedUpdateBanner(updates: List<PackageUpdateInfo>) {
        pendingUpdates = updates
        val names = updates.joinToString(", ") { "${it.packageName} (${it.latestVersion})" }
        tvUpdateMessage.text = getString(R.string.update_banner_format, names)
        updateBannerCard.visibility = View.VISIBLE

        mainHandler.removeCallbacks(autoDismissUpdateBanner)
        mainHandler.postDelayed(autoDismissUpdateBanner, UPDATE_BANNER_TIMEOUT_MS)
    }

    private fun applyModuleUpdates(updates: List<PackageUpdateInfo>) {
        isUpdatingPackages = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val wasRunning = PythonBridge.isScriptRunning()
                if (wasRunning) {
                    PythonBridge.stopScript(this@MainActivity)
                    delay(200L)
                }

                ConsoleLogStore.enqueue(
                    LogStream.SYSTEM,
                    "[UPDATE] Installing ${updates.size} compatible package(s)...\n"
                )
                PyPackageUpdater.installUpdates(this@MainActivity, updates)

                if (PythonBridge.hasEntryScript(this@MainActivity)) {
                    ConsoleLogStore.enqueue(LogStream.SYSTEM, "[PRN_CODEX] Running app.py...\n")
                    PythonBridge.startScript(this@MainActivity)
                }
            } finally {
                isUpdatingPackages = false
            }
        }
    }

    override fun onLog(stream: LogStream, text: String) {
        // Handled through ConsoleLogStore observer
    }

    override fun onStatusChanged(status: RunnerStatus, activeEntry: String) {
        runOnUiThread {
            updateStatusUi(status, activeEntry)
        }
    }

    override fun onConsoleUpdated(snapshot: CharSequence) {
        if (isFinishing || isDestroyed) return
        pendingAutoScroll = true
        tvTerminalOutput.setText(snapshot, TextView.BufferType.SPANNABLE)
        scrollTerminal.post {
            if (pendingAutoScroll) {
                pendingAutoScroll = false
                scrollTerminalToBottom()
            }
        }
    }

    private fun updateStatusUi(status: RunnerStatus, activeEntry: String) {
        tvActiveEntry.text = getString(R.string.entry_prefix, activeEntry)
        when (status) {
            RunnerStatus.RUNNING -> {
                tvStatusBadge.text = getString(R.string.status_running)
                tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_running)
                tvStatusBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.accent_emerald_light)
                )
                tvActiveEntry.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            RunnerStatus.STOPPED -> {
                tvStatusBadge.text = getString(R.string.status_stopped)
                tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_stopped)
                tvStatusBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.status_stopped_text)
                )
                tvActiveEntry.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            RunnerStatus.NO_FILE -> {
                tvStatusBadge.text = getString(R.string.status_no_file)
                tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_no_file)
                tvStatusBadge.setTextColor(
                    ContextCompat.getColor(this, R.color.status_no_file_text)
                )
                tvActiveEntry.setTextColor(
                    ContextCompat.getColor(this, R.color.status_no_file_text)
                )
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun scrollTerminalToBottom() {
        val child = scrollTerminal.getChildAt(0) ?: return
        val maxScrollY = (child.height + scrollTerminal.paddingTop +
            scrollTerminal.paddingBottom - scrollTerminal.height).coerceAtLeast(0)
        scrollTerminal.scrollTo(scrollTerminal.scrollX, maxScrollY)
    }

    companion object {
        private const val UPDATE_BANNER_TIMEOUT_MS = 3500L
        private const val PREFS_NAME = "priyo_codex_prefs"
        private const val KEY_FLOATING_ENABLED = "floating_window_enabled"
    }
}
