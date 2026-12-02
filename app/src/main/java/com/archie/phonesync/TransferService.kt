package com.archie.phonesync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 只在「正在傳檔」時存在的服務：讓關螢幕或切到別的 App 時也能傳完，通知列顯示進度。
 * 傳完就自動結束，平常不在背景跑。把 App 滑掉時，整個同步一起關閉。
 */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        val n = build(Engine.ui.value)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (e: Exception) {
            stopSelf(); return
        }
        scope.launch {
            Engine.ui.collectLatest { s ->
                val text = s.notifText()
                if (text != lastText) {
                    lastText = text
                    try {
                        getSystemService(NotificationManager::class.java).notify(ID, build(s))
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /** App 被滑掉：同步全部關閉 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Engine.stop()
        stopSelf()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun UiState.notifText(): String {
        val t = transfer ?: return "傳輸完成"
        return (if (t.dir == Dir.SEND) "正在傳給 ${t.peerName}：" else "正在接收：") + "${t.file}　${t.percent}%"
    }

    private fun build(s: UiState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("飛鴿傳書")
            .setContentText(s.notifText())
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        s.transfer?.let { b.setProgress(100, it.percent, false) }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    companion object {
        const val CHANNEL = "transfer"
        private const val ID = 7

        fun start(ctx: Context): Boolean = try {
            ctx.startForegroundService(Intent(ctx, TransferService::class.java)); true
        } catch (e: Exception) {
            false
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, TransferService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
