package com.archie.phonesync

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** 背景待命的服務：通知列會一直有一個小圖示（Android 規定），同時顯示傳輸進度。 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var lastText = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        val n = build(Engine.ui.value)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(ID, n)
        watchWifi()
        Engine.start()
        scope.launch {
            Engine.ui.collectLatest { s ->
                val text = s.notifText()
                if (text != lastText) {
                    lastText = text
                    getSystemService(NotificationManager::class.java).notify(ID, build(s))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        Engine.stop()
        netCb?.let { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) }
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 連到「沒有網際網路」的 Wi-Fi（例如別人的熱點）時，Android 預設會把連線走行動網路，
     * 這樣找不到區網裡的手機。所以只要有 Wi-Fi，就讓這個 App 的連線都走 Wi-Fi。
     */
    private fun watchWifi() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        var current: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                current = network
                cm.bindProcessToNetwork(network)
                Engine.onNetworkChanged()
            }

            override fun onLost(network: Network) {
                if (current == network) {
                    current = null
                    cm.bindProcessToNetwork(null)
                    Engine.onNetworkChanged()
                }
            }
        }
        try {
            cm.registerNetworkCallback(req, cb)
            netCb = cb
        } catch (_: Exception) {
        }
    }

    private fun UiState.notifText(): String {
        val t = transfer
        return when {
            phase == Phase.PAUSED -> "已暫停同步"
            t != null -> (if (t.dir == Dir.SEND) "正在傳給 ${t.peerName}：" else "正在接收：") + "${t.file}　${t.percent}%"
            else -> {
                val on = peers.count { it.online }
                if (on > 0) "待命中・已連線 $on 支手機" else "待命中・等待其他手機連線"
            }
        }
    }

    private fun build(s: UiState): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle("手機同步")
            .setContentText(s.notifText())
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        s.transfer?.let { b.setProgress(100, it.percent, false) }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    companion object {
        const val CHANNEL = "sync"
        private const val ID = 7

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, SyncService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
