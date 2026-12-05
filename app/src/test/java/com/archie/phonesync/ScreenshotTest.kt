package com.archie.phonesync

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 產生畫面預覽圖（app/build/shots），交付前用來檢查對齊。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w384dp-h1150dp-xxhdpi", application = android.app.Application::class)
class ScreenshotTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String, content: @Composable () -> Unit) {
        rule.setContent { SyncTheme { content() } }
        rule.waitForIdle()
        val root = rule.activity.window.decorView
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val dir = File("build/shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val now = System.currentTimeMillis()
    private val peers = listOf(
        Peer("a", "太太的手機", "192.168.1.5", now),
        Peer("b", "舊手機 A52", "192.168.1.9", 0),
    )
    private val base = UiState(
        version = "0.6", folder = "內部儲存/同步區", peers = peers, phase = Phase.IDLE,
        lastSync = now, fileCount = 1280, deviceName = "Galaxy S23 Ultra",
    )
    private val trash = listOf(
        TrashItem("1", "相簿/首爾旅遊第一天.jpg", now - 2 * 86400_000L, "被「太太的手機」刪除", 3_000_000),
        TrashItem("2", "文件/行程表.xlsx", now - 10 * 86400_000L, "被「太太的手機」的新版本取代", 30_000),
    )

    @Config(qualifiers = "w384dp-h760dp-xxhdpi")
    @Test
    fun main() = shot("1_main") { MainScreen(base.copy(trash = trash, excluded = setOf("b"), picking = true), Actions()) }

    @Config(qualifiers = "w384dp-h760dp-xxhdpi")
    @Test
    fun sending() = shot("2_sending") {
        MainScreen(
            base.copy(
                phase = Phase.SYNCING,
                transfer = Transfer(Dir.RECV, "太太的手機", "首爾旅遊.mp4", 650, 1000, 3, 8, now - 10_000, 0),
            ),
            Actions(),
        )
    }

    @Config(qualifiers = "w384dp-h760dp-xxhdpi")
    @Test
    fun noPeer() = shot("3_no_peer") {
        MainScreen(base.copy(peers = emptyList(), phase = Phase.NO_PEER, message = "找不到其他手機。請確認兩支手機連在同一個 Wi-Fi 或熱點，而且都有打開「手機同步」。"), Actions())
    }

    @Test
    fun pair() = shot("4_pair") { PairScreen(base, qrBitmap("ARCHIESYNC1|abcdefghijklmnopqrstuvwxyz012345|1234|Galaxy S23 Ultra"), {}, {}) }

    @Test
    fun settings() = shot("5_settings") { SettingsScreen(base, 1f, SettingsActions()) }

    @Test
    fun trashScreen() = shot("6_trash") { TrashScreen(base.copy(trash = trash), { 28 }, {}, {}, {}) }

    @Config(qualifiers = "w384dp-h760dp-xxhdpi")
    @Test
    fun setup() = shot("7_setup") {
        SetupScreen("0.6", SetupState(storage = true, notify = false, needNotify = true), {}, {}, {})
    }

    @Config(qualifiers = "w384dp-h760dp-xxhdpi")
    @Test
    fun off() = shot("8_off") { MainScreen(base.copy(phase = Phase.OFF, syncOn = false), Actions()) }

    @Test
    fun files() = shot("9_files") {
        FilesScreen(
            base,
            listOf(
                FileEntry("相簿/首爾旅遊第一天.jpg", 3_200_000, 0, "a", 2),
                FileEntry("首爾旅遊.mp4", 1_250_000_000, 0, "b", 1),
                FileEntry("文件/行程表.xlsx", 31_000, 0, "c", 0),
            ),
            {}, {},
        )
    }
}
