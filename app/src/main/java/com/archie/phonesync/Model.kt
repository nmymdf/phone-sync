package com.archie.phonesync

import org.json.JSONArray
import org.json.JSONObject

/** 同步區裡的一個檔案（path 用相對路徑，以 / 分隔）。vtime = 這個版本出現的時間。 */
data class FileEntry(
    val path: String,
    val size: Long,
    val mtime: Long,
    val hash: String,
    val vtime: Long,
) {
    fun toJson() = JSONObject().put("p", path).put("s", size).put("m", mtime).put("h", hash).put("v", vtime)

    companion object {
        fun from(o: JSONObject) = FileEntry(
            o.getString("p"), o.getLong("s"), o.optLong("m"), o.getString("h"), o.getLong("v"),
        )
    }
}

/** 刪除紀錄：記住「這個檔案是你刪掉的」，就不會再從別支手機傳回來。 */
data class Tomb(
    val path: String,
    val hash: String,
    val deletedAt: Long,
    /** 刪除時「刪除也同步」是否打開：打開的話，別支手機也會跟著刪（放回收區） */
    val propagate: Boolean,
) {
    fun toJson() = JSONObject().put("p", path).put("h", hash).put("d", deletedAt).put("x", propagate)

    companion object {
        fun from(o: JSONObject) = Tomb(o.getString("p"), o.getString("h"), o.getLong("d"), o.optBoolean("x"))
    }
}

/** 已配對的手機 */
data class Peer(
    val id: String,
    val name: String,
    val ip: String? = null,
    val lastSeen: Long = 0,
) {
    val online get() = System.currentTimeMillis() - lastSeen < ONLINE_MS

    companion object {
        const val ONLINE_MS = 20_000L
    }
}

/** 回收區裡的一項 */
data class TrashItem(
    val id: String,
    val path: String,
    val deletedAt: Long,
    val reason: String,
    val size: Long,
) {
    val name get() = path.substringAfterLast('/')

    fun toJson() = JSONObject().put("id", id).put("p", path).put("d", deletedAt).put("r", reason).put("s", size)

    companion object {
        fun from(o: JSONObject) =
            TrashItem(o.getString("id"), o.getString("p"), o.getLong("d"), o.optString("r"), o.optLong("s"))
    }
}

enum class Dir { SEND, RECV }

/** 目前正在傳的檔案 */
data class Transfer(
    val dir: Dir,
    val peerName: String,
    val file: String,
    val done: Long,
    val total: Long,
    val index: Int,
    val count: Int,
    val startedAt: Long,
    val startDone: Long,
) {
    val percent get() = if (total <= 0) 100 else ((done * 100) / total).toInt().coerceIn(0, 100)

    /** 估計還要幾秒；剛開始還算不出來時回傳 -1 */
    fun secondsLeft(now: Long = System.currentTimeMillis()): Long {
        val elapsed = now - startedAt
        val moved = done - startDone
        if (elapsed < 1500 || moved <= 0) return -1
        val speed = moved * 1000.0 / elapsed
        return ((total - done) / speed).toLong().coerceAtLeast(0)
    }
}

enum class Phase { IDLE, SCANNING, SYNCING, NO_PEER, PAUSED, NO_FOLDER, OFF }

data class UiState(
    val version: String = "",
    val folder: String = "",
    val peers: List<Peer> = emptyList(),
    val phase: Phase = Phase.IDLE,
    val transfer: Transfer? = null,
    val lastSync: Long = 0,
    val fileCount: Int = 0,
    val paused: Boolean = false,
    val message: String? = null,
    val deviceName: String = "",
    val syncOn: Boolean = true,
    val propagateDelete: Boolean = false,
    val trash: List<TrashItem> = emptyList(),
    /** 這次不同步的裝置 */
    val excluded: Set<String> = emptySet(),
    /** 正在挑選這次的對象（false = 全部） */
    val picking: Boolean = false,
)

fun List<FileEntry>.toJsonArray() = JSONArray().also { a -> forEach { a.put(it.toJson()) } }
fun List<Tomb>.tombsToJson() = JSONArray().also { a -> forEach { a.put(it.toJson()) } }

inline fun <T> JSONArray.mapObjects(f: (JSONObject) -> T): List<T> =
    (0 until length()).map { f(getJSONObject(it)) }
