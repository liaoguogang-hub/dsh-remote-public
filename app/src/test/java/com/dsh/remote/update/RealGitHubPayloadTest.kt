package com.dsh.remote.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parses a **real** GitHub response.
 *
 * The hand-written samples elsewhere pin down the rules; this one pins down that those rules
 * still match what GitHub actually sends today. It is the fixture that would have caught a
 * silent field rename, which no amount of invented JSON can.
 */
class RealGitHubPayloadTest {

    private val payload = """
{
  "tag_name": "v4.27.0",
  "published_at": "2026-12-08T17:18:55Z",
  "body": "## ⬇️ 下载手机端 App\n\n**[DSH-Remote-v4.27.0.apk](https://github.com/liaoguogang-hub/dsh-remote-public/releases/download/v4.27.0/DSH-Remote-v4.27.0.apk)** · 2.7 MB · Android 8.0+\n\n安装后应用名「DSH Remote」，包名 `com",
  "assets": [
    {
      "name": "DSH-Remote-v4.27.0.apk",
      "size": 2868953,
      "browser_download_url": "https://github.com/liaoguogang-hub/dsh-remote-public/releases/download/v4.27.0/DSH-Remote-v4.27.0.apk",
      "digest": "sha256:446c6ccbe7c5bb4347161227367bad327a74e9e76f0da7dd7336544099f80273"
    }
  ]
}
    """.trimIndent()

    @Test
    fun `the real payload parses to a verifiable release`() {
        val info = ReleaseInfo.fromGitHub(payload)
        assertEquals("4.27.0", info.version.name)
        assertEquals(2868953L, info.bytes)
        // A 64-hex digest after the `sha256:` prefix is what makes the download installable.
        assertEquals(64, info.sha256.length)
        assertTrue(info.sha256.all { it in "0123456789abcdef" })
        assertTrue(info.url.startsWith("https://github.com/"))
    }
}
