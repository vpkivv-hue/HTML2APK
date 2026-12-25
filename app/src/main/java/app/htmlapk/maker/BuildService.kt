package app.htmlapk.maker

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** Does no work itself: it only keeps the app process alive (and shows a notification) while a ZIP build is monitored. */
class BuildService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifier.channels(this)
        val n = Notifier.running(this, intent?.getStringExtra("text") ?: "बिल्ड चल रही है…")
        startForeground(Notifier.ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        return START_NOT_STICKY
    }
}
