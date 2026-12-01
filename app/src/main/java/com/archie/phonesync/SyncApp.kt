package com.archie.phonesync

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class SyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(SyncService.CHANNEL, "同步狀態", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        Engine.init(this)
    }
}

/** 開機或 App 更新後自動在背景待命 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Engine.init(context)
        if (Engine.storageOk(context)) SyncService.start(context)
    }
}
