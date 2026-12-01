package com.archie.phonesync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import java.io.File

/** 手機桌面的「同步區」圖示點下去：用三星「我的檔案」打開；不行就用系統檔案；再不行就在 App 裡列出檔案 */
class OpenFolderActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        val dir = Engine.store.syncDir
        if (Engine.storageOk(this)) dir.mkdirs()
        if (!FolderOpener.open(this, dir)) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_FILES, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
        finish()
    }
}

object FolderOpener {
    fun open(ctx: Context, dir: File): Boolean {
        // 1) 三星「我的檔案」
        val samsung = Intent("samsung.myfiles.intent.action.LAUNCH_MY_FILES")
            .setPackage("com.sec.android.app.myfiles")
            .putExtra("samsung.myfiles.intent.extra.START_PATH", dir.absolutePath)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (tryStart(ctx, samsung)) return true
        // 2) 系統內建的「檔案」
        val root = Environment.getExternalStorageDirectory().absolutePath
        if (dir.absolutePath.startsWith(root)) {
            val rel = dir.absolutePath.removePrefix(root).trimStart('/')
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$rel")
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (tryStart(ctx, view)) return true
        }
        return false
    }

    /** 用其他 App 打開同步區裡的一個檔案（照片、影片、文件…） */
    fun openFile(ctx: Context, f: File): Boolean {
        val uri: Uri = try {
            FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        } catch (e: Exception) {
            return false
        }
        val ext = f.extension.lowercase()
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStart(ctx, Intent.createChooser(i, "用哪個 App 打開").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun tryStart(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i); true
    } catch (e: Exception) {
        false
    }

    /** 在手機桌面加一個「同步區」圖示（手機會跳出確認視窗） */
    fun pinShortcut(ctx: Context): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) return false
        val info = ShortcutInfoCompat.Builder(ctx, "sync_folder")
            .setShortLabel("同步區")
            .setLongLabel("打開同步區")
            .setIcon(IconCompat.createWithResource(ctx, R.mipmap.ic_folder_shortcut))
            .setIntent(Intent(ctx, OpenFolderActivity::class.java).setAction("com.archie.phonesync.OPEN_FOLDER"))
            .build()
        return try {
            ShortcutManagerCompat.requestPinShortcut(ctx, info, null)
        } catch (e: Exception) {
            false
        }
    }
}
