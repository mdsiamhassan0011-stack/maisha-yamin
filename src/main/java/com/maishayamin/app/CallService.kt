package com.maishayamin.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** কথা চলার সময় অ্যাপ পেছনে থাকলেও মাইক চালু রাখে। */
class CallService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("call", "কথোপকথন", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, "call")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        fun open(code: Int, stop: Boolean): PendingIntent = PendingIntent.getActivity(
            this, code,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("stop_call", stop),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val n = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("কথা চলছে")
            .setContentText("ফিরে যেতে এখানে চাপুন")
            .setContentIntent(open(0, false))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "বন্ধ করুন", open(1, true))
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
