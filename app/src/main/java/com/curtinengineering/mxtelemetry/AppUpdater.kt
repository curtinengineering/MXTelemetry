package com.curtinengineering.mxtelemetry

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    object UpToDate : UpdateState()
    data class UpdateAvailable(
        val version: String,
        val notes: String,
        val apkUrl: String
    ) : UpdateState()
    data class Downloading(val progressPct: Int) : UpdateState()
    data class ReadyToInstall(val apkFile: File) : UpdateState()
    data class Error(val message: String) : UpdateState()
}

object AppUpdater {
    private const val TAG = "MXTelemetry_Updater"

    var GITHUB_OWNER = "curtinengineering"
    var GITHUB_REPO = "MiataObdLogger"

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    fun resetState() {
        _updateState.value = UpdateState.Idle
    }

    /**
     * Normalizes and compares semver versions (e.g., "v1.0.1" vs "1.0.0").
     */
    fun isVersionNewer(latestVersion: String, currentVersion: String): Boolean {
        val l = latestVersion.removePrefix("v").removePrefix("V").trim().split(".")
        val c = currentVersion.removePrefix("v").removePrefix("V").trim().split(".")
        val maxLen = maxOf(l.size, c.size)
        for (i in 0 until maxLen) {
            val vL = l.getOrNull(i)?.toIntOrNull() ?: 0
            val vC = c.getOrNull(i)?.toIntOrNull() ?: 0
            if (vL > vC) return true
            if (vL < vC) return false
        }
        return false
    }

    suspend fun checkForUpdates(
        context: Context,
        isAutoCheck: Boolean = false,
        currentVersionName: String = BuildConfig.VERSION_NAME
    ) {
        withContext(Dispatchers.IO) {
            _updateState.value = UpdateState.Checking
            try {
                val urlStr = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
                val url = URL(urlStr)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "MXTelemetry-AppUpdater")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 8000
                conn.readTimeout = 8000

                if (conn.responseCode == 200) {
                    val bodyText = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(bodyText)

                    val tagName = json.optString("tag_name", "")
                    val releaseNotes = json.optString("body", "No changelog notes provided.")
                    val assets = json.optJSONArray("assets")

                    var apkDownloadUrl: String? = null
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true)) {
                                apkDownloadUrl = asset.optString("browser_download_url", "")
                                break
                            }
                        }
                    }

                    if (tagName.isNotEmpty() && isVersionNewer(tagName, currentVersionName)) {
                        val downloadUrl = apkDownloadUrl ?: "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/tag/$tagName"
                        _updateState.value = UpdateState.UpdateAvailable(
                            version = tagName,
                            notes = releaseNotes,
                            apkUrl = downloadUrl
                        )
                    } else {
                        if (!isAutoCheck) {
                            _updateState.value = UpdateState.UpToDate
                        } else {
                            _updateState.value = UpdateState.Idle
                        }
                    }
                } else {
                    if (!isAutoCheck) {
                        _updateState.value = UpdateState.Error("Server returned HTTP ${conn.responseCode}")
                    } else {
                        _updateState.value = UpdateState.Idle
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Check for updates failed: ${e.message}")
                if (!isAutoCheck) {
                    _updateState.value = UpdateState.Error(e.message ?: "Failed to check for updates")
                } else {
                    _updateState.value = UpdateState.Idle
                }
            }
        }
    }

    suspend fun downloadAndInstall(context: Context, apkUrl: String) {
        withContext(Dispatchers.IO) {
            _updateState.value = UpdateState.Downloading(0)
            try {
                val updatesDir = File(context.cacheDir, "updates")
                if (!updatesDir.exists()) {
                    updatesDir.mkdirs()
                }

                val apkFile = File(updatesDir, "MXTelemetry-update.apk")
                if (apkFile.exists()) {
                    apkFile.delete()
                }

                val url = URL(apkUrl)
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "MXTelemetry-AppUpdater")
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = true
                conn.connect()

                val totalSize = conn.contentLength
                var downloaded = 0

                val inStream: InputStream = conn.inputStream
                val outStream = FileOutputStream(apkFile)

                val buffer = ByteArray(8192)
                var bytesRead: Int
                var lastProgress = 0

                while (inStream.read(buffer).also { bytesRead = it } != -1) {
                    outStream.write(buffer, 0, bytesRead)
                    downloaded += bytesRead
                    if (totalSize > 0) {
                        val progress = ((downloaded.toLong() * 100) / totalSize).toInt()
                        if (progress != lastProgress) {
                            lastProgress = progress
                            _updateState.value = UpdateState.Downloading(progress)
                        }
                    }
                }

                outStream.flush()
                outStream.close()
                inStream.close()

                _updateState.value = UpdateState.ReadyToInstall(apkFile)

                withContext(Dispatchers.Main) {
                    installUpdate(context, apkFile)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Download failed: ${e.message}", e)
                _updateState.value = UpdateState.Error(e.message ?: "Download failed")
            }
        }
    }

    fun installUpdate(context: Context, apkFile: File) {
        if (!apkFile.exists()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!context.packageManager.canRequestPackageInstalls()) {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(settingsIntent)
                return
            }
        }

        val apkUri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(installIntent)
    }
}
