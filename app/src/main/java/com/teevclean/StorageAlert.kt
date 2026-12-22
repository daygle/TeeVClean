package com.teevclean

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/** What a storage check should do. */
enum class StorageAlertStep { NOTIFY, CLEAR, NOTHING }

/**
 * When the low storage alert shows: once as space runs low, then not again until some has been
 * freed. Many TVs sit just around the limit, so it only resets [RESET_MARGIN] below it.
 */
object StorageAlertRule {
    const val RESET_MARGIN = 0.03f

    fun next(usedFraction: Float, alreadyShown: Boolean): StorageAlertStep = when {
        usedFraction > LOW_SPACE_FRACTION -> if (alreadyShown) StorageAlertStep.NOTHING else StorageAlertStep.NOTIFY
        alreadyShown && usedFraction <= LOW_SPACE_FRACTION - RESET_MARGIN -> StorageAlertStep.CLEAR
        else -> StorageAlertStep.NOTHING
    }
}

/** Checks free space a few times a day while the alert is on. It only reads and notifies. */
class StorageAlertWorker(appContext: Context, workerParams: WorkerParameters) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        TeeVRepository(applicationContext).checkStorageAlert()
        return Result.success()
    }
}

/** The low storage notification; opening it opens TeeVClean. */
class StorageAlertNotifier(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    /** Whether Android would show the alert; the user can block it at any time. */
    fun isAllowed(): Boolean = manager.areNotificationsEnabled()

    /** Shows the alert, returning false when Android doesn't allow it. */
    fun show(freeBytes: Long): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!isAllowed()) return false
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.storage_alert))
                .build(),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(context.getString(R.string.storage_alert_title))
                .setContentText(context.getString(R.string.storage_alert_text, formatBytes(freeBytes)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        return true
    }

    fun clear() = manager.cancel(NOTIFICATION_ID)

    private companion object {
        const val CHANNEL = "low_storage"
        const val NOTIFICATION_ID = 1
    }
}
