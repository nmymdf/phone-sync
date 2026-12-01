package com.archie.phonesync

import java.io.File
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Crypto {
    fun hmac(key: String, msg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(msg.toByteArray(Charsets.UTF_8)).toHex().take(32)
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }

    fun sha1(s: String): String = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).toHex()

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

object SyncFiles {
    const val TRASH_DIR = ".回收區"
    const val TMP_DIR = ".同步暫存"
    /** 檔案最後修改後要等幾毫秒才算「放好了」，避免傳到還在複製中的檔案 */
    const val SETTLE_MS = 4_000L

    /** 路徑安全檢查：不可跳出同步區、不可碰隱藏資料夾 */
    fun safe(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("/") && path.split('/').none { it.isEmpty() || it == ".." || it.startsWith(".") }

    class ScanResult(
        val index: Map<String, FileEntry>,
        val removed: List<FileEntry>,
        val changed: Int,
        /** 有檔案還在寫入中，等一下要再掃 */
        val unsettled: Boolean,
    )

    /**
     * 掃描同步區。大小與修改時間沒變的檔案沿用舊的雜湊，不重算。
     * 剛被改過（還在複製中）的檔案先保留舊資料，下一輪再處理。
     */
    fun scan(root: File, old: Map<String, FileEntry>, now: Long, cancelled: () -> Boolean = { false }): ScanResult? {
        if (!root.isDirectory) return null
        val out = HashMap<String, FileEntry>()
        var changed = 0
        var unsettled = false
        val seen = HashSet<String>()
        val rootPath = root.absolutePath
        val walk = root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }
        for (f in walk) {
            if (cancelled()) return null
            if (!f.isFile || f.name.startsWith(".")) continue
            val rel = f.absolutePath.removePrefix(rootPath).trimStart('/')
            seen += rel
            val size = f.length()
            val mtime = f.lastModified()
            val prev = old[rel]
            if (prev != null && prev.size == size && prev.mtime == mtime) {
                out[rel] = prev
                continue
            }
            if (now - mtime < SETTLE_MS) {
                unsettled = true
                prev?.let { out[rel] = it }
                continue
            }
            val hash = try {
                Crypto.sha256(f)
            } catch (e: Exception) {
                unsettled = true
                prev?.let { out[rel] = it }
                continue
            }
            if (prev != null && prev.hash == hash) {
                out[rel] = prev.copy(size = size, mtime = mtime)
            } else {
                out[rel] = FileEntry(rel, size, mtime, hash, now)
                changed++
            }
        }
        val removed = old.values.filter { it.path !in seen }
        return ScanResult(out, removed, changed + removed.size, unsettled)
    }

    fun fmtSize(b: Long): String = when {
        b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
        b >= 1L shl 10 -> "%d KB".format(b / (1L shl 10))
        else -> "$b B"
    }
}
