package com.amurcanov.tgwsproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

object UpdateInstaller {
    private val lock = Mutex()
    private const val MAX_BYTES = 100L * 1024 * 1024
    private const val REPO = "/DambelDesh/tg-proxy-apk/releases/download/"
    private const val PREFS = "update_resume"
    private const val TARGET = "target_version"

    private fun directory(context: Context) = File(context.cacheDir, "updates").apply { mkdirs() }
    private fun fileFor(context: Context, version: String): File {
        require(version.matches(Regex("v?[0-9]+(?:\\.[0-9]+){1,4}(?:-[a-zA-Z0-9.-]+)?")))
        return File(directory(context), "$version.apk")
    }

    @Suppress("DEPRECATION")
    private fun flags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): Set<String> {
        val certs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return certs.orEmpty().map { sha256(it.toByteArray()) }.toSet()
    }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun fileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verify(context: Context, file: File, release: AppReleaseInfo): Long {
        val pm = context.packageManager
        val current = pm.getPackageInfo(context.packageName, flags())
        val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags()) ?: error("Invalid APK")
        require(candidate.packageName == context.packageName) { "Unexpected APK package" }
        require(versionCode(candidate) > versionCode(current)) { "APK is not an update" }
        require(candidate.versionName?.removePrefix("v") == release.versionTag.removePrefix("v")) { "Unexpected APK version" }
        val installed = certificates(current)
        require(installed.isNotEmpty() && installed == certificates(candidate)) { "APK signing certificate mismatch" }
        if (release.apkSize > 0) require(file.length() == release.apkSize) { "APK size mismatch" }
        release.apkDigest?.let { require(fileSha256(file).equals(it.removePrefix("sha256:"), true)) { "APK checksum mismatch" } }
        return versionCode(candidate)
    }

    private fun connection(address: String): HttpURLConnection {
        var url = URL(address)
        require(url.protocol == "https" && url.host.equals("github.com", true) && url.path.startsWith(REPO)) { "Invalid release download URL" }
        repeat(6) {
            require(url.protocol == "https" && (url.host.equals("github.com", true) ||
                url.host.equals("release-assets.githubusercontent.com", true) ||
                url.host.equals("objects.githubusercontent.com", true))) { "Invalid download redirect" }
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("User-Agent", "TGWSProxyAndroid/" + BuildConfig.VERSION_NAME)
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location") ?: error("Invalid download redirect")
                    url = URL(url, location)
                    conn.disconnect()
                } else {
                    if (status != 200) error("HTTP $status")
                    return conn
                }
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }
        }
        error("Too many download redirects")
    }

    suspend fun download(context: Context, requested: AppReleaseInfo, progress: (Long, Long) -> Unit = { _, _ -> }): File =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val release = if (requested.apkUrl != null) requested else {
                    val fresh = fetchLatestReleaseInfo(BuildConfig.VERSION_NAME) ?: error("Release unavailable")
                    require(fresh.versionTag == requested.versionTag) { "Release changed; check again" }
                    fresh
                }
                val address = release.apkUrl ?: error("APK unavailable")
                val target = fileFor(context, release.versionTag)
                if (target.isFile) {
                    try { verify(context, target, release); progress(target.length(), target.length()); return@withLock target }
                    catch (_: Exception) { target.delete() }
                }
                val temp = File(target.parentFile, target.nameWithoutExtension + ".part.apk")
                try {
                    val conn = connection(address)
                    try {
                        val total = release.apkSize.takeIf { it > 0 } ?: conn.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                        require(total <= MAX_BYTES) { "APK too large" }
                        var bytes = 0L
                        var last = 0L
                        conn.inputStream.use { input ->
                            temp.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    bytes += n
                                    require(bytes <= MAX_BYTES) { "APK too large" }
                                    output.write(buffer, 0, n)
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now - last >= 200) { progress(bytes, total); last = now }
                                }
                            }
                        }
                        if (total > 0) require(bytes == total) { "Incomplete download" }
                        verify(context, temp, release)
                        require(temp.renameTo(target)) { "Cannot save APK" }
                        directory(context).listFiles()?.filter { it != target && it.name.endsWith(".apk") }?.forEach { it.delete() }
                        progress(bytes, total)
                        target
                    } finally { conn.disconnect() }
                } finally { temp.delete() }
            }
        }

    fun canInstall(context: Context): Boolean = Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()
    fun requestPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    suspend fun install(context: Context, release: AppReleaseInfo, file: File) {
        val target = withContext(Dispatchers.IO) { verify(context, file, release) }
        check(canInstall(context)) { "Installation permission required" }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val running = ProxyService.isRunning.value
        if (running) check(prefs.edit().putLong(TARGET, target).commit()) else prefs.edit().remove(TARGET).commit()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            clearResume(context)
            throw e
        }
    }
    fun clearResume(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TARGET).apply()
    }
    @Suppress("DEPRECATION")
    suspend fun resumeIfUpdated(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val target = prefs.getLong(TARGET, 0)
        if (target == 0L || versionCode(context.packageManager.getPackageInfo(context.packageName, 0)) != target) return
        if (ProxyService.isRunning.value || ProxyController.startFromSavedSettings(context)) clearResume(context)
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val result = goAsync()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            try { UpdateInstaller.resumeIfUpdated(context.applicationContext) }
            catch (e: Exception) { Log.w("TgWsProxy", "[WARN] Proxy resume after update deferred", e) }
            finally { result.finish() }
        }
    }
}
