package me.hanime.atv.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.core.content.FileProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import java.io.File

/** 只接收本应用显式 PendingIntent 的回调，交给前台 Activity 处理。 */
class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        events.trySend(intent)
    }

    companion object {
        private val events = Channel<Intent>(Channel.BUFFERED)
        val results = events.receiveAsFlow()
    }
}

internal enum class InstallRoute { VIEW, INSTALL_PACKAGE, SESSION, SETTINGS }

internal fun installRoutes(first: InstallRoute, authorized: Boolean): List<InstallRoute> {
    val fallback = if (authorized) InstallRoute.SESSION else InstallRoute.SETTINGS
    return when (first) {
        InstallRoute.VIEW -> listOf(InstallRoute.VIEW, InstallRoute.INSTALL_PACKAGE, fallback)
        InstallRoute.INSTALL_PACKAGE -> listOf(InstallRoute.INSTALL_PACKAGE, fallback)
        else -> listOf(fallback)
    }
}

object ApkInstaller {
    const val MIME = "application/vnd.android.package-archive"

    @Suppress("DEPRECATION")
    fun verify(context: Context, apk: File, info: UpdateInfo): Int {
        verifyApkDownload(apk, info.apkSize, info.sha256)
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
            ?: error("系统无法识别此安装包，请重新下载")
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        check(archive.packageName == installed.packageName) { "安装包与当前应用包名不同，请使用正式版" }
        check(archive.versionName == info.version && archive.versionCode > installed.versionCode &&
            (info.versionCode == null || archive.versionCode == info.versionCode)) { "安装包版本不匹配或版本过低" }
        val signers = installed.signatures?.toSet().orEmpty()
        check(signers.isNotEmpty() && signers == archive.signatures?.toSet()) {
            "签名与已安装版本不同，无法覆盖安装"
        }
        return archive.versionCode
    }
    fun canRequestInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun openInstallPermissionSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val pkg = Uri.parse("package:${context.packageName}")
        return listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        ).any { intent ->
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        }
    }

    /** 在 IO 线程写入系统安装会话，电视安装器无需自行读取应用缓存。 */
    fun prepare(context: Context, apk: File): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0L, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
            }
            return id
        } catch (e: Exception) {
            abandon(context, id)
            throw e
        }
    }

    fun commit(context: Context, id: Int) {
        // 系统需填入状态及确认页 Intent，Android 12+ 显式指定可变且限定接收组件。
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(
            context, id, Intent(context, InstallStatusReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        context.packageManager.packageInstaller.openSession(id).use {
            it.commit(callback.intentSender)
        }
    }

    fun abandon(context: Context, id: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(id) }
    }

    @Suppress("DEPRECATION")
    internal fun launch(context: Context, apk: File, route: InstallRoute): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val action = if (route == InstallRoute.VIEW) Intent.ACTION_VIEW else Intent.ACTION_INSTALL_PACKAGE
        context.startActivity(Intent(action).apply {
            setDataAndType(uri, MIME)
            clipData = ClipData.newUri(context.contentResolver, "update", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }.isSuccess

    /** Android 10+ 直接写入下载目录，旧系统只写入用户通过文件选择器指定的位置。 */
    fun saveCopy(context: Context, apk: File, destination: Uri?) {
        val resolver = context.contentResolver
        val uri = destination ?: if (Build.VERSION.SDK_INT >= 29) {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaColumns.DISPLAY_NAME, apk.name)
                put(MediaColumns.MIME_TYPE, MIME)
                put(MediaColumns.IS_PENDING, 1)
            }) ?: error("无法创建下载文件")
        } else error("请选择保存位置")
        try {
            val output = resolver.openOutputStream(uri) ?: error("无法写入安装包")
            output.use { stream -> apk.inputStream().use { it.copyTo(stream) } }
            if (destination == null && Build.VERSION.SDK_INT >= 29) {
                check(resolver.update(uri, ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }, null, null) > 0)
            }
        } catch (e: Exception) {
            if (destination == null) runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    fun openReleasePage(context: Context, url: String) {
        if (url.isBlank()) return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
