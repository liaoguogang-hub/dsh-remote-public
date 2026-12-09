package com.dsh.remote.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** What the update row is showing right now. */
sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data class UpToDate(val latest: String) : UpdateState()
    data class Available(val release: ReleaseInfo) : UpdateState()
    data class Downloading(val release: ReleaseInfo, val received: Long, val total: Long) : UpdateState() {
        val progress: Float
            get() = if (total > 0) (received.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    data class ReadyToInstall(val release: ReleaseInfo, val apk: File) : UpdateState()
    data class Failed(val message: String) : UpdateState()
}


/**
 * Checks GitHub Releases, downloads an APK, verifies it, and hands it to the system installer.
 *
 * Design notes that are load-bearing:
 *  - **The digest is checked before install**, and a release without one is not installed.
 *  - **Downloads stream**, so a bigger APK later does not need matching memory.
 *  - **Nothing installs silently.** `ACTION_VIEW` with the package-installer URI is the only path
 *    that works without a privileged installer; the user confirms in the system dialog.
 */
class Updater(private val context: Context) {

    internal companion object {
        /**
         * Mirror for the APK, published alongside this project's releases.
         *
         * It exists because the download itself is the unreliable half of a GitHub-hosted
         * update in mainland China: the API answers, the asset redirect does not. The file is
         * byte-identical to the release asset and the digest check still runs, so this is a
         * reachability fallback, not a trust decision.
         */
        const val MIRROR_BASE = "https://43.143.76.55:8443/apk/public/"

        /**
         * The ordered list of URLs to try for one release.
         *
         * Pure so the order is unit-testable without an Android Context: getting it backwards
         * would send every check through the mirror first, which is the slower and less
         * authoritative half.
         */
        internal fun downloadOrder(githubUrl: String, version: String): List<String> =
            listOf(githubUrl, MIRROR_BASE + "DSH-Remote-v" + version + ".apk").distinct()
    }

    private fun apkFile(version: String): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        return File(dir, "DSH-Remote-$version.apk")
    }

    /** Fetch and parse the newest GitHub release. Throws with a user-facing message. */
    suspend fun fetchLatest(): ReleaseInfo = withContext(Dispatchers.IO) {
        val conn = (URL(ReleaseInfo.API_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            // The unauthenticated API is rate limited per IP; a version header is required by
            // GitHub and a non-browser UA keeps the response cacheable.
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DSH-Remote-Android")
            instanceFollowRedirects = true
        }
        try {
            when (val code = conn.responseCode) {
                in 200..299 -> Unit
                404 -> throw IllegalStateException("仓库还没有发布任何版本")
                403 -> throw IllegalStateException("GitHub API 限流，请稍后再试")
                else -> throw IllegalStateException("GitHub 返回 HTTP $code")
            }
            ReleaseInfo.fromGitHub(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Download [release] and verify its SHA-256.
     *
     * @param onProgress (received, total) — total is -1 when unknown.
     */
    suspend fun download(
        release: ReleaseInfo,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        if (release.sha256.length != 64) {
            throw IllegalStateException("这个版本没有发布 SHA-256，无法校验，已拒绝安装")
        }
        // GitHub first, then the mirror. api.github.com answers from most networks here, but
        // github.com and objects.githubusercontent.com -- where the asset redirects to -- are
        // frequently unreachable from mainland China and time out. The mirror carries the same
        // bytes, and the digest below is what decides whether a download counts, so a fallback
        // adds reachability without weakening the check.
        var last: Throwable? = null
        for (url in downloadUrls(release)) {
            try {
                return@withContext fetch(url, release, onProgress)
            } catch (t: Throwable) {
                last = t
            }
        }
        throw last ?: IllegalStateException("APK 下载失败")
    }

    /** Where to try downloading [release] from, in order. */
    internal fun downloadUrls(release: ReleaseInfo): List<String> =
        downloadOrder(release.url, release.version.name)

    /** One attempt: stream the file, verify it, and return it only when it checks out. */
    private fun fetch(
        url: String,
        release: ReleaseInfo,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val dest = apkFile(release.version.name)
        if (dest.exists()) dest.delete()

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "DSH-Remote-Android")
            instanceFollowRedirects = true
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("APK 下载失败 HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        onProgress(received, total)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(release.sha256, ignoreCase = true)) {
                dest.delete()
                throw IllegalStateException("APK 校验失败（下载 $actual，应为 ${release.sha256}）")
            }
            if (release.bytes > 0 && received != release.bytes) {
                dest.delete()
                throw IllegalStateException("APK 大小不符（下载 $received，应为 ${release.bytes}）")
            }
            return dest
        } catch (t: Throwable) {
            runCatching { if (dest.exists()) dest.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    /** True when this build may start an unknown-source install (user granted it). */
    fun canInstall(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.packageManager.canRequestPackageInstalls()
    } else {
        true
    }

    /** Send the user to the "install unknown apps" screen for this app. */
    fun openInstallPermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Hand the APK to the system installer.
     *
     * FileProvider, not `file://`: since Android 7 a `file://` URI throws FileUriExposedException,
     * and the authority has to match the one declared in the manifest.
     */
    fun install(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
