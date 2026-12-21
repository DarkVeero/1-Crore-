package com.example.update

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.BuildConfig
import com.example.MainActivity
import com.example.R
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// Round 1 U-P2-2 (user, 28 Nov): when the app is closed or killed, a finished
// update download used to surface only through the system DownloadManager
// notification — nothing ever brought the install popup to the front. This
// receiver posts our own "Install now" notification; tapping it opens the
// app straight into the install dialog. The app-open path is already covered
// (ReadyToInstall sets showDialog = true; U-P2-5 re-attaches mid-download).
class UpdateDownloadCompleteReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_OPEN_UPDATE_INSTALL = "extra_open_update_install"
        private const val CHANNEL_ID = "one_crore_updates"
        private const val NOTIFICATION_ID = 7001

        /**
         * Round 30 Area A F4 (P3): retract the posted
         * "Update download complete" tray item.
         * Nothing ever cancelled 7001 — installing via
         * the dialog, a superseded release, or an
         * update check settling with nothing ready
         * left it in the tray, and tapping the stale
         * item opened the app to silence. Callers
         * cancel when the install path is taken or
         * the check settles with no APK ready.
         */
        /**
         * Round 33 Area A F7: may the 7001 install item
         * post? Only for a CURRENT expected release
         * (non-null, newer than installed) whose
         * download generation was neither cancelled
         * nor superseded while the async fingerprint
         * validation ran. A redelivered broadcast for
         * an installed/superseded download used to
         * resurrect the tray item: expected == null
         * passed matchesExpectedRelease, and nothing
         * re-checked cancel/generation after the hash.
         * Pure for tests.
         */
        internal fun shouldPostInstallNotification(
            expectedVersionCode: Int?,
            installedVersionCode: Int,
            generationAtStart: Long,
            currentGeneration: Long,
            generationCancelled: Boolean
        ): Boolean =
            expectedVersionCode != null &&
                expectedVersionCode >
                installedVersionCode &&
                !generationCancelled &&
                generationAtStart == currentGeneration

        // Round 34 Area A F5: recheck+post and
        // cancel-generation+cancel-notification
        // share ONE lock. Before, the receiver
        // rechecked generation/cancel, then posted
        // — a cancel landing between the recheck
        // and notify() cancelled a tray item that
        // did not exist yet, and the post then
        // resurrected 7001 for a cancelled
        // download. Now either the cancel block
        // runs first (recheck sees the cancelled
        // generation, nothing posts) or the post
        // runs first (the cancel block then
        // removes the posted item). The lock is a
        // plain monitor: cancelInstallNotification
        // re-entering it from the cancel block is
        // reentrant on the same thread.
        private val installNotificationLock = Any()

        fun cancelInstallNotification(context: Context) {
            synchronized(installNotificationLock) {
                runCatching {
                    NotificationManagerCompat
                        .from(context.applicationContext)
                        .cancel(NOTIFICATION_ID)
                }
            }
        }

        /**
         * Round 34 Area A F5: mark [generation]
         * cancelled and retract 7001 atomically
         * against the receiver's recheck+post.
         * [cancelNotification] is a seam for tests;
         * production passes the real retract.
         */
        internal fun cancelGenerationAndInstallNotification(
            context: Context,
            generation: Long,
            cancelNotification: () -> Unit = {
                cancelInstallNotification(context)
            }
        ) {
            synchronized(installNotificationLock) {
                AppUpdateManager
                    .cancelDownloadGeneration(generation)
                cancelNotification()
            }
        }

        /**
         * Round 34 Area A F5: evaluate [isCurrent]
         * and [post] inside the same lock the
         * cancel block takes, so no cancel can
         * slip between the recheck and the post.
         * Returns whether it posted. Internal for
         * tests.
         */
        internal fun postInstallNotificationIfCurrent(
            isCurrent: () -> Boolean,
            post: () -> Unit
        ): Boolean = synchronized(
            installNotificationLock
        ) {
            if (!isCurrent()) {
                false
            } else {
                post()
                true
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val downloadId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
        if (downloadId <= 0L) return
        val appContext = context.applicationContext
        // Fix 174 (Round 10 L5-P3-2): the expected release (size + SHA-256
        // from the cached version.json) lives behind a suspend DataStore
        // read, so the validation runs off the receiver's main thread via
        // goAsync — the notification is posted only after the fingerprint
        // check passes. A same-versionCode republish can no longer install
        // stale bytes via a notification tap.
        val pendingResult = goAsync()
        // Round 33 Area A F7: capture the download
        // generation before the async validation.
        val generationAtStart =
            AppUpdateManager.currentDownloadGeneration()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // Only our own update file counts — any other completed download is ignored.
                val expected = runCatching {
                    AppUpdateManager.getCachedAvailableUpdate(appContext)
                }.getOrNull()
                // Round 33 Area A F7: no current expected
                // release = installed / superseded /
                // cache cleared — never post (the null
                // fingerprint pass resurrected 7001).
                if (expected == null) return@launch
                findValidCompletedApk(appContext, downloadId, expected) ?: return@launch
                // Re-check after the hash validation: a
                // cancel or a fresh download landing
                // during it must not post for the old
                // one, and the expected release must
                // still be the current cached one.
                val expectedNow = runCatching {
                    AppUpdateManager.getCachedAvailableUpdate(appContext)
                }.getOrNull()
                // Round 34 Area A F5: recheck+post
                // under the shared lock — a cancel
                // between the recheck and notify()
                // used to resurrect 7001.
                postInstallNotificationIfCurrent(
                    isCurrent = {
                        shouldPostInstallNotification(
                            expectedVersionCode =
                                expectedNow?.versionCode,
                            installedVersionCode =
                                BuildConfig.VERSION_CODE,
                            generationAtStart =
                                generationAtStart,
                            currentGeneration =
                                AppUpdateManager
                                    .currentDownloadGeneration(),
                            generationCancelled =
                                AppUpdateManager
                                    .isDownloadGenerationCancelled(
                                        generationAtStart
                                    )
                        ) &&
                            expectedNow?.versionCode ==
                            expected.versionCode
                    },
                    post = {
                        postInstallNotification(appContext)
                    }
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun postInstallNotification(appContext: Context) {
        ensureNotificationChannel(appContext)
        if (!canPostNotifications(appContext)) return
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPDATE_INSTALL, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Update download complete")
            .setContentText("Tap to install the new version of 1 Crore.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        runCatching { NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification) }
    }

    // Fix 174 (Round 10 L5-P3-2): the fresh-download and remembered-APK
    // paths both validate the version.json fingerprint (size + SHA-256),
    // but this notification path only ran isValidApkFile — a
    // same-versionCode republish would install stale bytes via the tap.
    // `expected` is the cached release from version.json; null (no cached
    // update / older version.json without a fingerprint) keeps the old
    // package + signature check, never fails closed.
    private fun findValidCompletedApk(context: Context, downloadId: Long, expected: AppUpdateInfo? = null): File? {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        var status = -1
        var localUri: String? = null
        dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
            if (cursor.moveToFirst()) {
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val uriIndex = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                if (uriIndex >= 0) {
                    localUri = cursor.getString(uriIndex)
                }
            }
        }
        if (status != DownloadManager.STATUS_SUCCESSFUL) return null
        val uriFile = localUri?.let { runCatching { Uri.parse(it).path }.getOrNull() }?.let { File(it) }
            ?: return null
        val downloadsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        if (uriFile.parentFile?.canonicalPath != downloadsDir.canonicalPath) return null
        if (!uriFile.name.startsWith("1crore-update-") || !uriFile.name.endsWith(".apk")) return null
        if (!uriFile.exists() || uriFile.length() == 0L) return null
        if (!AppUpdateManager.isValidApkFile(context, uriFile)) return null
        return if (AppUpdateManager.matchesExpectedRelease(uriFile, expected, context)) uriFile else null
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.update_channel_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}
