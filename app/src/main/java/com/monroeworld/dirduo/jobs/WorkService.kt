package com.monroeworld.dirduo.jobs

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.monroeworld.dirduo.App
import com.monroeworld.dirduo.MainActivity
import com.monroeworld.dirduo.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps transfers and device sharing running with the screen off. Stops itself when neither is happening. */
class WorkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("work", getString(R.string.channel_work), NotificationManager.IMPORTANCE_LOW))
        val app = application as App
        show(note(getString(R.string.working)))
        scope.launch {
            combine(app.jobs.jobs, app.jobs.finished, app.peers.sharing, app.web.info) { jobs, _, sharing, web -> Triple(jobs.count { it.active }, sharing, web != null) }
                .collect { (n, sharing, web) ->
                    if (n == 0 && !sharing && !web) stopSelf()
                    else nm.notify(1, note(if (n > 0) resources.getQuantityString(R.plurals.jobs_running, n, n) else getString(if (web) R.string.web_on else R.string.sharing_on)))
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun show(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    private fun note(text: String): Notification = Notification.Builder(this, "work")
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()
}
