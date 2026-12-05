package com.archie.phonesync

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 同步的核心：
 * - 每 15 秒看一次同步區有沒有變動
 * - 用區網廣播找到同一組配對的手機（家裡 Wi-Fi 或熱點都可以）
 * - 「拉」的方式同步：向對方要檔案清單，缺什麼就下載什麼；自己有變動時通知對方來拉
 * 所有修改檔案清單的動作都在同一條工作執行緒上做，不會互相打架。
 */
@SuppressLint("StaticFieldLeak")
object Engine {
    private const val TAG = "PhoneSync"
    private const val SCAN_MS = 15_000L
    private const val TRASH_DAYS = 30L
    private const val DAY = 24 * 3600 * 1000L

    lateinit var app: Context
        private set
    lateinit var store: Store
        private set

    val ui = MutableStateFlow(UiState())

    @Volatile private var index: Map<String, FileEntry> = emptyMap()
    @Volatile private var tombs: Map<String, Tomb> = emptyMap()
    @Volatile private var trash: List<TrashItem> = emptyList()
    private val peers = ConcurrentHashMap<String, Peer>()

    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val beaconNow = Channel<Unit>(Channel.CONFLATED)
    private val pullQueue: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 這次不同步的裝置（點掉的小卡片）。每次打開 App 都是全部勾選 */
    private val excluded: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** 對方只想跟我同步（有點掉別台）：從它拿到新檔後不再轉告其他裝置 */
    private val noRelay: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * 點選裝置：全部勾選時點一台 → 只跟這台同步；之後再點別台 → 加進來；
     * 點已選的 → 拿掉（全拿掉就回到全部）。
     */
    fun toggleSelected(id: String) {
        val all = peers.keys.toSet()
        when {
            !picking -> {
                picking = true; excluded += all - id
            }
            id in excluded -> excluded -= id
            else -> {
                excluded += id
                if (all.all { it in excluded }) {
                    excluded.clear(); picking = false
                }
            }
        }
        refreshUi()
    }

    /** 是否正在挑選（false = 全部） */
    @Volatile private var picking = false

    fun selectAll() {
        excluded.clear(); picking = false; refreshUi()
    }
    private val manual = AtomicBoolean(false)

    @Volatile private var transfer: Transfer? = null
    @Volatile private var scanning = false
    @Volatile private var message: Pair<String, Long>? = null
    @Volatile private var lastTrashPurge = 0L

    private var jobs = mutableListOf<Job>()
    @Volatile private var running = false
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null

    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var inited = false

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        app = ctx.applicationContext
        store = Store(app)
        index = store.loadIndex()
        tombs = store.loadTombs()
        trash = store.loadTrash()
        store.loadPeers().forEach { (id, p) -> if (id !in store.blocked) peers[id] = p }
        val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonesync:wifi").apply { setReferenceCounted(true) }
        multicastLock = wm.createMulticastLock("phonesync:mc").apply { setReferenceCounted(false) }
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonesync:cpu").apply { setReferenceCounted(true) }
        refreshUi()
    }

    // ================= 開啟 / 關閉同步 =================

    /** 同步是否開著（打開 App 就開；按「關閉同步」或滑掉 App 就關） */
    val isOn get() = running

    /** 傳輸中暫停（只在這次開著的期間有效） */
    @Volatile var paused = false
        private set

    private var netCb: ConnectivityManager.NetworkCallback? = null
    @Volatile private var fgsOn = false
    @Volatile private var idleTicks = 0

    fun start() {
        if (running) return
        running = true
        paused = false
        try {
            multicastLock?.acquire()
        } catch (_: Exception) {
        }
        watchWifi()
        jobs += scope.launch { serverLoop() }
        jobs += scope.launch { udpListenLoop() }
        jobs += scope.launch { beaconLoop() }
        jobs += scope.launch(worker) { workLoop() }
        jobs += scope.launch {
            while (isActive) {
                refreshUi(); keepAliveWhileTransferring(); delay(2000)
            }
        }
        wake.trySend(Unit)
        refreshUi()
    }

    fun stop() {
        if (!running) return
        running = false
        transfer = null
        pullQueue.clear()
        manual.set(false)
        jobs.forEach { it.cancel() }
        jobs.clear()
        try {
            server?.close()
        } catch (_: Exception) {
        }
        try {
            udp?.close()
        } catch (_: Exception) {
        }
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        unwatchWifi()
        holdLocks(false)
        if (fgsOn) {
            fgsOn = false; TransferService.stop(app)
        }
        refreshUi()
    }

    /** 正在傳檔時：就算關螢幕或切到別的 App，也先傳完（通知列暫時顯示進度）；傳完就收掉 */
    private fun keepAliveWhileTransferring() {
        if (transfer != null) {
            idleTicks = 0
            if (!fgsOn) fgsOn = TransferService.start(app)
        } else if (fgsOn && ++idleTicks >= 2) {
            fgsOn = false
            TransferService.stop(app)
        }
    }

    /**
     * 連到「沒有網際網路」的 Wi-Fi（例如別人的熱點）時，Android 預設會把連線走行動網路，
     * 這樣找不到區網裡的手機。所以只要有 Wi-Fi，就讓這個 App 的連線都走 Wi-Fi。
     */
    private fun watchWifi() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            @Volatile var current: Network? = null
            override fun onAvailable(network: Network) {
                current = network
                cm.bindProcessToNetwork(network)
                onNetworkChanged()
            }

            override fun onLost(network: Network) {
                if (current == network) {
                    current = null
                    cm.bindProcessToNetwork(null)
                    onNetworkChanged()
                }
            }
        }
        try {
            cm.registerNetworkCallback(req, cb)
            netCb = cb
        } catch (_: Exception) {
        }
    }

    private fun unwatchWifi() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        netCb?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        netCb = null
        try {
            cm.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
    }

    /** 網路換了（連上 Wi-Fi、開熱點）：重開廣播接收、馬上找一次手機 */
    fun onNetworkChanged() {
        try {
            udp?.close()
        } catch (_: Exception) {
        }
        beaconNow.trySend(Unit)
        wake.trySend(Unit)
    }

    // ================= 畫面上的按鈕 =================

    fun syncNow() {
        if (!running) start()
        paused = false
        manual.set(true)
        wake.trySend(Unit)
        beaconNow.trySend(Unit)
        refreshUi()
    }

    fun togglePause() {
        paused = !paused
        if (!paused) syncNow() else refreshUi()
    }

    fun setOn(on: Boolean) {
        if (on) start() else stop()
    }

    fun setPropagateDelete(v: Boolean) {
        store.propagateDelete = v; refreshUi()
    }

    fun rename(name: String) {
        store.deviceName = name
        beaconNow.trySend(Unit)
        refreshUi()
    }

    fun changeFolder(dir: File) = scope.launch(worker) {
        if (dir.absolutePath == store.syncDir.absolutePath) return@launch
        store.syncDir = dir
        store.resetFolderData()
        index = emptyMap(); tombs = emptyMap(); trash = emptyList()
        dir.mkdirs()
        refreshUi()
        wake.trySend(Unit)
    }

    fun removePeers(ids: Set<String>) {
        store.blocked = store.blocked + ids
        ids.forEach { peers.remove(it) }
        store.savePeers(peers)
        refreshUi()
    }

    /**
     * 自己的配對 QR Code 內容：金鑰、編號、是否已有配對的手機、目前的 IP、名稱。
     * 誰掃誰都可以：已經有配對手機的一方保留原本那一組，另一方加入。
     */
    fun pairCode(): String =
        listOf(
            "ARCHIESYNC2", store.groupKey, store.deviceId, if (peers.isEmpty()) "0" else "1",
            localIps().joinToString(","), store.deviceName.replace('|', ' '),
        ).joinToString("|")

    /** 掃到別支手機的 QR Code。回傳 null 表示不是本 App 的 QR Code */
    fun pairWith(code: String): String? {
        val p = code.trim().split('|')
        val ok1 = p.size >= 4 && p[0] == "ARCHIESYNC1"
        val ok2 = p.size >= 6 && p[0] == "ARCHIESYNC2"
        if ((!ok1 && !ok2) || p[1].length < 16) return null
        val key = p[1]
        val id = p[2]
        val theyHave = ok2 && p[3] == "1"
        val ips = if (ok2) p[4].split(',').filter { it.isNotBlank() } else emptyList()
        val name = if (ok2) p.drop(5).joinToString("|") else p.drop(3).joinToString("|")
        if (id == store.deviceId) return null
        if (!running) start()
        store.blocked = store.blocked - id
        val weHave = peers.keys.any { it != id }
        if (weHave && !theyHave && ips.isNotEmpty()) {
            // 我這邊已經有一組：請對方加入我這組
            showMessage("正在跟「$name」配對…")
            scope.launch { inviteJoin(key, id, name, ips) }
        } else {
            if (key != store.groupKey) store.groupKey = key
            peers[id] = (peers[id] ?: Peer(id, name)).copy(name = name)
            store.savePeers(peers)
            showMessage("已配對：$name，正在尋找對方…")
            beaconNow.trySend(Unit)
        }
        refreshUi()
        return name
    }

    private fun inviteJoin(theirKey: String, theirId: String, name: String, ips: List<String>) {
        val ts = System.currentTimeMillis()
        val me = store.deviceId
        val req = JSONObject().put("op", "join").put("id", me).put("ts", ts).put("p", "").put("off", 0)
            .put("name", store.deviceName).put("newkey", store.groupKey)
            .put("mac", Net.sign(theirKey, "join", me, ts, "", 0))
        for (ip in ips) {
            try {
                Net.open(ip, req, connectMs = 3000, readMs = 8000).use { c ->
                    if (c.header.optBoolean("ok")) {
                        peers[theirId] = Peer(theirId, c.header.optString("name", name), ip, System.currentTimeMillis())
                        store.savePeers(peers)
                        showMessage("已配對：$name")
                        beaconNow.trySend(Unit)
                        return
                    }
                }
            } catch (e: Exception) {
                Log.i(TAG, "join $ip: $e")
            }
        }
        showMessage("配對失敗：找不到「$name」。請確認兩邊連同一個 Wi-Fi 或熱點，再掃一次。")
    }

    private fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (e: Exception) {
        emptyList()
    }

    fun restore(ids: Set<String>) = scope.launch(worker) {
        val root = store.syncDir
        val keep = mutableListOf<TrashItem>()
        var n = 0
        for (t in trash) {
            if (t.id !in ids) {
                keep += t; continue
            }
            val src = File(root, "${SyncFiles.TRASH_DIR}/${t.id}/${t.name}")
            if (!src.exists()) continue
            var dest = File(root, t.path)
            if (dest.exists()) {
                val base = dest.nameWithoutExtension
                val ext = dest.extension.let { if (it.isEmpty()) "" else ".$it" }
                var i = 1
                do {
                    dest = File(dest.parentFile, "$base (還原${if (i > 1) i else ""})$ext"); i++
                } while (dest.exists())
            }
            dest.parentFile?.mkdirs()
            if (moveFile(src, dest)) {
                src.parentFile?.delete()
                mediaScan(dest)
                n++
            } else keep += t
        }
        trash = keep
        store.saveTrash(trash)
        if (n > 0) showMessage("已還原 $n 個檔案")
        refreshUi()
        wake.trySend(Unit)
    }

    fun deleteForever(ids: Set<String>) = scope.launch(worker) {
        val root = store.syncDir
        trash.filter { it.id in ids }.forEach { File(root, "${SyncFiles.TRASH_DIR}/${it.id}").deleteRecursively() }
        trash = trash.filter { it.id !in ids }
        store.saveTrash(trash)
        refreshUi()
    }

    // ================= 主要工作迴圈 =================

    private suspend fun workLoop() {
        while (running) {
            withTimeoutOrNull(SCAN_MS) { wake.receive() }
            if (!running) break
            try {
                if (paused) {
                    manual.set(false); pullQueue.clear(); refreshUi(); continue
                }
                if (!storageOk(app)) {
                    refreshUi(); continue
                }
                val root = store.syncDir
                if (!root.exists()) root.mkdirs()
                ensureHiddenDirs(root)

                val isManual = manual.getAndSet(false)
                val localChanged = scanLocal()
                purgeTrash()

                val noneSelected = isManual && peers.isNotEmpty() && peers.keys.all { it in excluded }
                var online = peers.values.filter { it.online && it.ip != null && it.id !in excluded }
                if (isManual && online.isEmpty() && !noneSelected) {
                    // 剛打開 App 時可能還沒找到對方，多等幾秒
                    for (k in 0 until 8) {
                        beaconNow.trySend(Unit)
                        delay(1000)
                        online = peers.values.filter { it.online && it.ip != null && it.id !in excluded }
                        if (online.isNotEmpty() || !running) break
                    }
                }
                val targets = LinkedHashSet<String>()
                targets += pullQueue.toList().also { pullQueue.removeAll(it.toSet()) }
                if (isManual) targets += online.map { it.id }

                val changedFrom = mutableSetOf<String>()
                var allOk = true
                for (id in targets) {
                    if (paused || !running) break
                    val p = peers[id] ?: continue
                    if (p.ip == null) continue
                    when (pullFrom(p)) {
                        PullResult.CHANGED -> changedFrom += id
                        PullResult.FAILED -> allOk = false
                        PullResult.SAME -> {}
                    }
                }

                // 按了才同步：按的那支通知勾選的裝置來拉；收到新檔的再轉告其他裝置（對方有指定對象時不轉告）
                val relayFrom = changedFrom - noRelay
                noRelay.removeAll(targets)
                when {
                    isManual -> notifyPeers(exclude = excluded.toSet(), onlyMe = excluded.isNotEmpty())
                    relayFrom.isNotEmpty() -> notifyPeers(exclude = changedFrom + excluded)
                }
                if (noneSelected) {
                    showMessage("請至少勾選一台要同步的裝置")
                } else if (isManual && online.isEmpty()) {
                    showMessage("找不到其他裝置。請在另一邊也打開「飛鴿傳書」，並連同一個 Wi-Fi 或熱點。")
                }
                if (localChanged) Log.i(TAG, "local changed")
                if (targets.isNotEmpty() && allOk) store.lastSync = System.currentTimeMillis()
            } catch (e: Exception) {
                Log.w(TAG, "work", e)
            }
            refreshUi()
        }
    }

    /** 掃描本機同步區，回傳是否有變動 */
    private fun scanLocal(): Boolean {
        scanning = index.isEmpty()
        if (scanning) refreshUi()
        val now = System.currentTimeMillis()
        val r = try {
            SyncFiles.scan(store.syncDir, index, now) { !running }
        } finally {
            scanning = false
        }
        if (r == null) return false
        val t = tombs.toMutableMap()
        var tombChanged = false
        for (e in r.removed) {
            t[e.path] = Tomb(e.path, e.hash, now, store.propagateDelete); tombChanged = true
        }
        for (p in r.index.keys) if (t.remove(p) != null) tombChanged = true
        // 太舊的刪除紀錄清掉（半年）
        t.values.filter { now - it.deletedAt > 180 * DAY }.forEach { t.remove(it.path); tombChanged = true }
        val indexChanged = r.changed > 0 || r.index.size != index.size || r.index.values.any { index[it.path] != it }
        index = r.index
        if (indexChanged) store.saveIndex(index)
        if (tombChanged) {
            tombs = t; store.saveTombs(tombs)
        }
        if (r.unsettled) scope.launch {
            delay(SyncFiles.SETTLE_MS + 500); wake.trySend(Unit)
        }
        return r.changed > 0
    }

    private enum class PullResult { SAME, CHANGED, FAILED }

    /** 向一支手機要清單，把缺的、較新的抓回來；對方設定「刪除也同步」刪掉的，也在這裡處理 */
    private fun pullFrom(peer: Peer): PullResult {
        val ip = peer.ip ?: return PullResult.FAILED
        val listing = try {
            Net.open(ip, request("list")).use { c ->
                if (!c.header.optBoolean("ok")) return PullResult.FAILED
                JSONObject(String(Net.readBody(c.ins, c.header.getInt("len")), Charsets.UTF_8))
            }
        } catch (e: Exception) {
            Log.w(TAG, "list ${peer.name}", e)
            return PullResult.FAILED
        }
        val name = listing.optString("name", peer.name)
        if (name != peer.name) {
            peers[peer.id] = (peers[peer.id] ?: peer).copy(name = name); store.savePeers(peers)
        }
        val remote = listing.getJSONArray("files").mapObjects { FileEntry.from(it) }
        val remoteTombs = listing.getJSONArray("tombs").mapObjects { Tomb.from(it) }
        val root = store.syncDir
        var changed = false

        // 1) 對方刪掉、而且要求一起刪的 → 這邊放進回收區
        for (t in remoteTombs) {
            if (!t.propagate || !SyncFiles.safe(t.path)) continue
            val l = index[t.path] ?: continue
            if (l.hash != t.hash && l.vtime > t.deletedAt) continue
            val f = File(root, t.path)
            if (f.exists() && !(f.length() == l.size && f.lastModified() == l.mtime)) continue
            if (!f.exists() || toTrash(f, t.path, "被「$name」刪除")) {
                index = index - t.path
                tombs = tombs + (t.path to Tomb(t.path, l.hash, t.deletedAt, false))
                changed = true
            }
        }
        if (changed) {
            store.saveIndex(index); store.saveTombs(tombs)
        }

        // 2) 缺的或對方比較新的 → 下載
        val need = remote.filter { shouldDownload(it) }
        var i = 0
        var failed = false
        for (e in need) {
            i++
            if (paused || !running) break
            when (download(peer.copy(name = name), ip, e, i, need.size)) {
                true -> changed = true
                false -> failed = true
                null -> {}
            }
        }
        transfer = null
        refreshUi()
        return when {
            changed -> PullResult.CHANGED
            failed -> PullResult.FAILED
            else -> PullResult.SAME
        }
    }

    private fun shouldDownload(e: FileEntry): Boolean {
        if (!SyncFiles.safe(e.path)) return false
        val l = index[e.path]
        if (l != null) return l.hash != e.hash && e.vtime > l.vtime
        val t = tombs[e.path]
        if (t != null && (t.hash == e.hash || e.vtime <= t.deletedAt)) return false // 這邊刪掉的，不再傳回來
        return true
    }

    /** 下載一個檔案（可接續上次斷掉的地方）。true=成功 false=失敗 null=這次先略過 */
    private fun download(peer: Peer, ip: String, e: FileEntry, idx: Int, count: Int): Boolean? {
        val root = store.syncDir
        val target = File(root, e.path)
        val local = index[e.path]
        // 這邊的檔案正在被改（還沒進清單），先不要動它
        if (target.exists() && (local == null || target.length() != local.size || target.lastModified() != local.mtime)) return null

        val tmpDir = File(root, SyncFiles.TMP_DIR).apply { mkdirs() }
        val part = File(tmpDir, Crypto.sha1(e.path + "|" + e.hash).take(24) + ".part")
        var off = if (part.exists()) part.length() else 0L
        if (off > e.size) {
            part.delete(); off = 0
        }
        val started = System.currentTimeMillis()
        transfer = Transfer(Dir.RECV, peer.name, e.path.substringAfterLast('/'), off, e.size, idx, count, started, off)
        refreshUi()
        holdLocks(true)
        try {
            if (off < e.size) {
                Net.open(ip, request("get", e.path, off).put("i", idx).put("n", count), readMs = 30000).use { c ->
                    val h = c.header
                    if (!h.optBoolean("ok") || h.optString("hash") != e.hash) {
                        Log.i(TAG, "get refused ${e.path}: ${h.optString("err")}")
                        return false
                    }
                    var remaining = h.getLong("len")
                    if (remaining != e.size - off) {
                        part.delete(); return false
                    }
                    FileOutputStream(part, off > 0).use { out ->
                        val buf = ByteArray(1 shl 16)
                        var done = off
                        var lastUi = 0L
                        while (remaining > 0) {
                            if (paused || !running) throw IOException("已暫停")
                            val n = c.ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n < 0) throw IOException("連線中斷")
                            out.write(buf, 0, n)
                            remaining -= n
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 300) {
                                lastUi = now
                                transfer = transfer?.copy(done = done)
                                refreshUi()
                            }
                        }
                    }
                }
            }
            transfer = transfer?.copy(done = e.size)
            refreshUi()
            if (part.length() != e.size || Crypto.sha256(part) != e.hash) {
                part.delete(); return false
            }
            // 舊版本先放進回收區，再把新檔放到位
            if (target.exists() && !toTrash(target, e.path, "被「${peer.name}」的新版本取代")) return false
            target.parentFile?.mkdirs()
            if (!moveFile(part, target)) return false
            index = index + (e.path to FileEntry(e.path, target.length(), target.lastModified(), e.hash, e.vtime))
            if (tombs.containsKey(e.path)) {
                tombs = tombs - e.path; store.saveTombs(tombs)
            }
            store.saveIndex(index)
            mediaScan(target)
            return true
        } catch (ex: Exception) {
            Log.w(TAG, "download ${e.path}", ex)
            return false
        } finally {
            holdLocks(false)
        }
    }

    private fun notifyPeers(exclude: Set<String>, onlyMe: Boolean = false) {
        val list = peers.values.filter { it.online && it.ip != null && it.id !in exclude }
        for (p in list) scope.launch {
            try {
                Net.open(p.ip!!, request("notify").put("nr", onlyMe), readMs = 5000).use { }
            } catch (e: Exception) {
                Log.i(TAG, "notify ${p.name}: $e")
            }
        }
    }

    private fun request(op: String, path: String = "", off: Long = 0): JSONObject {
        val ts = System.currentTimeMillis()
        val id = store.deviceId
        return JSONObject().put("op", op).put("id", id).put("ts", ts).put("p", path).put("off", off)
            .put("name", store.deviceName).put("mac", Net.sign(store.groupKey, op, id, ts, path, off))
    }

    // ================= 伺服器：讓別支手機來拿檔案 =================

    private suspend fun serverLoop() {
        while (running) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(Net.TCP_PORT))
                server = ss
                while (running) {
                    val s = ss.accept()
                    scope.launch { serve(s) }
                }
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "server", e); delay(3000)
                }
            } finally {
                try {
                    server?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun serve(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 30000
                sock.tcpNoDelay = true
                val ins = sock.getInputStream().buffered(1 shl 16)
                val out = sock.getOutputStream().buffered(1 shl 16)
                val h = Net.readHeader(ins)
                val op = h.optString("op")
                val id = h.optString("id")
                val ts = h.optLong("ts")
                val path = h.optString("p")
                val off = h.optLong("off")
                val ok = id.isNotEmpty() && id != store.deviceId && id !in store.blocked &&
                    h.optString("mac") == Net.sign(store.groupKey, op, id, ts, path, off)
                if (!ok) {
                    Net.writeHeader(out, JSONObject().put("ok", false).put("err", "not_paired")); return
                }
                val ip = (sock.inetAddress as? InetAddress)?.hostAddress
                seePeer(id, h.optString("name", "手機"), ip)
                when (op) {
                    "list" -> {
                        val body = JSONObject()
                            .put("name", store.deviceName)
                            .put("files", index.values.toList().toJsonArray())
                            .put("tombs", tombs.values.toList().tombsToJson())
                            .toString().toByteArray(Charsets.UTF_8)
                        Net.writeHeader(out, JSONObject().put("ok", true).put("len", body.size))
                        out.write(body); out.flush()
                    }
                    "get" -> serveFile(out, path, off, peers[id]?.name ?: "手機", h.optInt("i", 1), h.optInt("n", 1))
                    "join" -> {
                        // 對方掃了我的 QR Code，而且對方已經有一組：我加入對方那一組
                        val nk = h.optString("newkey")
                        if (nk.length >= 16) store.groupKey = nk
                        Net.writeHeader(out, JSONObject().put("ok", true).put("name", store.deviceName))
                        showMessage("已配對：${h.optString("name", "手機")}")
                        beaconNow.trySend(Unit)
                    }
                    "rekey" -> {
                        // 同一組的成員換了新密碼（兩組合併）：我也跟著換
                        val nk = h.optString("newkey")
                        if (nk.length >= 16) store.adoptKey(nk, h.optLong("ks", System.currentTimeMillis()))
                        Net.writeHeader(out, JSONObject().put("ok", true).put("name", store.deviceName))
                        beaconNow.trySend(Unit)
                    }
                    "notify" -> {
                        Net.writeHeader(out, JSONObject().put("ok", true))
                        if (!paused) {
                            if (h.optBoolean("nr")) noRelay += id
                            pullQueue += id; wake.trySend(Unit)
                        }
                    }
                    else -> Net.writeHeader(out, JSONObject().put("ok", true).put("name", store.deviceName))
                }
                Unit
            } catch (e: Exception) {
                Log.i(TAG, "serve: $e")
            }
        }
    }

    private fun serveFile(out: java.io.OutputStream, path: String, off: Long, peerName: String, idx: Int, count: Int) {
        val e = index[path]
        val f = File(store.syncDir, path)
        val err = when {
            paused -> "paused"
            !SyncFiles.safe(path) || e == null -> "gone"
            !f.exists() || f.length() != e.size || f.lastModified() != e.mtime -> "changed"
            off < 0 || off > e.size -> "range"
            else -> null
        }
        if (err != null || e == null) {
            Net.writeHeader(out, JSONObject().put("ok", false).put("err", err))
            if (err == "changed") wake.trySend(Unit)
            return
        }
        Net.writeHeader(out, JSONObject().put("ok", true).put("len", e.size - off).put("hash", e.hash))
        val t0 = Transfer(Dir.SEND, peerName, f.name, off, e.size, idx, count, System.currentTimeMillis(), off)
        transfer = t0
        refreshUi()
        holdLocks(true)
        try {
            f.inputStream().use { ins ->
                if (off > 0) {
                    var skipped = 0L
                    while (skipped < off) {
                        val k = ins.skip(off - skipped)
                        if (k <= 0) throw IOException("skip")
                        skipped += k
                    }
                }
                val buf = ByteArray(1 shl 16)
                var done = off
                var lastUi = 0L
                while (true) {
                    if (paused || !running) throw IOException("已暫停")
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) {
                        lastUi = now
                        transfer = t0.copy(done = done)
                        refreshUi()
                    }
                }
                out.flush()
            }
        } finally {
            holdLocks(false)
            if (transfer?.let { it.dir == Dir.SEND && it.file == t0.file } == true) transfer = null
            refreshUi()
        }
    }

    // ================= 找手機：區網廣播 =================

    private fun seePeer(id: String, name: String, ip: String?): Boolean {
        val old = peers[id]
        val wasOnline = old?.online == true
        val p = (old ?: Peer(id, name)).copy(name = name, ip = ip ?: old?.ip, lastSeen = System.currentTimeMillis())
        peers[id] = p
        if (old == null || old.name != name || old.ip != p.ip) store.savePeers(peers)
        if (!wasOnline) {
            refreshUi()
            // 不自動同步：只有按「立即同步」或對方通知時才傳
        }
        return wasOnline
    }

    private suspend fun udpListenLoop() {
        val buf = ByteArray(4096)
        while (running) {
            try {
                val sock = DatagramSocket(null)
                sock.reuseAddress = true
                sock.broadcast = true
                sock.bind(InetSocketAddress(Net.UDP_PORT))
                udp = sock
                while (running) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    try {
                        handleBeacon(JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8)), pkt.address)
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                if (running) delay(1500)
            } finally {
                try {
                    udp?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleBeacon(j: JSONObject, from: InetAddress) {
        val id = j.optString("id")
        if (j.optString("t") != "b" || id.isEmpty() || id == store.deviceId || id in store.blocked) return
        val ts = j.optLong("ts")
        val mac = j.optString("mac")
        if (mac != Crypto.hmac(store.groupKey, "b|$id|$ts")) {
            // 對方還在用我以前的密碼：比較誰的比較新，舊的那邊改用新的，整組合回一起
            val oldKey = store.oldKeys.firstOrNull { mac == Crypto.hmac(it, "b|$id|$ts") } ?: return
            mergeGroups(id, j.optString("name", "手機"), from.hostAddress, oldKey, j.optLong("ks"))
            return
        }
        val wasOnline = seePeer(id, j.optString("name", "手機"), from.hostAddress)
        // 第一次看到對方：直接回一個，讓對方也馬上知道我在哪（熱點時特別需要）
        if (!wasOnline && j.optInt("r") == 0) scope.launch { sendBeacon(listOf(from), reply = true) }
    }

    private val lastRekey = ConcurrentHashMap<String, Long>()

    private fun mergeGroups(id: String, name: String, ip: String?, theirKey: String, theirSince: Long) {
        val now = System.currentTimeMillis()
        if (now - (lastRekey[id] ?: 0) < 30_000) return
        lastRekey[id] = now
        if (theirSince > store.keySince) {
            // 對方那組比較新：我改用對方的密碼
            store.adoptKey(theirKey, theirSince)
            Log.i(TAG, "adopt newer key from $name")
            beaconNow.trySend(Unit)
            return
        }
        // 我這組比較新：請對方改用我的密碼
        if (ip == null) return
        scope.launch {
            try {
                val ts = System.currentTimeMillis()
                val me = store.deviceId
                val req = JSONObject().put("op", "rekey").put("id", me).put("ts", ts).put("p", "").put("off", 0)
                    .put("name", store.deviceName).put("newkey", store.groupKey).put("ks", store.keySince)
                    .put("mac", Net.sign(theirKey, "rekey", me, ts, "", 0))
                Net.open(ip, req, connectMs = 3000, readMs = 8000).use { c ->
                    if (c.header.optBoolean("ok")) {
                        Log.i(TAG, "rekeyed $name"); beaconNow.trySend(Unit)
                    }
                }
            } catch (e: Exception) {
                Log.i(TAG, "rekey $name: $e")
            }
        }
    }

    private suspend fun beaconLoop() {
        while (running) {
            try {
                sendBeacon(beaconTargets(), reply = false)
            } catch (e: Exception) {
                Log.i(TAG, "beacon: $e")
            }
            withTimeoutOrNull(5000) { beaconNow.receive() }
        }
    }

    private fun sendBeacon(targets: List<InetAddress>, reply: Boolean) {
        val ts = System.currentTimeMillis()
        val id = store.deviceId
        val msg = JSONObject().put("t", "b").put("id", id).put("ts", ts).put("name", store.deviceName)
            .put("r", if (reply) 1 else 0).put("ks", store.keySince).put("mac", Crypto.hmac(store.groupKey, "b|$id|$ts"))
            .toString().toByteArray(Charsets.UTF_8)
        DatagramSocket().use { s ->
            s.broadcast = true
            for (a in targets) try {
                s.send(DatagramPacket(msg, msg.size, a, Net.UDP_PORT))
            } catch (_: Exception) {
            }
        }
    }

    /** 廣播到每個網路介面（Wi-Fi、熱點），也直接送給閘道（熱點主機）和已知的手機 */
    private fun beaconTargets(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    if (ia.address is Inet4Address) ia.broadcast?.let { out += it }
                }
            }
        } catch (_: Exception) {
        }
        try {
            out += InetAddress.getByName("255.255.255.255")
        } catch (_: Exception) {
        }
        try {
            val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val gw = wm.dhcpInfo?.gateway ?: 0
            if (gw != 0) {
                out += InetAddress.getByAddress(
                    byteArrayOf((gw and 0xff).toByte(), (gw shr 8 and 0xff).toByte(), (gw shr 16 and 0xff).toByte(), (gw shr 24 and 0xff).toByte()),
                )
            }
        } catch (_: Exception) {
        }
        peers.values.mapNotNull { it.ip }.forEach {
            try {
                out += InetAddress.getByName(it)
            } catch (_: Exception) {
            }
        }
        return out.toList()
    }

    // ================= 回收區 =================

    private fun toTrash(f: File, rel: String, reason: String): Boolean {
        val root = store.syncDir
        val now = System.currentTimeMillis()
        val id = "${now}_${(1000..9999).random()}"
        val dir = File(root, "${SyncFiles.TRASH_DIR}/$id").apply { mkdirs() }
        val size = f.length()
        if (!moveFile(f, File(dir, f.name))) return false
        trash = trash + TrashItem(id, rel, now, reason, size)
        store.saveTrash(trash)
        mediaScan(f)
        return true
    }

    private fun purgeTrash() {
        val now = System.currentTimeMillis()
        if (now - lastTrashPurge < 3600_000L) return
        lastTrashPurge = now
        val root = store.syncDir
        val old = trash.filter { now - it.deletedAt > TRASH_DAYS * DAY }
        if (old.isNotEmpty()) {
            old.forEach { File(root, "${SyncFiles.TRASH_DIR}/${it.id}").deleteRecursively() }
            trash = trash - old.toSet()
            store.saveTrash(trash)
        }
        // 回收區裡被手動刪掉的，清單也拿掉
        val gone = trash.filter { !File(root, "${SyncFiles.TRASH_DIR}/${it.id}/${it.name}").exists() }
        if (gone.isNotEmpty()) {
            trash = trash - gone.toSet(); store.saveTrash(trash)
        }
        // 很久沒接完的半成品
        File(root, SyncFiles.TMP_DIR).listFiles()?.forEach { if (now - it.lastModified() > 7 * DAY) it.delete() }
    }

    /**
     * 把挑選或分享進來的檔案複製到同步區（同名就自動改名，不覆蓋），完成後自動同步。
     * 檔案剛寫好要等幾秒才算「放好了」，所以稍等一下再按同步。
     */
    fun importUris(ctx: Context, uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        if (!storageOk(app)) {
            showMessage("還沒允許存取檔案，請先到「設定」完成授權"); return
        }
        val cr = ctx.applicationContext.contentResolver
        showMessage("正在加入 ${uris.size} 個檔案…")
        scope.launch {
            val root = store.syncDir.apply { mkdirs() }
            var ok = 0
            for (u in uris) {
                try {
                    var name = "檔案"
                    cr.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let { name = it }
                    }
                    name = name.replace('/', '_').trimStart('.').ifEmpty { "檔案" }
                    val dest = uniqueFile(File(root, name))
                    val tmp = File(root, "${SyncFiles.TMP_DIR}/import_${System.nanoTime()}").apply { parentFile?.mkdirs() }
                    cr.openInputStream(u)?.use { ins -> tmp.outputStream().use { ins.copyTo(it, 1 shl 16) } } ?: continue
                    if (moveFile(tmp, dest)) {
                        ok++; mediaScan(dest)
                    } else tmp.delete()
                } catch (e: Exception) {
                    Log.w(TAG, "import $u", e)
                }
            }
            if (ok == 0) {
                showMessage("沒有加入任何檔案"); return@launch
            }
            showMessage("已加入 $ok 個檔案，馬上同步")
            delay(SyncFiles.SETTLE_MS + 600)
            syncNow()
        }
    }

    private fun uniqueFile(f: File): File {
        if (!f.exists()) return f
        val base = f.nameWithoutExtension
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        var i = 2
        while (true) {
            val c = File(f.parentFile, "$base ($i)$ext")
            if (!c.exists()) return c
            i++
        }
    }

    /** 同步區的檔案，最新的在前面 */
    fun listFiles(): List<FileEntry> = index.values.sortedByDescending { it.vtime }

    fun trashDaysLeft(t: TrashItem, now: Long = System.currentTimeMillis()): Int =
        (TRASH_DAYS - (now - t.deletedAt) / DAY).toInt().coerceAtLeast(0)

    // ================= 小工具 =================

    private fun ensureHiddenDirs(root: File) {
        for (d in listOf(SyncFiles.TRASH_DIR, SyncFiles.TMP_DIR)) {
            val dir = File(root, d)
            if (!dir.exists()) dir.mkdirs()
            val nm = File(dir, ".nomedia")
            if (!nm.exists()) try {
                nm.createNewFile()
            } catch (_: Exception) {
            }
        }
    }

    private fun moveFile(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) return true
        return try {
            src.copyTo(dest, overwrite = true); src.delete(); true
        } catch (e: Exception) {
            dest.delete(); false
        }
    }

    private fun mediaScan(f: File) {
        try {
            MediaScannerConnection.scanFile(app, arrayOf(f.absolutePath), null, null)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    private fun holdLocks(on: Boolean) {
        try {
            if (on) {
                cpuLock?.acquire(3 * 3600_000L); wifiLock?.acquire()
            } else {
                if (cpuLock?.isHeld == true) cpuLock?.release()
                if (wifiLock?.isHeld == true) wifiLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    fun showMessage(m: String) {
        message = m to System.currentTimeMillis()
        refreshUi()
    }

    fun storageOk(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    fun refreshUi() {
        if (!inited) return
        val now = System.currentTimeMillis()
        val msg = message?.takeIf { now - it.second < 8000 }?.first
        val ps = peers.values.sortedBy { it.name }
        val t = transfer
        val phase = when {
            !running -> Phase.OFF
            paused -> Phase.PAUSED
            !storageOk(app) -> Phase.NO_FOLDER
            t != null -> Phase.SYNCING
            scanning -> Phase.SCANNING
            ps.none { it.online } -> Phase.NO_PEER
            else -> Phase.IDLE
        }
        ui.value = UiState(
            version = appVersion(app),
            folder = Store.displayPath(store.syncDir),
            peers = ps,
            phase = phase,
            transfer = t,
            lastSync = store.lastSync,
            fileCount = index.size,
            paused = paused,
            message = msg,
            deviceName = store.deviceName,
            syncOn = running,
            propagateDelete = store.propagateDelete,
            trash = trash.sortedByDescending { it.deletedAt },
            excluded = excluded.toSet(),
            picking = picking,
        )
    }
}

fun appVersion(ctx: Context): String = try {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
} catch (e: Exception) {
    ""
}
