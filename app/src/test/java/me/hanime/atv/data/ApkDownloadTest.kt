package me.hanime.atv.data

import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkDownloadTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsPartialDownloadsAndNonApkResponses() {
        val file = folder.newFile("test.apk")
        assertThrows(IOException::class.java) { verifyApkDownload(file, 0) }
        file.writeText("<html>Download failed</html>")
        assertThrows(IOException::class.java) { verifyApkDownload(file, file.length()) }
        ZipOutputStream(file.outputStream()).use { it.putNextEntry(ZipEntry("index.html")) }
        assertThrows(IOException::class.java) { verifyApkDownload(file, 0) }
    }

    @Test
    fun checksReleaseSizeWhenKnown() {
        val file = folder.newFile("test.apk")
        ZipOutputStream(file.outputStream()).use { it.putNextEntry(ZipEntry("AndroidManifest.xml")) }
        assertThrows(IOException::class.java) { verifyApkDownload(file, file.length() + 1) }
        verifyApkDownload(file, file.length())
        verifyApkDownload(file, 0)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        verifyApkDownload(file, file.length(), sha)
        assertThrows(IllegalStateException::class.java) { verifyApkDownload(file, file.length(), "0".repeat(64)) }
    }
}
