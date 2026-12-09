package com.dsh.remote.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The updater compares an installed build against a **GitHub release**, so both halves of that
 * comparison deserve tests:
 *
 *  - parsing: a release that silently parses to the wrong version would either nag forever or
 *    never offer a real update;
 *  - deciding: a false "已是最新" leaves the user on a broken build.
 *
 * The sample JSON below is trimmed from a real response for
 * `liaoguogang-hub/dsh-remote-public` so the field names are the ones GitHub actually sends.
 */
class GitHubReleaseTest {

    private fun release(
        tag: String = "v4.27.0",
        size: Long = 2868953,
        digest: String = "sha256:446c6ccbe7c5bb4347161227367bad327a74e9e76f0da7dd7336544099f80273",
        body: String = "工具调用详情",
        assetName: String = "DSH-Remote-v4.27.0.apk",
    ): String = """
        {
          "tag_name": "$tag",
          "published_at": "2026-12-08T17:18:55Z",
          "body": "$body",
          "assets": [
            {
              "name": "$assetName",
              "size": $size,
              "browser_download_url": "https://github.com/liaoguogang-hub/dsh-remote-public/releases/download/$tag/$assetName",
              "digest": "$digest"
            }
          ]
        }
    """.trimIndent()

    // --- parsing ---------------------------------------------------------------------------

    @Test
    fun `a release parses to its version, url, size and digest`() {
        val info = ReleaseInfo.fromGitHub(release())
        assertEquals("4.27.0", info.version.name)
        assertEquals(2868953L, info.bytes)
        assertEquals(64, info.sha256.length)
        assertTrue(info.url.endsWith("DSH-Remote-v4.27.0.apk"))
    }

    @Test
    fun `the leading v is stripped from the tag`() {
        assertEquals("4.27.0", ReleaseInfo.fromGitHub(release(tag = "v4.27.0")).version.name)
        assertEquals("4.27.0", ReleaseInfo.fromGitHub(release(tag = "4.27.0")).version.name)
    }

    @Test
    fun `the digest prefix is stripped and lowercased`() {
        val info = ReleaseInfo.fromGitHub(release(digest = "sha256:ABCDEF"))
        assertEquals("abcdef", info.sha256)
    }

    @Test
    fun `a release without a digest yields an empty sha so the download refuses it`() {
        // GitHub only started exposing `digest` recently; an older release must not be installed
        // unverified, so parsing reports "no digest" and the download step rejects it.
        val info = ReleaseInfo.fromGitHub(release(digest = ""))
        assertEquals("", info.sha256)
    }

    @Test
    fun `a digest in another algorithm is not mistaken for sha256`() {
        // The prefix check has to actually discriminate: taking whatever follows the colon under
        // a different algorithm would produce a 32-char "sha256" that can never match, and the
        // download would fail with a confusing digest error instead of "unverifiable release".
        val info = ReleaseInfo.fromGitHub(release(digest = "md5:d41d8cd98f00b204e9800998ecf8427e"))
        assertEquals("", info.sha256)
    }

    @Test
    fun `only an apk asset is picked`() {
        val json = """
            {
              "tag_name": "v4.27.0",
              "body": "",
              "assets": [
                {"name": "notes.txt", "size": 10, "browser_download_url": "https://x/notes.txt"},
                {"name": "DSH-Remote-v4.27.0.apk", "size": 2868953,
                 "browser_download_url": "https://x/a.apk", "digest": "sha256:aa"}
              ]
            }
        """.trimIndent()
        assertTrue(ReleaseInfo.fromGitHub(json).url.endsWith("a.apk"))
    }

    @Test(expected = IllegalStateException::class)
    fun `a release with no apk is rejected`() {
        val json = """{"tag_name":"v4.27.0","assets":[{"name":"notes.txt","size":1}]}"""
        ReleaseInfo.fromGitHub(json)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an unparsable tag is rejected`() {
        ReleaseInfo.fromGitHub(release(tag = "nightly"))
    }

    // --- download fallback ----------------------------------------------------------------

    @Test
    fun `github is tried before the mirror`() {
        // Order matters: the release URL is the source of truth and the mirror is only a
        // reachability fallback, so the mirror must never be attempted first.
        val urls = Updater.downloadOrder(
            "https://github.com/o/r/releases/download/v4.30.0/DSH-Remote-v4.30.0.apk",
            "4.30.0",
        )
        assertEquals(2, urls.size)
        assertTrue(urls[0].startsWith("https://github.com/"))
        assertEquals(
            "https://43.143.76.55:8443/apk/public/DSH-Remote-v4.30.0.apk",
            urls[1],
        )
    }

    @Test
    fun `the mirror url is built from the version name`() {
        val urls = Updater.downloadOrder("https://x/a.apk", "9.8.7")
        assertEquals(
            "https://43.143.76.55:8443/apk/public/DSH-Remote-v9.8.7.apk",
            urls[1],
        )
    }

    // --- the note shown to the user --------------------------------------------------------

    @Test
    fun `the note skips the download block and headings`() {
        val body = """
            <!-- versionCode: 109 -->
            ## ⬇️ 下载手机端 App

            **[DSH-Remote-v4.29.0.apk](https://github.com/x/y/releases/download/v4.29.0/a.apk)** · 2.8 MB

            ## 本版改进

            **帮助页补上「怎么更新」**
        """.trimIndent()
        // The first prose line after the download block, with the emphasis markers stripped.
        assertEquals("帮助页补上「怎么更新」", ReleaseInfo.summarize(body))
    }

    @Test
    fun `the note strips markdown links down to their text`() {
        val body = "见 [项目主页](https://example.com/x) 的说明"
        assertEquals("见 项目主页 的说明", ReleaseInfo.summarize(body))
    }

    @Test
    fun `a body with nothing but headings and links yields no note`() {
        val body = listOf(
            "## ⬇️ 下载",
            "",
            "**[a](https://github.com/x/y/releases/download/v1/a.apk)**",
        ).joinToString("\n")
        assertEquals("", ReleaseInfo.summarize(body))
    }

    // --- versionCode marker ----------------------------------------------------------------

    @Test
    fun `the versionCode marker is read out of the release notes`() {
        assertEquals(107, ReleaseInfo.parseVersionCode("改动说明\n<!-- versionCode: 107 -->\n"))
    }

    @Test
    fun `a release without the marker reports zero`() {
        assertEquals(0, ReleaseInfo.parseVersionCode("改动说明"))
    }

    @Test
    fun `the marker is stripped from the notes shown to the user`() {
        val info = ReleaseInfo.fromGitHub(release(body = "改动说明\\n<!-- versionCode: 107 -->"))
        assertFalse(info.notes.contains("versionCode"))
        assertTrue(info.notes.contains("改动说明"))
        assertEquals(107, info.versionCode)
    }

    // --- deciding --------------------------------------------------------------------------

    private fun info(version: String, code: Int) =
        ReleaseInfo(
            version = AppVersion.tryParse(version)!!,
            versionCode = code,
            url = "https://x/a.apk",
            sha256 = "a".repeat(64),
            bytes = 1,
        )

    @Test
    fun `a newer version with a higher code is offered`() {
        val verdict = UpdateChecker.decide("4.26.0", 93, info("4.27.0", 107))
        assertTrue(verdict is UpdateCheck.Available)
    }

    @Test
    fun `the same version is up to date`() {
        val verdict = UpdateChecker.decide("4.27.0", 107, info("4.27.0", 107))
        assertTrue(verdict is UpdateCheck.UpToDate)
    }

    @Test
    fun `a higher code alone is not enough when the version name says otherwise`() {
        // Guards against publishing a build whose name was typed wrong: Android would refuse the
        // downgrade anyway, so saying "up to date" is the honest answer.
        val verdict = UpdateChecker.decide("4.27.0", 107, info("4.26.0", 200))
        assertTrue(verdict is UpdateCheck.UpToDate)
    }

    @Test
    fun `a release that publishes no code still compares by version name`() {
        // versionCode 0 means "not published"; comparing against it would look older than
        // everything and hide every update forever.
        val verdict = UpdateChecker.decide("4.26.0", 93, info("4.27.0", 0))
        assertTrue(verdict is UpdateCheck.Available)
    }

    @Test
    fun `an unparsable installed version fails loudly instead of claiming up to date`() {
        val verdict = UpdateChecker.decide("dev-build", 1, info("4.27.0", 107))
        assertTrue(verdict is UpdateCheck.Failed)
    }
}
