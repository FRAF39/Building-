package com.priyocodex.pyrunner

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.chaquo.python.Python
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class PackageUpdateInfo(
    val packageName: String,
    val installedVersion: String,
    val latestVersion: String,
    val wheelUrl: String
)

object PyPackageUpdater {

    val MONITORED_PACKAGES = listOf(
        "aiohttp",
        "pycryptodome",
        "httpx",
        "protobuf-decoder",
        "google-play-scraper",
        "protobuf",
        "requests"
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Checks installed versions in Chaquopy (including any previously installed updates in py_updates)
     * against PyPI JSON metadata. Returns only updates that have a newer version AND provide a
     * pure-Python wheel (*-none-any.whl) compatible with Python 3.11 on Android.
     */
    fun checkForCompatibleUpdates(context: Context): List<PackageUpdateInfo> {
        if (!isNetworkAvailable(context)) {
            return emptyList()
        }

        val installedVersions = getInstalledVersions(context)
        if (installedVersions.isEmpty()) {
            return emptyList()
        }

        val updates = mutableListOf<PackageUpdateInfo>()
        for (pkg in MONITORED_PACKAGES) {
            val currentVersion = installedVersions[pkg] ?: continue
            val update = fetchLatestCompatibleWheel(pkg, currentVersion)
            if (update != null) {
                updates.add(update)
            }
        }
        return updates
    }

    private fun getInstalledVersions(context: Context): Map<String, String> {
        val result = mutableMapOf<String, String>()
        try {
            PythonBridge.ensurePythonStarted(context)
            val py = Python.getInstance()
            val updatesDir = PythonBridge.getUpdatesDir(context).absolutePath
            val packagesCsv = MONITORED_PACKAGES.joinToString(",")
            val escapedUpdatesDir = updatesDir.replace("\\", "\\\\")
            val script = """
                import importlib.metadata as md
                import os, sys, json
                ud = "$escapedUpdatesDir"
                if os.path.isdir(ud) and ud not in sys.path:
                    sys.path.insert(0, ud)
                out = {}
                for name in "$packagesCsv".split(","):
                    try:
                        out[name] = md.version(name)
                    except Exception:
                        pass
                _priyo_versions_json = json.dumps(out)
            """.trimIndent()
            val globals = py.getModule("builtins").callAttr("dict")
            py.getModule("builtins").callAttr("exec", script, globals)
            val jsonStr = globals.callAttr("get", "_priyo_versions_json")?.toString() ?: return result
            val json = JSONObject(jsonStr)
            for (pkg in MONITORED_PACKAGES) {
                if (json.has(pkg)) {
                    result[pkg] = json.getString(pkg)
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    private fun fetchLatestCompatibleWheel(
        packageName: String,
        installedVersion: String
    ): PackageUpdateInfo? {
        return try {
            val request = Request.Builder()
                .url("https://pypi.org/pypi/$packageName/json")
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val root = JSONObject(body)
                val info = root.optJSONObject("info") ?: return null
                val latestVersion = info.optString("version", "")
                if (latestVersion.isBlank()) return null
                if (isPreRelease(latestVersion)) return null
                if (compareVersions(latestVersion, installedVersion) <= 0) return null

                val requiresPython = info.optString("requires_python", "")
                if (!isPython311Compatible(requiresPython)) return null

                val urls = root.optJSONArray("urls") ?: return null
                for (i in 0 until urls.length()) {
                    val item = urls.getJSONObject(i)
                    val packageType = item.optString("packagetype", "")
                    val filename = item.optString("filename", "")
                    val url = item.optString("url", "")
                    if (packageType == "bdist_wheel" &&
                        filename.endsWith("-none-any.whl") &&
                        url.startsWith("https://")
                    ) {
                        return PackageUpdateInfo(
                            packageName = packageName,
                            installedVersion = installedVersion,
                            latestVersion = latestVersion,
                            wheelUrl = url
                        )
                    }
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Downloads and extracts compatible wheel(s) into a staging directory first,
     * validates Python importability, and promotes into context.filesDir/py_updates/.
     * Safely rolls back and falls back to pre-bundled packages on any error.
     */
    fun installUpdates(context: Context, updates: List<PackageUpdateInfo>): Boolean {
        val updatesDir = PythonBridge.getUpdatesDir(context)
        val stagingDir = File(context.filesDir, "py_updates_staging")
        val backupDir = File(context.filesDir, "py_updates_backup")

        return try {
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            // Preserve any existing updated packages in staging first
            if (updatesDir.exists()) {
                updatesDir.copyRecursively(stagingDir, overwrite = true)
            }

            for (pkg in updates) {
                PythonBridge.emitLog(
                    LogStream.SYSTEM,
                    "[UPDATE] Downloading ${pkg.packageName} ${pkg.installedVersion} -> ${pkg.latestVersion}...\n"
                )
                val request = Request.Builder().url(pkg.wheelUrl).build()
                downloadClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code} for ${pkg.packageName}")
                    }
                    val stream = response.body?.byteStream()
                        ?: throw IllegalStateException("Empty body for ${pkg.packageName}")
                    ZipInputStream(stream).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            val name = entry.name
                            if (!entry.isDirectory && !name.contains("..")) {
                                val outFile = File(stagingDir, name)
                                if (outFile.canonicalPath.startsWith(stagingDir.canonicalPath)) {
                                    outFile.parentFile?.mkdirs()
                                    outFile.outputStream().use { out ->
                                        zip.copyTo(out)
                                    }
                                }
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
                PythonBridge.emitLog(
                    LogStream.SYSTEM,
                    "[UPDATE] Installed ${pkg.packageName} ${pkg.latestVersion}\n"
                )
            }

            // Swap staging -> live py_updates atomically with backup rollback
            backupDir.deleteRecursively()
            if (updatesDir.exists()) {
                updatesDir.renameTo(backupDir)
            }
            if (!stagingDir.renameTo(updatesDir)) {
                if (backupDir.exists()) {
                    backupDir.renameTo(updatesDir)
                }
                throw IllegalStateException("Failed to activate updated packages directory")
            }

            if (!verifyUpdatedModules(context, updates)) {
                updatesDir.deleteRecursively()
                if (backupDir.exists()) {
                    backupDir.renameTo(updatesDir)
                }
                throw IllegalStateException("Verification failed; restored pre-bundled packages")
            }

            backupDir.deleteRecursively()
            true
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            PythonBridge.emitLog(
                LogStream.STDERR,
                "[UPDATE FALLBACK] ${t.message ?: "Update failed"} — using pre-bundled packages.\n"
            )
            false
        }
    }

    private fun verifyUpdatedModules(context: Context, updates: List<PackageUpdateInfo>): Boolean {
        return try {
            PythonBridge.ensurePythonStarted(context)
            val py = Python.getInstance()
            val updatesPath = PythonBridge.getUpdatesDir(context).absolutePath.replace("\\", "\\\\")
            val importNames = updates.map { pkgToImportName(it.packageName) }
            val importsCsv = importNames.joinToString(",")
            val checkScript = """
                import importlib, sys
                ud = "$updatesPath"
                if ud in sys.path:
                    sys.path.remove(ud)
                sys.path.insert(0, ud)
                for mod_name in "$importsCsv".split(","):
                    if mod_name in sys.modules:
                        del sys.modules[mod_name]
                    importlib.import_module(mod_name)
            """.trimIndent()
            py.getModule("builtins").callAttr("exec", checkScript)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pkgToImportName(pkg: String): String {
        return when (pkg) {
            "pycryptodome" -> "Crypto"
            "protobuf-decoder" -> "protobuf_decoder"
            "google-play-scraper" -> "google_play_scraper"
            "protobuf" -> "google.protobuf"
            else -> pkg.replace('-', '_')
        }
    }

    private fun isPreRelease(version: String): Boolean {
        val lower = version.lowercase()
        return lower.contains("a") || lower.contains("b") ||
            lower.contains("rc") || lower.contains("dev")
    }

    private fun isPython311Compatible(requiresPython: String): Boolean {
        if (requiresPython.isBlank()) return true
        // Basic safety checks for common ">=3.12" / "<3.11" constraints
        val cleaned = requiresPython.replace(" ", "")
        val parts = cleaned.split(",")
        for (spec in parts) {
            if (spec.startsWith(">=")) {
                val minVer = spec.removePrefix(">=")
                if (compareVersions("3.11.9", minVer) < 0) return false
            } else if (spec.startsWith(">")) {
                val minVer = spec.removePrefix(">")
                if (compareVersions("3.11.9", minVer) <= 0) return false
            } else if (spec.startsWith("<=")) {
                val maxVer = spec.removePrefix("<=")
                if (compareVersions("3.11.0", maxVer) > 0) return false
            } else if (spec.startsWith("<")) {
                val maxVer = spec.removePrefix("<")
                if (compareVersions("3.11.0", maxVer) >= 0) return false
            }
        }
        return true
    }

    private fun compareVersions(v1: String, v2: String): Int {
        val p1 = v1.split(".").map { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val p2 = v2.split(".").map { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val maxLen = maxOf(p1.size, p2.size)
        for (i in 0 until maxLen) {
            val a = p1.getOrElse(i) { 0 }
            val b = p2.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}
