package io.github.xororz.localdream.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.xororz.localdream.R

/**
 * Tells the person that a batch of tasks has run to its end. Batches take
 * minutes, so this is the only notice someone gets who has looked away from
 * the screen; it therefore makes a sound.
 */
object CompletionNotifier {
    private const val TAG = "CompletionNotifier"
    private const val CHANNEL_ID = "task_completion_channel"
    private const val NOTIFICATION_ID = 6

    /**
     * [done] and [failed] count the jobs of the batch by outcome. [fromWeb]
     * says whether it was started from the web page or on this phone, which
     * only changes the wording.
     */
    fun batchFinished(context: Context, done: Int, failed: Int, fromWeb: Boolean) {
        if (done + failed <= 0) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        // Created before every post: the first batch may run before anything
        // else had a chance to register it, and re-creating is harmless.
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.batch_done_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .build(),
                )
                enableVibration(true)
            },
        )
        val title = if (failed == 0) {
            context.getString(R.string.batch_done_title, done)
        } else {
            context.getString(R.string.batch_done_with_failures, done, failed)
        }
        val text = context.getString(
            if (fromWeb) R.string.batch_done_text_web else R.string.batch_done_text_phone,
        )
        val openApp = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    NOTIFICATION_ID,
                    openApp,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Notifications are turned off for the app; nothing to do.
            Log.i(TAG, "completion notification not shown: ${e.message}")
        }
    }
}
