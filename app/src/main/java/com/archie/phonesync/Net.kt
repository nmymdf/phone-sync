package com.archie.phonesync

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 手機之間的通訊格式：一行 JSON 標頭（\n 結尾），後面若有 len 就再接 len 個位元組的資料。
 * 每個請求都附上用配對金鑰算出的簽章，沒配對的手機無法存取。
 */
object Net {
    const val UDP_PORT = 45454
    const val TCP_PORT = 45455
    private const val MAX_HEADER = 256 * 1024

    fun readHeader(ins: InputStream): JSONObject {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b < 0) throw IOException("連線中斷")
            if (b == '\n'.code) break
            buf.write(b)
            if (buf.size() > MAX_HEADER) throw IOException("標頭太長")
        }
        return JSONObject(buf.toString("UTF-8"))
    }

    fun writeHeader(out: OutputStream, h: JSONObject) {
        out.write((h.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    fun readBody(ins: InputStream, len: Int): ByteArray {
        val b = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = ins.read(b, off, len - off)
            if (n < 0) throw IOException("連線中斷")
            off += n
        }
        return b
    }

    fun sign(key: String, op: String, id: String, ts: Long, path: String = "", off: Long = 0) =
        Crypto.hmac(key, "$op|$id|$ts|$path|$off")

    /** 一次連線：送出請求，拿到回應標頭；呼叫端用完要關掉 Conn */
    class Conn(val socket: Socket, val ins: InputStream, val out: OutputStream, val header: JSONObject) : AutoCloseable {
        override fun close() = try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    fun open(ip: String, req: JSONObject, connectMs: Int = 4000, readMs: Int = 20000): Conn {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(ip, TCP_PORT), connectMs)
            s.soTimeout = readMs
            s.tcpNoDelay = true
            val ins = BufferedInputStream(s.getInputStream(), 1 shl 16)
            val out = BufferedOutputStream(s.getOutputStream(), 1 shl 16)
            writeHeader(out, req)
            val h = readHeader(ins)
            return Conn(s, ins, out, h)
        } catch (e: Exception) {
            try {
                s.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }
}
