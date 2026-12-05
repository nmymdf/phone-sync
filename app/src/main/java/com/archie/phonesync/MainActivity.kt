package com.archie.phonesync

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File

enum class Screen { SETUP, MAIN, PAIR, SETTINGS, TRASH, FILES }

class MainActivity : ComponentActivity() {

    private val screen = mutableStateOf(Screen.MAIN)
    private val pairOpen = mutableStateOf(0)
    private val zoom = mutableStateOf(1f)
    private val tick = mutableStateOf(0)
    private var pendingFolder by mutableStateOf<File?>(null)

    private val scan = registerForActivityResult(ScanContract()) { r ->
        val text = r.contents ?: return@registerForActivityResult
        val name = Engine.pairWith(text)
        if (name == null) Engine.showMessage("這不是「飛鴿傳書」的 QR Code，請再掃一次")
        else screen.value = Screen.MAIN
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val f = uri?.let { treeToFile(it) }
        if (uri != null && f == null) Engine.showMessage("這個位置不能當同步資料夾，請選手機裡的資料夾")
        pendingFolder = f
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) Engine.importUris(this, uris)
    }

    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { tick.value++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        val sp = getSharedPreferences("ui", MODE_PRIVATE)
        screen.value = if (sp.getBoolean("setupDone", false) && Engine.storageOk(this)) Screen.MAIN else Screen.SETUP
        // 更新後第一次打開：大字告訴你新版已經生效
        val ver = appVersion(this)
        val lastVer = sp.getString("lastVersion", null)
        if (lastVer != ver) {
            sp.edit().putString("lastVersion", ver).apply()
            if (lastVer != null || sp.getBoolean("setupDone", false)) Engine.showMessage("已更新到 v$ver")
        }
        // 打開 App，同步就是開的（要關自己按「關閉同步」）
        if (savedInstanceState == null && screen.value == Screen.MAIN) Engine.start()
        if (intent?.getBooleanExtra(EXTRA_FILES, false) == true && screen.value == Screen.MAIN) screen.value = Screen.FILES
        if (savedInstanceState == null) handleShare(intent)

        zoom.value = Engine.store.zoom
        setContent {
            // 畫面大小只看 App 自己的設定，不跟著手機的系統字型大小（避免字擠出畫面）
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density * zoom.value, 1f)) {
            SyncTheme {
                val s by Engine.ui.collectAsState()
                @Suppress("UNUSED_VARIABLE") val t = tick.value
                val qr = remember(s.deviceName, s.peers.size, pairOpen.value) { qrBitmap(Engine.pairCode()) }
                BackHandler(screen.value != Screen.MAIN && screen.value != Screen.SETUP) { screen.value = Screen.MAIN }
                when (screen.value) {
                    Screen.SETUP -> SetupScreen(
                        version = s.version,
                        st = setupState(),
                        askStorage = ::askStorage,
                        askNotify = { if (Build.VERSION.SDK_INT >= 33) perm.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        done = {
                            sp.edit().putBoolean("setupDone", true).apply()
                            Engine.store.syncDir.mkdirs()
                            Engine.start()
                            screen.value = Screen.MAIN
                        },
                    )
                    Screen.MAIN -> MainScreen(
                        s,
                        Actions(
                            syncNow = Engine::syncNow,
                            togglePause = Engine::togglePause,
                            openPair = { pairOpen.value++; screen.value = Screen.PAIR },
                            openSettings = { screen.value = Screen.SETTINGS },
                            openTrash = { screen.value = Screen.TRASH },
                            setOn = Engine::setOn,
                            addFiles = { pickFiles.launch(arrayOf("*/*")) },
                            toggle = Engine::toggleSelected,
                            selectAll = Engine::selectAll,
                            openFolder = {
                                if (!FolderOpener.open(this, Engine.store.syncDir)) screen.value = Screen.FILES
                            },
                        ),
                    )
                    Screen.PAIR -> PairScreen(s, qr, onScan = ::startScan, onBack = { screen.value = Screen.MAIN })
                    Screen.SETTINGS -> SettingsScreen(
                        s, zoom.value,
                        SettingsActions(
                            rename = Engine::rename,
                            pickFolder = { pickFolder.launch(null) },
                            setPropagate = Engine::setPropagateDelete,
                            removePeers = Engine::removePeers,
                            addShortcut = {
                                if (!FolderOpener.pinShortcut(this)) Engine.showMessage("這支手機的桌面不支援加圖示")
                            },
                            setZoom = { z ->
                                val v = (Math.round(z.coerceIn(0.8f, 1.4f) * 10) / 10f)
                                zoom.value = v
                                Engine.store.zoom = v
                            },
                            back = { screen.value = Screen.MAIN },
                        ),
                    )
                    Screen.FILES -> FilesScreen(
                        s, remember(s.fileCount) { Engine.listFiles() },
                        open = { f ->
                            if (!FolderOpener.openFile(this, File(Engine.store.syncDir, f.path))) {
                                Engine.showMessage("沒有可以打開這個檔案的 App")
                            }
                        },
                        back = { screen.value = Screen.MAIN },
                    )
                    Screen.TRASH -> TrashScreen(
                        s, { Engine.trashDaysLeft(it) },
                        restore = { Engine.restore(it) },
                        delete = { Engine.deleteForever(it) },
                        back = { screen.value = Screen.MAIN },
                    )
                }
                pendingFolder?.let { f ->
                    FolderConfirm(Store.displayPath(f), onOk = { Engine.changeFolder(f) }, onDismiss = { pendingFolder = null })
                }
            }
            }
        }
    }

    /** 從相簿等 App 按「分享 → 飛鴿傳書」進來的檔案 */
    private fun handleShare(i: Intent?) {
        if (i == null) return
        val uris: List<Uri> = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM),
            )
            Intent.ACTION_SEND_MULTIPLE -> (
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                ) ?: emptyList()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        i.action = null
        if (screen.value == Screen.SETUP) {
            Engine.showMessage("請先完成設定，再分享一次"); return
        }
        screen.value = Screen.MAIN
        if (!Engine.isOn) Engine.start()
        Engine.importUris(this, uris)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
        if (intent.getBooleanExtra(EXTRA_FILES, false) && screen.value != Screen.SETUP) screen.value = Screen.FILES
    }

    override fun onResume() {
        super.onResume()
        tick.value++
        Engine.refreshUi()
    }

    private fun setupState() = SetupState(
        storage = Engine.storageOk(this),
        notify = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        needNotify = Build.VERSION.SDK_INT >= 33,
    )

    private fun askStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else perm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun startScan() {
        scan.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("對準另一支手機上的 QR Code")
                .setBeepEnabled(false)
                .setOrientationLocked(true),
        )
    }

    /** 資料夾選擇器給的位置轉成實際路徑（內部儲存或記憶卡） */
    companion object {
        const val EXTRA_FILES = "files"
    }

    private fun treeToFile(uri: Uri): File? = try {
        val id = DocumentsContract.getTreeDocumentId(uri)
        val vol = id.substringBefore(':')
        val rel = id.substringAfter(':', "")
        val base = if (vol.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$vol")
        if (rel.isEmpty()) base else File(base, rel)
    } catch (e: Exception) {
        null
    }
}

fun qrBitmap(text: String, size: Int = 600): Bitmap? = try {
    val m = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, size, size,
        mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1),
    )
    val px = IntArray(m.width * m.height)
    for (y in 0 until m.height) for (x in 0 until m.width) px[y * m.width + x] = if (m[x, y]) Color.BLACK else Color.WHITE
    Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
} catch (e: Exception) {
    null
}
