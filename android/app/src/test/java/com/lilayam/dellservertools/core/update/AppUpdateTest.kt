package com.lilayam.dellservertools.core.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AppUpdateTest {
    @Test
    fun `reads the version code from the APK asset name`() {
        val release = AppUpdate.parseRelease(
            """
            {"tag_name": "build-123", "html_url": "https://example.com/r",
             "assets": [
               {"name": "notes.txt", "browser_download_url": "https://example.com/notes"},
               {"name": "DellServerTools-123.apk", "browser_download_url": "https://example.com/apk"}
             ]}
            """,
        )
        assertEquals(AppRelease(123, "build-123", "https://example.com/apk", "https://example.com/r"), release)
    }

    @Test
    fun `shows the release's version, or the build number for older releases`() {
        assertEquals("1.1.0", AppRelease(152, "v1.1.0", "a", "p").displayName)
        assertEquals("2027.01.5", AppRelease(240, "v2027.01.5", "a", "p").displayName)
        assertEquals("build 151", AppRelease(151, "build-151", "a", "p").displayName)
    }

    @Test
    fun `ignores releases without a versioned APK`() {
        // The first tag release named its APK after the tag and was signed with a throwaway key.
        assertNull(
            AppUpdate.parseRelease(
                """{"tag_name": "v1.0.0", "assets": [{"name": "DellServerTools-v1.0.0.apk", "browser_download_url": "x"}]}""",
            ),
        )
        assertNull(AppUpdate.parseRelease("""{"tag_name": "build-1"}"""))
    }

    private fun releaseWith(vararg names: String) = AppUpdate.parseRelease(
        """{"tag_name": "v1.2.0", "html_url": "p", "assets": [""" +
            names.joinToString(",") { """{"name": "$it", "browser_download_url": "https://example.com/$it"}""" } + "]}",
    )

    @Test
    fun `accepts the old and the new APK name`() {
        assertEquals("https://example.com/Benchyard-7.apk", releaseWith("Benchyard-7.apk")?.apkUrl)
        assertEquals("https://example.com/DellServerTools-7.apk", releaseWith("DellServerTools-7.apk")?.apkUrl)
    }

    @Test
    fun `prefers the new name when both are published, whatever the order`() {
        assertEquals(
            "https://example.com/Benchyard-7.apk",
            releaseWith("DellServerTools-7.apk", "Benchyard-7.apk")?.apkUrl,
        )
        assertEquals(
            "https://example.com/Benchyard-7.apk",
            releaseWith("Benchyard-7.apk", "DellServerTools-7.apk")?.apkUrl,
        )
        assertEquals(7L, releaseWith("DellServerTools-7.apk", "Benchyard-7.apk")?.versionCode)
    }

    @Test
    fun `ignores look-alike names`() {
        assertNull(releaseWith("Benchyard-7.apk.sha256", "Benchyard-linux-7.apk", "Other-7.apk"))
    }
}
