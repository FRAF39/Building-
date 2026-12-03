package com.priyocodex.pyrunner

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class RunnerStatus {
    RUNNING,
    STOPPED,
    NO_FILE
}

enum class LogStream {
    STDOUT,
    STDERR,
    SYSTEM
}

interface PythonRunnerListener {
    fun onLog(stream: LogStream, text: String)
    fun onStatusChanged(status: RunnerStatus, activeEntry: String)
}

object PythonBridge {

    private const val ASSETS_SCRIPTS_DIR = "scripts"
    private const val ENTRY_SCRIPT_NAME = "app.py"
    private const val ACCOUNTS_FILE_NAME = "accounts.json"
    private const val UPDATES_DIR_NAME = "py_updates"

    private val isRunning = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val runGeneration = AtomicLong(0L)
    private val stdinQueue = LinkedBlockingQueue<String>()

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var currentPythonThreadId: Long = -1L

    private val listeners = java.util.concurrent.CopyOnWriteArraySet<PythonRunnerListener>()

    @Volatile
    var currentStatus: RunnerStatus = RunnerStatus.STOPPED
        private set

    @Volatile
    var activeEntryName: String = ENTRY_SCRIPT_NAME
        private set

    fun setListener(runnerListener: PythonRunnerListener?) {
        listeners.clear()
        if (runnerListener != null) {
            listeners.add(runnerListener)
        }
    }

    fun addListener(runnerListener: PythonRunnerListener) {
        listeners.add(runnerListener)
    }

    fun removeListener(runnerListener: PythonRunnerListener) {
        listeners.remove(runnerListener)
    }

    fun getScriptsDir(context: Context): File {
        return File(context.filesDir, ASSETS_SCRIPTS_DIR)
    }

    fun getUpdatesDir(context: Context): File {
        return File(context.filesDir, UPDATES_DIR_NAME)
    }

    fun ensurePythonStarted(context: Context) {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
    }

    /**
     * Recursively copies files and subfolders from assets/scripts/ into context.filesDir/scripts/,
     * ignoring .gitkeep and __pycache__. Never overwrites context.filesDir/scripts/accounts.json
     * unless assets/scripts/ itself explicitly contains accounts.json.
     */
    fun syncAssetsToInternalStorage(context: Context): Boolean {
        val targetDir = getScriptsDir(context)
        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }
        return try {
            copyAssetTree(context, ASSETS_SCRIPTS_DIR, targetDir)
            true
        } catch (e: Exception) {
            emitLog(LogStream.STDERR, "[SYNC ERROR] ${e.message ?: "Failed to sync assets"}\n")
            false
        }
    }

    private fun copyAssetTree(context: Context, assetPath: String, destDir: File) {
        val assetManager = context.assets
        val entries = assetManager.list(assetPath) ?: return

        for (entry in entries) {
            if (entry == ".gitkeep" || entry == "__pycache__") continue

            val childAssetPath = "$assetPath/$entry"
            val destFile = File(destDir, entry)
            val subEntries = assetManager.list(childAssetPath)

            if (!subEntries.isNullOrEmpty()) {
                if (!destFile.exists()) {
                    destFile.mkdirs()
                }
                copyAssetTree(context, childAssetPath, destFile)
            } else {
                try {
                    assetManager.open(childAssetPath).use { input ->
                        destFile.parentFile?.mkdirs()
                        destFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                } catch (_: IOException) {
                    // Empty directory in assets
                    if (!destFile.exists()) {
                        destFile.mkdirs()
                    }
                }
            }
        }
    }

    fun hasEntryScript(context: Context): Boolean {
        val appPy = File(getScriptsDir(context), ENTRY_SCRIPT_NAME)
        return appPy.exists() && appPy.isFile
    }

    fun refreshEntryState(context: Context): Boolean {
        val exists = hasEntryScript(context)
        if (!exists) {
            activeEntryName = "NO FILE"
            updateStatus(RunnerStatus.NO_FILE)
        } else {
            activeEntryName = ENTRY_SCRIPT_NAME
            if (!isRunning.get()) {
                updateStatus(RunnerStatus.STOPPED)
            }
        }
        return exists
    }

    fun startScript(context: Context) {
        if (isRunning.get()) {
            emitLog(LogStream.SYSTEM, "[PRN_CODEX] Script is already running.\n")
            return
        }

        val appContext = context.applicationContext
        if (!hasEntryScript(appContext)) {
            activeEntryName = "NO FILE"
            updateStatus(RunnerStatus.NO_FILE)
            emitLog(
                LogStream.STDERR,
                "NO FILE — Add app.py and script files inside assets/scripts/ and repack the APK.\n"
            )
            return
        }

        stopRequested.set(false)
        stdinQueue.clear()
        currentPythonThreadId = -1L

        val generation = runGeneration.incrementAndGet()
        isRunning.set(true)
        activeEntryName = ENTRY_SCRIPT_NAME
        updateStatus(RunnerStatus.RUNNING)

        val scriptsPath = getScriptsDir(appContext).absolutePath
        val entryPath = File(getScriptsDir(appContext), ENTRY_SCRIPT_NAME).absolutePath
        val updatesPath = getUpdatesDir(appContext).absolutePath

        val thread = Thread({
            try {
                ensurePythonStarted(appContext)
                val py = Python.getInstance()
                val callback = BridgeCallback(generation)

                val bootstrap = """
                    import os
                    import sys
                    import runpy
                    import threading

                    os.environ["PYTHONUNBUFFERED"] = "1"

                    class _PriyoStdout:
                        encoding = "utf-8"
                        def __init__(self, cb, is_err=False):
                            self._cb = cb
                            self._is_err = is_err
                        def write(self, data):
                            if data is None:
                                return 0
                            text = str(data)
                            if text:
                                if self._is_err:
                                    self._cb.onStderr(text)
                                else:
                                    self._cb.onStdout(text)
                            return len(text)
                        def flush(self):
                            pass
                        def isatty(self):
                            return True
                        def fileno(self):
                            return 2 if self._is_err else 1

                    class _PriyoStdin:
                        encoding = "utf-8"
                        def __init__(self, cb):
                            self._cb = cb
                        def readline(self, size=-1):
                            line = self._cb.readLineBlocking()
                            if line is None:
                                raise KeyboardInterrupt("Execution stopped by user")
                            if size is not None and size >= 0:
                                return line[:size]
                            return line
                        def read(self, size=-1):
                            return self.readline(size)
                        def isatty(self):
                            return True

                    def _priyo_execute(scripts_dir, entry_file, updates_dir, cb):
                        old_out, old_err, old_in = sys.stdout, sys.stderr, sys.stdin
                        sys.stdout = _PriyoStdout(cb, is_err=False)
                        sys.stderr = _PriyoStdout(cb, is_err=True)
                        sys.stdin = _PriyoStdin(cb)
                        cb.onThreadId(threading.get_ident())
                        try:
                            if updates_dir and os.path.isdir(updates_dir):
                                if updates_dir in sys.path:
                                    sys.path.remove(updates_dir)
                                sys.path.insert(0, updates_dir)
                            if scripts_dir in sys.path:
                                sys.path.remove(scripts_dir)
                            sys.path.insert(0, scripts_dir)
                            os.chdir(scripts_dir)
                            runpy.run_path(entry_file, run_name="__main__")
                        finally:
                            sys.stdout = old_out
                            sys.stderr = old_err
                            sys.stdin = old_in
                """.trimIndent()

                val globals = py.getModule("builtins").callAttr("dict")
                py.getModule("builtins").callAttr("exec", bootstrap, globals)
                val execFn: PyObject? = globals.callAttr("get", "_priyo_execute")
                execFn?.call(scriptsPath, entryPath, updatesPath, callback)

                if (generation == runGeneration.get() && !stopRequested.get()) {
                    emitLog(LogStream.SYSTEM, "\n[PRN_CODEX] Process exited normally.\n")
                }
            } catch (t: Throwable) {
                if (generation == runGeneration.get()) {
                    val msg = t.message ?: t.javaClass.simpleName
                    if (stopRequested.get() || msg.contains("KeyboardInterrupt")) {
                        emitLog(LogStream.SYSTEM, "\n[PRN_CODEX] Process stopped by user.\n")
                    } else {
                        emitLog(LogStream.STDERR, "\n[ERROR] $msg\n")
                    }
                }
            } finally {
                if (generation == runGeneration.get()) {
                    isRunning.set(false)
                    currentPythonThreadId = -1L
                    workerThread = null
                    refreshEntryState(appContext)
                }
            }
        }, "PriyoPythonRunner-$generation")

        workerThread = thread
        thread.start()
    }

    fun stopScript(context: Context) {
        if (!isRunning.get()) {
            refreshEntryState(context.applicationContext)
            emitLog(LogStream.SYSTEM, "[PRN_CODEX] No active process to stop.\n")
            return
        }

        stopRequested.set(true)
        stdinQueue.offer("__PRIYO_STOP_SENTINEL__")

        val pyTid = currentPythonThreadId
        if (pyTid > 0L) {
            Thread {
                try {
                    if (Python.isStarted()) {
                        val py = Python.getInstance()
                        val stopCode = """
                            import ctypes
                            try:
                                res = ctypes.pythonapi.PyThreadState_SetAsyncExc(
                                    ctypes.c_ulong($pyTid),
                                    ctypes.py_object(KeyboardInterrupt)
                                )
                                if res > 1:
                                    ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong($pyTid), None)
                            except Exception:
                                pass
                        """.trimIndent()
                        py.getModule("builtins").callAttr("exec", stopCode)
                    }
                } catch (_: Throwable) {
                }
            }.start()
        }

        workerThread?.interrupt()
        isRunning.set(false)
        currentPythonThreadId = -1L
        runGeneration.incrementAndGet()
        updateStatus(if (hasEntryScript(context.applicationContext)) RunnerStatus.STOPPED else RunnerStatus.NO_FILE)
        emitLog(LogStream.SYSTEM, "\n[PRN_CODEX] Execution stopped.\n")
    }

    fun restartScript(context: Context) {
        val appContext = context.applicationContext
        if (isRunning.get()) {
            stopScript(appContext)
        }
        emitLog(LogStream.SYSTEM, "[PRN_CODEX] Re-syncing assets/scripts/...\n")
        syncAssetsToInternalStorage(appContext)
        if (hasEntryScript(appContext)) {
            emitLog(LogStream.SYSTEM, "[PRN_CODEX] Launching app.py...\n")
            startScript(appContext)
        } else {
            activeEntryName = "NO FILE"
            updateStatus(RunnerStatus.NO_FILE)
            emitLog(
                LogStream.STDERR,
                "NO FILE — Add app.py and script files inside assets/scripts/ and repack the APK.\n"
            )
        }
    }

    fun sendStdinInput(command: String): Boolean {
        if (!isRunning.get()) {
            return false
        }
        emitLog(LogStream.SYSTEM, "> $command\n")
        stdinQueue.offer("$command\n")
        return true
    }

    fun deleteAccountsJson(context: Context): Boolean {
        var deletedAny = false
        val targets = linkedSetOf(
            File(getScriptsDir(context), ACCOUNTS_FILE_NAME),
            File(context.filesDir, ACCOUNTS_FILE_NAME)
        )

        getScriptsDir(context).takeIf { it.exists() }?.walkTopDown()?.forEach { file ->
            if (file.isFile && file.name == ACCOUNTS_FILE_NAME) {
                targets.add(file)
            }
        }

        for (file in targets) {
            if (file.exists() && file.delete()) {
                deletedAny = true
            }
        }

        if (deletedAny) {
            emitLog(LogStream.SYSTEM, "[PRN_CODEX] Deleted accounts.json\n")
        } else {
            emitLog(LogStream.SYSTEM, "[PRN_CODEX] accounts.json not found\n")
        }
        return deletedAny
    }

    fun isScriptRunning(): Boolean = isRunning.get()

    private fun updateStatus(status: RunnerStatus) {
        currentStatus = status
        for (l in listeners) {
            l.onStatusChanged(status, activeEntryName)
        }
    }

    fun emitLog(stream: LogStream, text: String) {
        ConsoleLogStore.enqueue(stream, text)
        for (l in listeners) {
            l.onLog(stream, text)
        }
    }

    @Suppress("unused")
    class BridgeCallback(private val generation: Long) {
        fun onThreadId(tid: Long) {
            if (generation == runGeneration.get()) {
                currentPythonThreadId = tid
            }
        }

        fun onStdout(text: String) {
            if (generation == runGeneration.get() && !stopRequested.get()) {
                emitLog(LogStream.STDOUT, text)
            }
        }

        fun onStderr(text: String) {
            if (generation == runGeneration.get() && !stopRequested.get()) {
                emitLog(LogStream.STDERR, text)
            }
        }

        fun readLineBlocking(): String? {
            while (generation == runGeneration.get() && !stopRequested.get()) {
                try {
                    val line = stdinQueue.poll(250, TimeUnit.MILLISECONDS)
                    if (line != null) {
                        if (line == "__PRIYO_STOP_SENTINEL__") {
                            return null
                        }
                        return line
                    }
                } catch (_: InterruptedException) {
                    return null
                }
            }
            return null
        }
    }
}
