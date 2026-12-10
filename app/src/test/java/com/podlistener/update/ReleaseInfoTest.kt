package com.podlistener.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseInfoTest {

    private fun release(
        tag: String = "v1.2.0",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: String = """
            {"name": "PodListener-Wear-1.2.0.apk", "size": 100, "browser_download_url": "https://x/wear.apk"},
            {"name": "PodListener-1.2.0.apk", "size": 2048, "browser_download_url": "https://x/phone.apk"},
            {"name": "SHA256SUMS.txt", "size": 10, "browser_download_url": "https://x/sums.txt"}
        """,
    ) = """
        {"tag_name": "$tag", "draft": $draft, "prerelease": $prerelease, "body": "## PodListener 1.2.0\n- **New**",
         "html_url": "https://x/release", "assets": [$assets]}
    """

    @Test
    fun parsesThePhoneApkNotTheWatchApp() {
        val parsed = ReleaseInfo.parse(release())!!
        assertEquals("1.2.0", parsed.version)
        assertEquals("PodListener-1.2.0.apk", parsed.apkName)
        assertEquals("https://x/phone.apk", parsed.apkUrl)
        assertEquals(2048L, parsed.apkSize)
        assertEquals("https://x/sums.txt", parsed.checksumsUrl)
        assertTrue(parsed.notes.startsWith("## PodListener"))
    }

    @Test
    fun fallsBackToAnyNonWatchApkAndToNoChecksums() {
        val parsed = ReleaseInfo.parse(
            release(
                assets = """
                    {"name": "PodListener-Wear-1.2.0.apk", "browser_download_url": "https://x/wear.apk"},
                    {"name": "app-release.apk", "browser_download_url": "https://x/app.apk"}
                """,
            ),
        )!!
        assertEquals("app-release.apk", parsed.apkName)
        assertEquals(0L, parsed.apkSize)
        assertNull(parsed.checksumsUrl)
    }

    @Test
    fun skipsDraftsPrereleasesAndReleasesWithoutAnApk() {
        assertNull(ReleaseInfo.parse(release(draft = true)))
        assertNull(ReleaseInfo.parse(release(prerelease = true)))
        assertNull(
            ReleaseInfo.parse(release(assets = """{"name": "PodListener-Wear-1.2.0.apk", "browser_download_url": "https://x/w"}""")),
        )
    }

    @Test
    fun comparesVersionsNumerically() {
        assertTrue(ReleaseInfo.isNewer("1.2.0", "1.1.0"))
        assertTrue(ReleaseInfo.isNewer("1.10.0", "1.9.2"))
        assertTrue(ReleaseInfo.isNewer("v2.0", "1.9.9"))
        assertTrue(ReleaseInfo.isNewer("1.1.1", "1.1"))
        assertFalse(ReleaseInfo.isNewer("1.1.0", "1.1.0"))
        assertFalse(ReleaseInfo.isNewer("1.1", "1.1.0"))
        assertFalse(ReleaseInfo.isNewer("1.0.9", "1.1.0"))
        assertFalse(ReleaseInfo.isNewer("1.1.0-beta", "1.1.0"))
    }

    @Test
    fun findsTheChecksumForTheApk() {
        val wear = "0123ABCD".repeat(8)
        val phone = "ffee99aa".repeat(8)
        val listing = """
            $wear  out/PodListener-Wear-1.2.0.apk
            $phone *PodListener-1.2.0.apk
            not-a-hash  Other.apk
        """.trimIndent()
        assertEquals(phone, ReleaseInfo.checksumFor(listing, "PodListener-1.2.0.apk"))
        // Listed with a folder, in capitals: still found, lowercased.
        assertEquals(wear.lowercase(), ReleaseInfo.checksumFor(listing, "PodListener-Wear-1.2.0.apk"))
        // Not a SHA-256, or not listed: nothing to check against.
        assertNull(ReleaseInfo.checksumFor(listing, "Other.apk"))
        assertNull(ReleaseInfo.checksumFor(listing, "Missing.apk"))
    }

    @Test
    fun releaseNotesBecomePlainText() {
        val notes = """
            ## PodListener 1.2.0


            ### New
            - **Put back** from [History](https://example.com/h): `undo` too
            * Second
        """.trimIndent()
        assertEquals(
            "PodListener 1.2.0\n\nNew\n• Put back from History: undo too\n• Second",
            ReleaseInfo.plainNotes(notes),
        )
    }
}
