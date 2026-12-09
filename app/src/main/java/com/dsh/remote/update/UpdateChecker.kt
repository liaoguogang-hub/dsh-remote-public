package com.dsh.remote.update

import org.json.JSONObject

/**
 * One release as advertised by **GitHub Releases**.
 *
 * This build is published there, so the GitHub API *is* the feed -- there is no second file to
 * keep in sync, and a release becomes visible to every install the moment it is published.
 *
 * [sha256] is still required. GitHub hands out `digest` on the asset (`sha256:<hex>`), the same
 * value `sha256sum` prints for the file the release was built from. An APK downloaded over a
 * public network and installed with `REQUEST_INSTALL_PACKAGES` is exactly the shape of a
 * supply-chain hole, so a release without a digest is refused rather than installed unverified.
 */
data class ReleaseInfo(
    val version: AppVersion,
    val versionCode: Int,
    val url: String,
    val sha256: String,
    val bytes: Long,
    val notes: String = "",
    val releasedAt: String = "",
) {
    companion object {
        private const val REPO = "liaoguogang-hub/dsh-remote-public"

        /** The GitHub API endpoint for the newest published release. */
        const val API_URL = "https://api.github.com/repos/$REPO/releases/latest"

        private val VERSION_CODE_MARKER = Regex(
            """<!--\s*versionCode\s*:\s*(\d+)\s*-->""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * The `<!-- versionCode: N -->` marker from the release notes, or 0 when absent.
         *
         * This project's versionCode is a hand-incremented counter (92, 107, ...) with no
         * formula tying it to the version name, and GitHub does not expose it. Deriving it
         * (`major*10000 + minor*100 + patch`) would compare two different scales and report an
         * update forever, so the publish step writes the real value into the notes instead.
         * 0 means "not published" and the checker then compares version names alone.
         */
        fun parseVersionCode(body: String): Int =
            VERSION_CODE_MARKER.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

        /**
         * The most useful single line of a release body.
         *
         * Releases are written as Markdown with a download block on top, so the first line is
         * usually `## ⬇️ 下载手机端 App` -- worthless in a settings row. This walks the body
         * looking for the first prose line that is not a heading, not a link, not a table and
         * not part of the download block, and returns it. Empty when there is nothing suitable,
         * in which case the UI simply shows no note.
         */
        internal fun summarize(body: String): String {
            val markerFree = VERSION_CODE_MARKER.replace(body, "")
            for (raw in markerFree.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#")) continue              // heading
                if (line.startsWith("**[")) continue           // the download link line
                if (line.startsWith("|")) continue             // table
                if (line.startsWith("```")) continue           // code fence
                if (line.startsWith(">")) continue             // quote
                if (line.startsWith("---")) continue           // rule
                if (line.contains("releases/download/")) continue
                if (line.startsWith("- ") || line.startsWith("* ")) continue
                val cleaned = line
                    .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")  // [text](url) -> text
                    .replace(Regex("\\*\\*"), "")
                    .trim()
                if (cleaned.length < 4) continue
                return cleaned.take(120)
            }
            return ""
        }

        /**
         * Parse one GitHub release.
         *
         * A missing required field is a hard failure, so a malformed release can never be
         * mistaken for "no update available".
         */
        fun fromGitHub(text: String): ReleaseInfo {
            val root = JSONObject(text)
            val tag = root.optString("tag_name").trim()
            val version = AppVersion.tryParse(tag.removePrefix("v").removePrefix("V"))
                ?: throw IllegalArgumentException("发布标签无法解析为版本号（$tag）")

            val assets = root.optJSONArray("assets")
                ?: throw IllegalStateException("这个 release 没有附带文件")
            var apk: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apk = a
                    break
                }
            }
            val asset = apk ?: throw IllegalStateException("这个 release 里没有 APK")

            val url = asset.optString("browser_download_url")
            // `digest` is `sha256:<hex>`; a release published before GitHub added the field has
            // none. Empty here means "unverifiable", and the download step refuses it.
            val digest = asset.optString("digest").trim()
            val sha = if (digest.startsWith("sha256:", ignoreCase = true)) {
                digest.substringAfter(':').lowercase()
            } else {
                ""
            }
            val body = root.optString("body")

            return ReleaseInfo(
                version = version,
                versionCode = parseVersionCode(body),
                url = url,
                sha256 = sha,
                bytes = asset.optLong("size", -1L),
                // One readable line, not the release body. The body is a full changelog with
                // headings, links and a download block; pasting its first 600 characters into a
                // settings row showed the user raw Markdown.
                notes = summarize(body),
                releasedAt = root.optString("published_at"),
            ).also { release ->
                require(release.url.isNotBlank()) { "APK 资产没有下载地址" }
            }
        }
    }
}

/** Why a check concluded what it did, so the UI can say something truthful. */
sealed class UpdateCheck {
    /** The feed is newer than what is installed. */
    data class Available(val release: ReleaseInfo) : UpdateCheck()

    /** Already current. */
    data class UpToDate(val installed: AppVersion, val latest: AppVersion) : UpdateCheck()

    /** The check could not run; [message] is user-facing. */
    data class Failed(val message: String) : UpdateCheck()
}

/**
 * Compares an installed build against the feed.
 *
 * Kept free of Android and network so the decision itself is unit-testable: a false "有更新" is
 * annoying, but a false "已是最新" means the user silently stays on a broken build.
 */
object UpdateChecker {

    /**
     * @param installedName `BuildConfig.VERSION_NAME`
     * @param installedCode `BuildConfig.VERSION_CODE`
     */
    fun decide(
        installedName: String,
        installedCode: Int,
        release: ReleaseInfo,
    ): UpdateCheck {
        val installed = AppVersion.tryParse(installedName)?.copy(build = installedCode)
            ?: return UpdateCheck.Failed("当前版本号无法解析（$installedName）")

        // versionCode is Android's own monotonic counter, so it is checked FIRST: a build whose
        // versionName was mis-typed must not be offered as an "update" (that would let the user
        // install a lower code, which Android refuses anyway — better to say up-to-date).
        // A release that does not publish its code (0) skips this guard rather than comparing
        // against nothing -- 0 would otherwise look "older than everything".
        if (release.versionCode > 0 && release.versionCode <= installedCode) {
            return UpdateCheck.UpToDate(installed, release.version)
        }
        return if (release.version.isNewerThan(installed)) {
            UpdateCheck.Available(release)
        } else {
            UpdateCheck.UpToDate(installed, release.version)
        }
    }
}
