package app.flicky.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.flicky.MainActivity
import app.flicky.R

object UpdateNotifications {
    const val CHANNEL_ID = "updates"
    const val UPDATES_URI = "flicky://updates"
    private const val NOTIFICATION_ID = 1001
    private const val NOTIFICATION_ID_UPDATES_AVAILABLE = 1002

    private fun postNotification(context: Context, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }

    private fun updatesPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            data = Uri.parse(UPDATES_URI)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_updates),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notification_channel_updates_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun notifyResult(context: Context, updated: Int, failed: Int) {
        if (updated == 0 && failed == 0) return
        val text = when {
            updated > 0 && failed > 0 ->
                context.getString(R.string.notification_updated_and_failed, updated, failed)
            updated > 0 -> context.getString(R.string.notification_updated, updated)
            else -> context.getString(R.string.notification_update_failed, failed)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.nav_updates))
            .setContentText(text)
            .setContentIntent(updatesPendingIntent(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        postNotification(context, NOTIFICATION_ID, notification)
    }

    fun notifyUpdatesAvailable(context: Context, count: Int) {
        if (count <= 0) {
            cancelUpdatesAvailable(context)
            return
        }
        val text = context.resources.getQuantityString(
            R.plurals.notification_updates_available_count,
            count,
            count
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.notification_updates_available))
            .setContentText(text)
            .setContentIntent(updatesPendingIntent(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        postNotification(context, NOTIFICATION_ID_UPDATES_AVAILABLE, notification)
    }

    fun notifyNeedsConfirmation(context: Context, packageName: String, title: String, confirm: PendingIntent) {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.notification_needs_confirmation))
            .setContentIntent(confirm)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        postNotification(context, notificationIdFor(packageName), notification)
    }

    fun cancelNeedsConfirmation(context: Context, packageName: String) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(notificationIdFor(packageName))
        }
    }

    fun notificationIdFor(packageName: String): Int = packageName.hashCode()

    fun activeConfirmationIds(context: Context): Set<Int> {
        val active = runCatching {
            NotificationManagerCompat.from(context).activeNotifications.toList()
        }.getOrDefault(emptyList()).map { it.id }.toSet()
        return active - NOTIFICATION_ID - NOTIFICATION_ID_UPDATES_AVAILABLE
    }

    fun cancelUpdatesAvailable(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_UPDATES_AVAILABLE)
        }
    }
}
