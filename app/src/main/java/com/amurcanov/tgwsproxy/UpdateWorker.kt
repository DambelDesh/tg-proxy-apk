package com.amurcanov.tgwsproxy

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

class UpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = SettingsStore(applicationContext)
        if (!store.autoUpdate.first()) return Result.success()
        val previous = store.updateLastCheckAt.first()
        val cached = store.updateLatestVersion.first()
        if (System.currentTimeMillis() - previous < 23L * 60 * 60 * 1000 &&
            !isNewerVersion(BuildConfig.VERSION_NAME, cached)) return Result.success()
        val release = fetchLatestReleaseInfo(BuildConfig.VERSION_NAME) ?: return Result.retry()
        store.saveUpdateState(System.currentTimeMillis(), release.versionTag, "")
        if (isNewerVersion(BuildConfig.VERSION_NAME, release.versionTag) && store.autoUpdate.first()) {
            if (store.updatePostponeVersion.first() == release.versionTag &&
                System.currentTimeMillis() < store.updatePostponeUntil.first()) return Result.success()
            try { UpdateInstaller.download(applicationContext, release) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("TgWsProxy", "[WARN] Background update download failed", e)
            }
        }
        return Result.success()
    }
    companion object {
        private const val NAME = "stable-release-check"
        private const val DOWNLOAD_NAME = "download-available-update"
        fun downloadAvailable(context: Context) {
            val request = OneTimeWorkRequestBuilder<UpdateWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(DOWNLOAD_NAME, ExistingWorkPolicy.KEEP, request)
        }
        fun schedule(context: Context, enabled: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (!enabled) { manager.cancelUniqueWork(NAME); manager.cancelUniqueWork(DOWNLOAD_NAME); return }
            val work = PeriodicWorkRequestBuilder<UpdateWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, work)
        }
    }
}
