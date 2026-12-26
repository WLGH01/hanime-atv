package me.hanime.atv.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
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

object ApkInstaller {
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
            setAppPackageName(context.packageName.removeSuffix(".debug"))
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

    /** 兼容不支持安装会话的电视。由前台界面发起，只临时授予这一个 APK 的读取权限。 */
    @Suppress("DEPRECATION")
    fun installCompatible(context: Context, apk: File): Boolean {
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        }.getOrNull() ?: return false
        val mime = "application/vnd.android.package-archive"
        return listOf(
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, mime),
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime),
        ).any { intent ->
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("APK", uri)
            runCatching { context.startActivity(intent) }.isSuccess
        }
    }

    fun openReleasePage(context: Context, url: String) {
        if (url.isBlank()) return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
