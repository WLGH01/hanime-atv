package me.hanime.atv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

private const val REPO = "https://github.com/WLGH01/hanime-atv/releases"
private val VERSION = Regex("""\d+\.\d+\.\d+""")
private val SHA256 = Regex("[a-fA-F0-9]{64}")

class UpdateChecker(httpClient: OkHttpClient) {
    private val client = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun fetch(url: String): JSONObject {
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
        return client.newCall(request).execute().use { res ->
            if (!res.isSuccessful) throw IOException("更新服务返回 HTTP ${res.code}")
            JSONObject(res.body?.string().orEmpty())
        }
    }

    suspend fun latest(currentVersion: String, currentCode: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        // 清单随正式包发布，旧 Release 和无法连接下载域名的设备仍可使用 GitHub API。
        val info = try {
            parseManifest(fetch("$REPO/latest/download/update.json"))
        } catch (_: Exception) {
            val json = fetch("https://api.github.com/repos/WLGH01/hanime-atv/releases/latest")
            val version = json.getString("tag_name").removePrefix("v")
            require(VERSION.matches(version)) { "发布版本号无效" }
            if (compareVersions(version, currentVersion) <= 0) return@withContext null
            parseRelease(json)
        }
        info.takeIf {
            compareVersions(it.version, currentVersion) > 0 && (it.versionCode == null || it.versionCode > currentCode)
        }
    }

    companion object {
        internal fun parseManifest(json: JSONObject): UpdateInfo {
            require(json.getInt("schema") == 1 && json.getString("package_name") == "me.hanime.atv")
            val version = json.getString("version_name")
            val code = json.getInt("version_code")
            val size = json.getLong("size")
            val sha = json.getString("sha256")
            require(VERSION.matches(version) && code > 0 && size > 0 && SHA256.matches(sha))
            val url = json.getString("download_url")
            require(url == "$REPO/download/v$version/HanimeATV-v$version-release.apk")
            return UpdateInfo(version, "Hanime ATV v$version", json.optString("release_notes").take(1200),
                "$REPO/tag/v$version", url, size, "", sha, code)
        }

        internal fun parseRelease(json: JSONObject): UpdateInfo {
            val version = json.getString("tag_name").removePrefix("v")
            require(VERSION.matches(version)) { "发布版本号无效" }
            val assets = json.getJSONArray("assets")
            val name = "HanimeATV-v$version-release.apk"
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name") == name }
                ?: error("正式安装包尚未发布，请稍后重试")
            val url = apk.getString("browser_download_url")
            val sha = apk.optString("digest", "").removePrefix("sha256:")
            require(url == "$REPO/download/v$version/$name" && apk.getLong("size") > 0 &&
                SHA256.matches(sha)) { "正式安装包信息不完整" }
            return UpdateInfo(version, json.optString("name"), json.optString("body").take(1200),
                "$REPO/tag/v$version", url, apk.getLong("size"), json.optString("published_at"), sha)
        }

        fun compareVersions(a: String, b: String): Int {
            fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V").split('.', '-', '+')
                .map { token -> token.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
            val pa = parts(a)
            val pb = parts(b)
            for (i in 0 until maxOf(pa.size, pb.size)) {
                val cmp = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}

fun apkFileName(info: UpdateInfo) = "HanimeATV-v${info.version}-release.apk"

internal fun verifyApkDownload(file: File, expectedSize: Long, sha256: String = "") {
    if (file.length() == 0L || (expectedSize > 0 && file.length() != expectedSize)) {
        throw IOException("安装包下载不完整，请重新下载")
    }
    if (sha256.isNotEmpty()) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual.equals(sha256, ignoreCase = true)) { "安装包校验失败，请重新下载" }
    }
    ZipFile(file).use { zip ->
        if (zip.getEntry("AndroidManifest.xml") == null) {
            throw IOException("下载的文件不是有效的安装包")
        }
    }
}
