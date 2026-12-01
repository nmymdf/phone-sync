package com.archie.phonesync

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class SyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(TransferService.CHANNEL, "傳輸進度", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        Engine.init(this)
    }
}

