package app.phoneinput.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseTest {
    @Test
    fun usesRenamedRepository() {
        assertEquals("OuO1107/Phone-Input", ReleaseFeed.REPO)
        assertEquals("https://api.github.com/repos/OuO1107/Phone-Input/releases/latest", ReleaseFeed.LATEST_API)
        assertEquals("https://github.com/OuO1107/Phone-Input/releases/latest", ReleaseFeed.RELEASES_PAGE)
    }

    @Test
    fun parsesVersions() {
        assertEquals(AppVersion(1, 2, 3), AppVersion.parse("v1.2.3"))
        assertEquals(AppVersion(1, 0, 0), AppVersion.parse("1.0.0"))
        assertEquals(AppVersion(2, 10, 0), AppVersion.parse("v2.10.0-beta"))
        assertNull(AppVersion.parse("latest"))
        assertNull(AppVersion.parse(null))
    }

    @Test
    fun comparesNumerically() {
        assertTrue(AppVersion.parse("1.10.0")!! > AppVersion.parse("1.9.9")!!)
        assertTrue(AppVersion.parse("2.0.0")!! > AppVersion.parse("1.99.99")!!)
        assertEquals(0, AppVersion(1, 0, 0).compareTo(AppVersion.parse("v1.0.0")!!))
    }

    @Test
    fun parsesGithubRelease() {
        val release = ReleaseFeed.parse(
            """
            {"tag_name":"v1.1.0","html_url":"https://github.com/x/y/releases/tag/v1.1.0","draft":false,"prerelease":false,
             "body":"Notes","extra":{"nested":[1,2]},
             "assets":[
               {"name":"PhoneInput-1.1.0.apk","browser_download_url":"https://example.com/a.apk","size":9566342},
               {"name":"SHA256SUMS.txt","browser_download_url":"https://example.com/sums","size":361}
             ]}
            """.trimIndent(),
        )!!
        assertEquals(AppVersion(1, 1, 0), release.version)
        assertEquals("Notes", release.notes)
        assertEquals(2, release.assets.size)
        assertEquals(9566342L, release.asset("PhoneInput-1.1.0.apk")!!.size)
    }

    @Test
    fun skipsPrereleasesAndJunk() {
        assertNull(ReleaseFeed.parse("""{"tag_name":"v2.0.0","prerelease":true,"assets":[]}"""))
        assertNull(ReleaseFeed.parse("""{"tag_name":"nightly","assets":[]}"""))
        assertNull(ReleaseFeed.parse("not json"))
    }

    @Test
    fun parsesChecksums() {
        val a = "a".repeat(64)
        val b = "B".repeat(64)
        val sums = ReleaseFeed.parseChecksums("$a  PhoneInput-1.0.0.apk\n$b *phoneinput_1.0.0_amd64.deb\n\nbad line\n")
        assertEquals(mapOf("PhoneInput-1.0.0.apk" to a, "phoneinput_1.0.0_amd64.deb" to b.lowercase()), sums)
    }

    @Test
    fun acceptsNewAndLegacyAssetNames() {
        val release = Release(
            version = AppVersion(1, 4, 24),
            tag = "v1.4.24",
            notes = "",
            pageUrl = "https://github.com/OuO1107/Phone-Input/releases/tag/v1.4.24",
            assets = listOf(
                ReleaseAsset("SHA256SUMS.txt", "https://example.com/sums", 100),
                ReleaseAsset("suixinkong-1.4.24-github-debug.apk", "https://example.com/debug.apk", 100),
                ReleaseAsset("FreeControl-1.4.24.exe", "https://example.com/FreeControl.exe", 100),
                ReleaseAsset("FreeControl-1.4.24.msi", "https://example.com/FreeControl.msi", 100),
                ReleaseAsset("PhoneInput-1.4.24.apk", "https://example.com/PhoneInput.apk", 100),
                ReleaseAsset("FreeControl-1.4.24.apk", "https://example.com/FreeControl.apk", 100),
            ),
        )
        assertEquals("FreeControl-1.4.24.apk", release.androidApk()?.name)
        assertEquals("FreeControl-1.4.24.exe", release.windowsExe()?.name)
        assertEquals("FreeControl-1.4.24.msi", release.windowsMsi()?.name)
        assertEquals("PhoneInput-1.4.24.apk", release.assetAny("phoneinput-1.4.24.apk")?.name)

        val legacy = release.copy(assets = release.assets.filter { it.name != "FreeControl-1.4.24.apk" })
        assertEquals("PhoneInput-1.4.24.apk", legacy.androidApk()?.name)
    }

    @Test
    fun parsesFallbackReleasePage() {
        assertEquals(
            "v1.4.24",
            ReleaseFeed.tagFromReleaseUrl("https://github.com/OuO1107/Phone-Input/releases/tag/v1.4.24"),
        )
        val html = """
            <a href="/OuO1107/Phone-Input/releases/download/v1.4.24/FreeControl-1.4.24.apk">FreeControl-1.4.24.apk</a>
            <a href="/OuO1107/Phone-Input/releases/download/v1.4.24/SHA256SUMS.txt">SHA256SUMS.txt</a>
        """.trimIndent()
        val release = ReleaseFeed.parseExpandedAssets(
            html,
            "v1.4.24",
            "https://github.com/OuO1107/Phone-Input/releases/tag/v1.4.24",
        )!!
        assertEquals(AppVersion(1, 4, 24), release.version)
        assertEquals(
            "https://github.com/OuO1107/Phone-Input/releases/download/v1.4.24/FreeControl-1.4.24.apk",
            release.androidApk()?.url,
        )
        assertEquals(2, release.assets.size)
    }
}
