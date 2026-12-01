package com.archie.phonesync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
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

enum class Screen { SETUP, MAIN, PAIR, SETTINGS, TRASH }

class MainActivity : ComponentActivity() {

    private val screen = mutableStateOf(Screen.MAIN)
    private val tick = mutableStateOf(0)
    private var pendingFolder by mutableStateOf<File?>(null)

    private val scan = registerForActivityResult(ScanContract()) { r ->
        val text = r.contents ?: return@registerForActivityResult
        val name = Engine.pairWith(text)
        if (name == null) Engine.showMessage("這不是「手機同步」的 QR Code，請再掃一次")
        else screen.value = Screen.MAIN
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val f = uri?.let { treeToFile(it) }
        if (uri != null && f == null) Engine.showMessage("這個位置不能當同步資料夾，請選手機裡的資料夾")
        pendingFolder = f
    }

    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { tick.value++ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        val sp = getSharedPreferences("ui", MODE_PRIVATE)
        screen.value = if (sp.getBoolean("setupDone", false) && Engine.storageOk(this)) Screen.MAIN else Screen.SETUP
        if (screen.value == Screen.MAIN) SyncService.start(this)

        setContent {
            SyncTheme {
                val s by Engine.ui.collectAsState()
                @Suppress("UNUSED_VARIABLE") val t = tick.value
                val qr = remember(s.deviceName, Engine.store.groupKey) { qrBitmap(Engine.pairCode()) }
                BackHandler(screen.value != Screen.MAIN && screen.value != Screen.SETUP) { screen.value = Screen.MAIN }
                when (screen.value) {
                    Screen.SETUP -> SetupScreen(
                        version = s.version,
                        st = setupState(),
                        askStorage = ::askStorage,
                        askNotify = { if (Build.VERSION.SDK_INT >= 33) perm.launch(Manifest.permission.POST_NOTIFICATIONS) },
                        askBattery = ::askBattery,
                        done = {
                            sp.edit().putBoolean("setupDone", true).apply()
                            SyncService.start(this)
                            Engine.refreshUi()
                            screen.value = Screen.MAIN
                        },
                    )
                    Screen.MAIN -> MainScreen(
                        s,
                        Actions(
                            syncNow = Engine::syncNow,
                            togglePause = Engine::togglePause,
                            openPair = { screen.value = Screen.PAIR },
                            openSettings = { screen.value = Screen.SETTINGS },
                            openTrash = { screen.value = Screen.TRASH },
                        ),
                    )
                    Screen.PAIR -> PairScreen(s, qr, onScan = ::startScan, onBack = { screen.value = Screen.MAIN })
                    Screen.SETTINGS -> SettingsScreen(
                        s, batteryOk(),
                        SettingsActions(
                            rename = Engine::rename,
                            pickFolder = { pickFolder.launch(null) },
                            setAuto = Engine::setAutoSync,
                            setPropagate = Engine::setPropagateDelete,
                            removePeers = Engine::removePeers,
                            askBattery = ::askBattery,
                            back = { screen.value = Screen.MAIN },
                        ),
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

    override fun onResume() {
        super.onResume()
        tick.value++
        Engine.refreshUi()
        if (screen.value != Screen.SETUP && Engine.storageOk(this)) SyncService.start(this)
    }

    private fun setupState() = SetupState(
        storage = Engine.storageOk(this),
        notify = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        needNotify = Build.VERSION.SDK_INT >= 33,
        battery = batteryOk(),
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

    private fun batteryOk(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    @android.annotation.SuppressLint("BatteryLife")
    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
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
