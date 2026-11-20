package com.techbysh.phonebuddy.feature.image

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Drains the image queue. Remote jobs (upload, server wait, download) run as a foreground
 * `dataSync` job. On-device jobs (~40–80 s each on the reference phone) run as a regular worker:
 * no foreground-service type fits on-device ML inference (see docs/DECISIONS.md), and they fit
 * well within WorkManager's normal execution window.
 */
@HiltWorker
class ImageQueueWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val service: ImageJobService,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val foreground = service.hasRemoteWork()
        if (foreground) setForeground(info(0, 0))
        val charging = TAG_CHARGING in tags
        service.drain(charging) { _, step, total -> if (foreground) setForeground(info(step, total)) }
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info(0, 0)

    private fun info(step: Int, total: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Image generation", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("Generating image")
            .setContentText(if (total > 0) "Step $step of $total" else "Waiting for server…")
            .setProgress(total, step, total == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, n)
    }

    companion object {
        const val TAG_CHARGING = "charging"
        private const val CHANNEL = "images"
        private const val NOTIFICATION_ID = 5000
    }
}
