package com.extdesk.remote.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.extdesk.remote.BuildConfig
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.power.InternalDisplayPowerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

enum class UpdateStage {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    INSTALLING,
    SUCCESS,
    ERROR
}

data class UpdateUiState(
    val stage: UpdateStage = UpdateStage.IDLE,
    val message: String = "",
    val release: ReleaseInfo? = null,
    val downloadProgress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val downloadedFile: File? = null,
    val useMirrorProxy: Boolean = false
)

/**
 * In-app GitHub Releases update checker + downloader + Shizuku password-free silent installer.
 */
object AppUpdateManager {

    private const val TAG = "Updater"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/dtdzsf/extdesk-remote/releases/latest"
    private const val MIRROR_PREFIX = "https://gh-proxy.com/"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    fun setUseMirrorProxy(enabled: Boolean) {
        _state.value = _state.value.copy(useMirrorProxy = enabled)
    }

    /**
     * Compares two semantic version strings (ignoring leading 'v' and suffixes like '-debug').
     * Returns > 0 if [remote] is newer than [current], 0 if equal, < 0 if older.
     */
    fun compareVersions(remote: String, current: String): Int {
        fun parse(v: String): List<Int> = v
            .trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }

        val a = parse(remote)
        val b = parse(current)
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    suspend fun checkForUpdate(): ReleaseInfo? = withContext(Dispatchers.IO) {
        _state.value = _state.value.copy(
            stage = UpdateStage.CHECKING,
            message = "正在检查 GitHub 最新版本..."
        )
        try {
            val req = Request.Builder()
                .url(LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ExtDesk-Remote/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = "检查更新失败 (HTTP ${resp.code})"
                    DiagLogger.w(TAG, msg)
                    _state.value = _state.value.copy(stage = UpdateStage.ERROR, message = msg)
                    return@withContext null
                }
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "").trim()
                val title = json.optString("name", tag).ifBlank { tag }
                val notes = json.optString("body", "").trim()
                val htmlUrl = json.optString("html_url", "https://github.com/dtdzsf/extdesk-remote/releases")
                val assets = json.optJSONArray("assets")

                var apkName = ""
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val name = a.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkName = name
                            apkUrl = a.optString("browser_download_url", "")
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }

                if (tag.isBlank() || apkUrl.isBlank()) {
                    _state.value = _state.value.copy(
                        stage = UpdateStage.ERROR,
                        message = "最新 Release ($tag) 暂未找到 APK 安装包"
                    )
                    return@withContext null
                }

                val info = ReleaseInfo(
                    tagName = tag,
                    title = title,
                    notes = notes,
                    htmlUrl = htmlUrl,
                    apkName = apkName,
                    apkDownloadUrl = apkUrl,
                    apkSizeBytes = apkSize
                )

                val cmp = compareVersions(tag, BuildConfig.VERSION_NAME)
                if (cmp > 0) {
                    DiagLogger.i(TAG, "New release available: $tag (current=${BuildConfig.VERSION_NAME})")
                    _state.value = _state.value.copy(
                        stage = UpdateStage.AVAILABLE,
                        release = info,
                        message = "发现新版本 $tag（当前 v${BuildConfig.VERSION_NAME}），支持 Shizuku 免密码静默升级！"
                    )
                } else {
                    DiagLogger.i(TAG, "Already up to date: latest=$tag, current=${BuildConfig.VERSION_NAME}")
                    _state.value = _state.value.copy(
                        stage = UpdateStage.UP_TO_DATE,
                        release = info,
                        message = "当前已是最新版本 v${BuildConfig.VERSION_NAME}（最新 $tag）"
                    )
                }
                info
            }
        } catch (t: Throwable) {
            val msg = "检查更新网络异常: ${t.message}"
            DiagLogger.w(TAG, msg)
            _state.value = _state.value.copy(stage = UpdateStage.ERROR, message = msg)
            null
        }
    }

    suspend fun downloadAndInstall(
        context: Context,
        release: ReleaseInfo,
        preferShizukuSilent: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val url = if (_state.value.useMirrorProxy && release.apkDownloadUrl.startsWith("https://github.com/")) {
            MIRROR_PREFIX + release.apkDownloadUrl
        } else {
            release.apkDownloadUrl
        }

        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean stale APKs first
        updatesDir.listFiles()?.forEach { if (it.name.endsWith(".apk")) it.delete() }
        val outFile = File(updatesDir, release.apkName.ifBlank { "extdesk-update.apk" })

        _state.value = _state.value.copy(
            stage = UpdateStage.DOWNLOADING,
            downloadProgress = 0f,
            downloadedBytes = 0L,
            totalBytes = release.apkSizeBytes,
            downloadedFile = null,
            message = "正在下载 ${release.apkName}..."
        )
        DiagLogger.i(TAG, "Downloading APK from $url -> ${outFile.absolutePath}")

        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "ExtDesk-Remote/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw RuntimeException("下载失败 (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw RuntimeException("下载响应体为空")
                val total = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
                var downloaded = 0L
                var lastEmitMs = 0L

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 120L) {
                                lastEmitMs = now
                                val frac = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                _state.value = _state.value.copy(
                                    downloadProgress = frac,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                    message = "下载中 ${"%.1f".format(downloaded / 1048576f)} / ${"%.1f".format(total / 1048576f)} MB (${(frac * 100).toInt()}%)"
                                )
                            }
                        }
                        fos.flush()
                    }
                }
                _state.value = _state.value.copy(
                    downloadProgress = 1f,
                    downloadedBytes = downloaded,
                    totalBytes = total,
                    downloadedFile = outFile
                )
            }
        } catch (t: Throwable) {
            outFile.delete()
            val msg = "下载失败: ${t.message}（可尝试开启「GitHub 国内加速镜像」后重试）"
            DiagLogger.e(TAG, msg, t)
            _state.value = _state.value.copy(stage = UpdateStage.ERROR, message = msg)
            return@withContext
        }

        // Install step: prefer Shizuku silent install (zero popup, zero ColorOS password!)
        val shizukuBound = InternalDisplayPowerController.state.value.shizukuServiceBound
        if (preferShizukuSilent && shizukuBound) {
            _state.value = _state.value.copy(
                stage = UpdateStage.INSTALLING,
                message = "下载完成，正在通过 Shizuku 免密码静默安装并自动重启..."
            )
            val res = InternalDisplayPowerController.installApkViaShizuku(outFile)
            if (res.isSuccess) {
                _state.value = _state.value.copy(
                    stage = UpdateStage.SUCCESS,
                    message = "静默安装完成！应用即将自动重启到最新版本。"
                )
            } else {
                val err = res.exceptionOrNull()?.message.orEmpty()
                val friendly = if (err.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true)) {
                    "签名不一致（旧调试版 → 正式 Release 签名）：请先手动卸载旧版后安装一次，之后即可永久免密码静默升级！"
                } else {
                    "Shizuku 静默安装失败: $err（可点下方「系统安装器」兜底安装）"
                }
                _state.value = _state.value.copy(stage = UpdateStage.ERROR, message = friendly)
            }
        } else {
            _state.value = _state.value.copy(
                stage = UpdateStage.INSTALLING,
                message = "下载完成，正在调起系统安装器（授权 Shizuku 后可免密码静默升级）..."
            )
            launchSystemInstaller(context, outFile)
        }
    }

    fun launchSystemInstaller(context: Context, apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "launchSystemInstaller failed", t)
            _state.value = _state.value.copy(
                stage = UpdateStage.ERROR,
                message = "调起系统安装器失败: ${t.message}"
            )
        }
    }
}
