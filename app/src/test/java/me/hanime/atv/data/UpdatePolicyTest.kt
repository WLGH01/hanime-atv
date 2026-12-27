package me.hanime.atv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdatePolicyTest {
    private val version = "1.1.10"
    private val name = "HanimeATV-v$version-release.apk"
    private val url = "https://github.com/WLGH01/hanime-atv/releases/download/v$version/$name"
    private val sha = "ab".repeat(32)

    @Test fun viewFirstAndOnlyUseSessionWhenPermitted() {
        assertEquals(listOf(InstallRoute.VIEW, InstallRoute.INSTALL_PACKAGE, InstallRoute.SESSION),
            installRoutes(InstallRoute.VIEW, true))
        assertEquals(listOf(InstallRoute.VIEW, InstallRoute.INSTALL_PACKAGE, InstallRoute.SETTINGS),
            installRoutes(InstallRoute.VIEW, false))
        assertEquals(listOf(InstallRoute.INSTALL_PACKAGE, InstallRoute.SESSION),
            installRoutes(InstallRoute.INSTALL_PACKAGE, true))
        assertEquals(listOf(InstallRoute.SESSION), installRoutes(InstallRoute.SESSION, true))
    }

    @Test fun manifestRequiresExactReleaseAndPackage() {
        val json = JSONObject().put("schema", 1).put("package_name", "me.hanime.atv")
            .put("version_name", version).put("version_code", 12).put("sha256", sha)
            .put("size", 20L).put("download_url", url)
        val info = UpdateChecker.parseManifest(json)
        assertEquals(12, info.versionCode)
        assertEquals(1, UpdateChecker.compareVersions(info.version, "1.1.9"))
        assertThrows(IllegalArgumentException::class.java) {
            UpdateChecker.parseManifest(json.put("package_name", "me.hanime.atv.debug"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            UpdateChecker.parseManifest(json.put("package_name", "me.hanime.atv").put("download_url", "$url.exe"))
        }
    }

    @Test fun rejectsDebugOnlyReleaseAndReadsGitHubDigest() {
        val assets = JSONArray().put(JSONObject().put("name", "HanimeATV-v$version-debug.apk"))
        val json = JSONObject().put("tag_name", "v$version").put("assets", assets)
        assertThrows(IllegalStateException::class.java) { UpdateChecker.parseRelease(json) }
        assets.put(JSONObject().put("name", name).put("browser_download_url", url)
            .put("size", 20).put("digest", "sha256:$sha"))
        assertEquals(sha, UpdateChecker.parseRelease(json).sha256)
    }
}
