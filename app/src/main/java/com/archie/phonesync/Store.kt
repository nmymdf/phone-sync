package com.archie.phonesync

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID

/** 設定與資料的保存（都放在 App 自己的資料夾，不會被同步）。 */
class Store(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)
    private val dataDir = ctx.filesDir

    val deviceId: String =
        sp.getString("id", null) ?: UUID.randomUUID().toString().replace("-", "").take(16).also {
            sp.edit().putString("id", it).apply()
        }

    /** 配對密碼。換新密碼時，舊的會記在 oldKeys，用來把還在用舊密碼的成員拉回同一組 */
    var groupKey: String
        get() = sp.getString("key", null) ?: newKey().also { sp.edit().putString("key", it).apply() }
        set(v) = adoptKey(v, System.currentTimeMillis())

    /** 目前這組密碼是什麼時候開始用的（兩組要合併時，比較新的那組勝出） */
    val keySince: Long get() = sp.getLong("keySince", 0)

    val oldKeys: List<String>
        get() = (sp.getString("oldKeys", "") ?: "").split(',').filter { it.length >= 16 }

    fun adoptKey(newKey: String, since: Long) {
        val cur = sp.getString("key", null)
        if (newKey == cur) return
        val olds = (listOfNotNull(cur) + oldKeys).filter { it != newKey }.distinct().take(6)
        sp.edit().putString("key", newKey).putLong("keySince", since).putString("oldKeys", olds.joinToString(",")).apply()
    }

    var deviceName: String
        get() = sp.getString("name", null) ?: defaultName(ctx)
        set(v) = sp.edit().putString("name", v.trim().ifEmpty { defaultName(ctx) }).apply()

    var syncDir: File
        get() = File(sp.getString("dir", null) ?: defaultDir().absolutePath)
        set(v) = sp.edit().putString("dir", v.absolutePath).apply()

    var propagateDelete: Boolean
        get() = sp.getBoolean("propDel", false)
        set(v) = sp.edit().putBoolean("propDel", v).apply()

    /** App 內的畫面大小（不跟著手機系統字型大小變） */
    var zoom: Float
        get() = sp.getFloat("zoom", 1f)
        set(v) = sp.edit().putFloat("zoom", v).apply()

    var lastSync: Long
        get() = sp.getLong("lastSync", 0)
        set(v) = sp.edit().putLong("lastSync", v).apply()

    var blocked: Set<String>
        get() = sp.getStringSet("blocked", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("blocked", v).apply()

    // ---------- 檔案清單 / 刪除紀錄 / 已配對手機 / 回收區 ----------

    fun loadIndex(): Map<String, FileEntry> =
        readArr("index.json").mapObjects { FileEntry.from(it) }.associateBy { it.path }

    fun saveIndex(m: Map<String, FileEntry>) = writeArr("index.json", m.values.toList().toJsonArray())

    fun loadTombs(): Map<String, Tomb> = readArr("tombs.json").mapObjects { Tomb.from(it) }.associateBy { it.path }
    fun saveTombs(m: Map<String, Tomb>) = writeArr("tombs.json", m.values.toList().tombsToJson())

    fun loadPeers(): Map<String, Peer> = readArr("peers.json").mapObjects {
        Peer(it.getString("id"), it.getString("n"), it.optString("ip").ifEmpty { null })
    }.associateBy { it.id }

    fun savePeers(m: Map<String, Peer>) = writeArr("peers.json", JSONArray().also { a ->
        m.values.forEach { a.put(JSONObject().put("id", it.id).put("n", it.name).put("ip", it.ip ?: "")) }
    })

    fun loadTrash(): List<TrashItem> = readArr("trash.json").mapObjects { TrashItem.from(it) }
    fun saveTrash(l: List<TrashItem>) = writeArr("trash.json", JSONArray().also { a -> l.forEach { a.put(it.toJson()) } })

    /** 換資料夾時，舊的清單與刪除紀錄都不再適用 */
    fun resetFolderData() {
        File(dataDir, "index.json").delete()
        File(dataDir, "tombs.json").delete()
        File(dataDir, "trash.json").delete()
    }

    private fun readArr(name: String): JSONArray = try {
        val f = File(dataDir, name)
        if (f.exists()) JSONArray(f.readText()) else JSONArray()
    } catch (e: Exception) {
        JSONArray()
    }

    private fun writeArr(name: String, a: JSONArray) {
        val tmp = File(dataDir, "$name.tmp")
        tmp.writeText(a.toString())
        tmp.renameTo(File(dataDir, name))
    }

    companion object {
        fun defaultDir() = File(Environment.getExternalStorageDirectory(), "同步區")

        fun defaultName(ctx: Context): String {
            // 三星等手機在「關於手機」設定的名稱，例如 Galaxy S23 Ultra
            val n = try {
                android.provider.Settings.Global.getString(ctx.contentResolver, "device_name")
            } catch (e: Exception) {
                null
            }
            return n?.trim()?.takeIf { it.isNotEmpty() } ?: (Build.MODEL ?: "手機")
        }

        fun newKey(): String {
            val b = ByteArray(24)
            SecureRandom().nextBytes(b)
            return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        }

        /** 把 /storage/emulated/0/同步區 顯示成「內部儲存/同步區」 */
        fun displayPath(f: File): String {
            val root = Environment.getExternalStorageDirectory().absolutePath
            val p = f.absolutePath
            return if (p.startsWith(root)) "內部儲存" + p.removePrefix(root) else p
        }
    }
}
