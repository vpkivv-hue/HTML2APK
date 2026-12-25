package app.htmlapk.maker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifier {
    private const val CH_RUN = "build_run"
    private const val CH_DONE = "build_done"
    const val ID_RUN = 1
    const val ID_DONE = 2

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUN, "बिल्ड प्रोग्रेस", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "बिल्ड नतीजा", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun open(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    fun running(ctx: Context, text: String): Notification =
        Notification.Builder(ctx, CH_RUN)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("APK बिल्ड")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(ctx))
            .build()

    fun update(ctx: Context, text: String) {
        try { ctx.getSystemService(NotificationManager::class.java).notify(ID_RUN, running(ctx, text)) } catch (e: Exception) { }
    }

    fun done(ctx: Context, title: String, text: String) {
        try {
            val n = Notification.Builder(ctx, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(open(ctx))
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(ID_DONE, n)
        } catch (e: Exception) { }
    }

    fun clearRunning(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java).cancel(ID_RUN) } catch (e: Exception) { }
    }
}
