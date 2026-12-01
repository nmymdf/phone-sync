package com.archie.phonesync

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ================= 顏色與共用元件 =================

object C {
    val navy = Color(0xFF14213D)
    val card = Color(0xFF1F2E52)
    val deep = Color(0xFF0E1730)
    val gold = Color(0xFFD4AF37)
    val cream = Color(0xFFF4F1E8)
    val sub = Color(0xFFB9C0D0)
    val dim = Color(0xFF9AA3B5)
    val green = Color(0xFF7ED6A5)
    val amber = Color(0xFFF2C46B)
    val red = Color(0xFFFF8A80)
}

@Composable
fun SyncTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(primary = C.gold, background = C.navy, surface = C.card, onSurface = C.cream),
        content = content,
    )
}

@Composable
private fun Page(title: String, version: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(C.navy)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, color = C.gold, fontSize = 30.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        Text(
            "作者：ArchieKUO　v$version", color = C.gold, fontSize = 17.sp, fontStyle = FontStyle.Italic,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 18.dp),
        )
        content()
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(C.card)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        content = content,
    )
}

@Composable
private fun Label(t: String) = Text(t, color = C.sub, fontSize = 18.sp)

@Composable
private fun BigText(t: String, color: Color = C.cream, size: TextUnit = 22.sp, modifier: Modifier = Modifier, center: Boolean = false, maxLines: Int = 3) =
    Text(
        t, color = color, fontSize = size, lineHeight = size * 1.3f, modifier = modifier,
        textAlign = if (center) TextAlign.Center else TextAlign.Start, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
    )

@Composable
private fun GoldButton(text: String, modifier: Modifier = Modifier.fillMaxWidth(), filled: Boolean = true, color: Color = C.gold, size: TextUnit = 23.sp, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .heightIn(min = 64.dp)
            .clip(shape)
            .then(if (filled) Modifier.background(color) else Modifier.border(2.dp, color, shape))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, color = if (filled) C.navy else color, fontSize = size, maxLines = 1,
            fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun RowScope.HalfButton(text: String, color: Color = C.gold, size: TextUnit = 23.sp, onClick: () -> Unit) =
    GoldButton(text, Modifier.weight(1f), filled = false, color = color, size = size, onClick = onClick)

@Composable
private fun ConfirmDialog(title: String, text: String, ok: String, onOk: () -> Unit, okColor: Color = C.red, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = C.card,
        title = { Text(title, color = C.gold, fontSize = 24.sp) },
        text = { Text(text, color = C.cream, fontSize = 20.sp, lineHeight = 28.sp) },
        confirmButton = { TextButton(onClick = { onDismiss(); onOk() }) { Text(ok, color = okColor, fontSize = 21.sp) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = C.cream, fontSize = 21.sp) } },
    )
}

private fun timeText(t: Long): String {
    if (t <= 0) return "還沒同步過"
    val now = Calendar.getInstance()
    val c = Calendar.getInstance().apply { timeInMillis = t }
    val sameDay = now.get(Calendar.YEAR) == c.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
    return SimpleDateFormat(if (sameDay) "HH:mm" else "M/d HH:mm", Locale.TAIWAN).format(Date(t))
}

private fun fmtNum(n: Int) = String.format(Locale.TAIWAN, "%,d", n)

@Composable
fun FolderConfirm(path: String, onOk: () -> Unit, onDismiss: () -> Unit) =
    ConfirmDialog("更換同步資料夾", "改用「$path」？\n原本資料夾裡的檔案會留著，但不再同步。", "確定", onOk, C.gold, onDismiss)

// ================= 主畫面 =================

class Actions(
    val syncNow: () -> Unit = {},
    val togglePause: () -> Unit = {},
    val openPair: () -> Unit = {},
    val openSettings: () -> Unit = {},
    val openTrash: () -> Unit = {},
    val setOn: (Boolean) -> Unit = {},
)

@Composable
fun MainScreen(s: UiState, a: Actions) = Page("手機同步", s.version) {
    s.message?.let { m ->
        Card(Modifier.border(2.dp, C.gold, RoundedCornerShape(16.dp))) { BigText(m, size = 20.sp, center = true, modifier = Modifier.fillMaxWidth(), maxLines = 5) }
    }

    Card {
        Label("同步資料夾")
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            Icon(painterResource(R.drawable.ic_folder), null, tint = C.gold, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(10.dp))
            BigText(s.folder, maxLines = 2)
        }
    }

    Card {
        Label("已配對的手機")
        if (s.peers.isEmpty()) {
            BigText("還沒有配對的手機", modifier = Modifier.padding(top = 6.dp))
            BigText("請按下方「加入新手機」", color = C.sub, size = 18.sp)
        }
        s.peers.forEach { p ->
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_phone), null, tint = C.cream, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(8.dp))
                BigText(p.name, modifier = Modifier.weight(1f), maxLines = 1)
                val st = when {
                    !s.syncOn -> "—"
                    p.online -> "已連線"
                    else -> "離線"
                }
                Text(st, color = if (s.syncOn && p.online) C.green else C.dim, fontSize = 19.sp)
            }
        }
    }

    StatusCard(s)

    Spacer(Modifier.height(6.dp))
    when (s.phase) {
        Phase.SYNCING -> GoldButton("暫停", filled = false, onClick = a.togglePause)
        Phase.PAUSED -> GoldButton("繼續同步", onClick = a.togglePause)
        Phase.OFF -> GoldButton("開啟同步") { a.setOn(true) }
        else -> GoldButton("立即同步", onClick = a.syncNow)
    }
    Text(
        "＋ 加入新手機（掃 QR Code）", color = C.gold, fontSize = 20.sp, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = a.openPair).padding(vertical = 16.dp),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HalfButton(if (s.trash.isEmpty()) "回收區" else "回收區（${s.trash.size}）", onClick = a.openTrash)
        HalfButton("設定", onClick = a.openSettings)
    }
    if (s.syncOn) {
        Spacer(Modifier.height(12.dp))
        GoldButton("關閉同步", filled = false, color = C.red) { a.setOn(false) }
    }
}

@Composable
private fun StatusCard(s: UiState) {
    val t = s.transfer
    Card {
        if (s.phase == Phase.SYNCING && t != null) {
            BigText(
                if (t.dir == Dir.SEND) "→ 正在傳給：${t.peerName}" else "← 正在接收：來自 ${t.peerName}",
                color = C.gold, size = 20.sp, center = true, modifier = Modifier.fillMaxWidth(), maxLines = 2,
            )
            BigText(t.file, center = true, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), maxLines = 2)
            Box(Modifier.fillMaxWidth().padding(top = 12.dp).height(18.dp).clip(RoundedCornerShape(9.dp)).background(C.deep)) {
                Box(Modifier.fillMaxWidth(t.percent / 100f).height(18.dp).clip(RoundedCornerShape(9.dp)).background(C.gold))
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text("${t.percent}%", color = C.cream, fontSize = 21.sp, modifier = Modifier.weight(1f))
                val left = t.secondsLeft()
                Text(
                    when {
                        left < 0 -> SyncFiles.fmtSize(t.total)
                        left < 60 -> "還要約 $left 秒"
                        else -> "還要約 ${(left + 30) / 60} 分鐘"
                    },
                    color = C.sub, fontSize = 19.sp,
                )
            }
            if (t.count > 1) BigText("第 ${t.index} 個，共 ${t.count} 個檔案", color = C.sub, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            return@Card
        }
        if (s.phase == Phase.OFF) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_pause), null, tint = C.amber, modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(8.dp))
                Text("同步已關閉", color = C.amber, fontSize = 24.sp)
            }
            BigText("不會收發檔案，也不耗電", color = C.sub, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            return@Card
        }
        val (icon, color, title, sub) = when (s.phase) {
            Phase.NO_FOLDER -> Quad(false, C.red, "還沒允許存取檔案", "請到「設定」完成授權")
            Phase.PAUSED -> Quad(false, C.amber, "已暫停同步", "按「繼續同步」恢復")
            Phase.SCANNING -> Quad(false, C.amber, "正在整理檔案…", "第一次會比較久，請稍候")
            Phase.NO_PEER -> Quad(false, C.amber, "等待其他手機連線", "另一支手機也要打開「手機同步」，並連同一個 Wi-Fi 或熱點")
            else -> Quad(true, C.green, "全部同步完成", "最後同步 ${timeText(s.lastSync)}　共 ${fmtNum(s.fileCount)} 個檔案")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(if (icon) Icons.Default.CheckCircle else Icons.Default.Warning, null, tint = color, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(8.dp))
            Text(title, color = color, fontSize = 24.sp)
        }
        BigText(sub, color = C.sub, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

private data class Quad(val a: Boolean, val b: Color, val c: String, val d: String)

// ================= 加入新手機（QR Code） =================

@Composable
fun PairScreen(s: UiState, qr: Bitmap?, onScan: () -> Unit, onBack: () -> Unit) = Page("加入新手機", s.version) {
    s.message?.let { m ->
        Card(Modifier.border(2.dp, C.gold, RoundedCornerShape(16.dp))) { BigText(m, size = 20.sp, center = true, modifier = Modifier.fillMaxWidth(), maxLines = 5) }
    }
    Card {
        BigText("在另一支手機打開「手機同步」→「加入新手機」→ 按「掃描」，掃下面這個圖", size = 20.sp, center = true, modifier = Modifier.fillMaxWidth(), maxLines = 5)
    }
    if (qr != null) {
        Box(Modifier.padding(vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).padding(14.dp)) {
            Image(qr.asImageBitmap(), "配對用 QR Code", Modifier.size(250.dp), filterQuality = FilterQuality.None)
        }
    }
    BigText("這支手機：${s.deviceName}", size = 20.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 16.dp))
    GoldButton("掃描對方的 QR Code", onClick = onScan)
    Spacer(Modifier.height(12.dp))
    GoldButton("返回", filled = false, onClick = onBack)
}

// ================= 設定 =================

class SettingsActions(
    val rename: (String) -> Unit = {},
    val pickFolder: () -> Unit = {},
    val setPropagate: (Boolean) -> Unit = {},
    val removePeers: (Set<String>) -> Unit = {},
    val addShortcut: () -> Unit = {},
    val back: () -> Unit = {},
)

@Composable
fun SettingsScreen(s: UiState, a: SettingsActions) = Page("設定", s.version) {
    Card {
        Label("這支手機的名稱")
        NameField(s.deviceName, a.rename)
    }
    Card {
        Label("同步資料夾")
        BigText(s.folder, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        GoldButton("更換資料夾", filled = false, onClick = a.pickFolder)
        Spacer(Modifier.height(10.dp))
        GoldButton("在手機桌面加入「同步區」圖示", filled = false, size = 20.sp, onClick = a.addShortcut)
    }
    Card {
        SwitchRow("刪除也同步", "在這支手機刪掉檔案時，其他手機也一起刪。對方刪掉的會先放進回收區，30 天內可以救回。", s.propagateDelete, a.setPropagate)
    }
    PeerManager(s, a.removePeers)
    Spacer(Modifier.height(6.dp))
    GoldButton("返回", filled = false, onClick = a.back)
}

/** 平常只顯示文字；點一下才變成輸入框，Enter 確定 */
@Composable
private fun NameField(name: String, onSave: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var text by remember(name) { mutableStateOf(name) }
    val fr = remember { FocusRequester() }
    if (!editing) {
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).clickable { editing = true }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BigText(name, modifier = Modifier.weight(1f), maxLines = 1)
            Text("修改", color = C.gold, fontSize = 19.sp)
        }
    } else {
        var focused by remember { mutableStateOf(false) }
        BasicTextField(
            value = text,
            onValueChange = { text = it.replace("\n", "") },
            singleLine = true,
            textStyle = TextStyle(color = C.cream, fontSize = 22.sp),
            cursorBrush = SolidColor(C.gold),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSave(text); editing = false }),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .border(2.dp, C.gold, RoundedCornerShape(10.dp))
                .padding(12.dp)
                .focusRequester(fr)
                .onFocusChanged {
                    if (focused && !it.isFocused) {
                        onSave(text); editing = false
                    }
                    focused = it.isFocused
                },
        )
        LaunchedEffect(Unit) { fr.requestFocus() }
    }
}

@Composable
private fun SwitchRow(title: String, desc: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { set(!on) }, verticalAlignment = Alignment.CenterVertically) {
        BigText(title, modifier = Modifier.weight(1f))
        Switch(
            checked = on, onCheckedChange = set,
            colors = SwitchDefaults.colors(checkedThumbColor = C.navy, checkedTrackColor = C.gold, uncheckedThumbColor = C.sub, uncheckedTrackColor = C.deep),
        )
    }
    BigText(desc, color = C.sub, size = 17.sp, modifier = Modifier.padding(top = 6.dp), maxLines = 4)
}

@Composable
private fun PeerManager(s: UiState, remove: (Set<String>) -> Unit) {
    var checked by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf(false) }
    Card {
        Label("已配對的手機")
        if (s.peers.isEmpty()) BigText("還沒有配對的手機", modifier = Modifier.padding(top = 6.dp))
        s.peers.forEach { p ->
            CheckRow(p.id in checked, { checked = if (p.id in checked) checked - p.id else checked + p.id; hint = false }) {
                BigText(p.name, modifier = Modifier.weight(1f), maxLines = 1)
                Text(if (p.online) "已連線" else "離線", color = if (p.online) C.green else C.dim, fontSize = 18.sp)
            }
        }
        if (s.peers.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            GoldButton("移除勾選的手機", filled = false, color = C.red) { if (checked.isEmpty()) hint = true else confirm = true }
            if (hint) BigText("請先勾選要移除的手機", color = C.amber, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }
    if (confirm) {
        val names = s.peers.filter { it.id in checked }.joinToString("、") { it.name }
        ConfirmDialog("移除手機", "確定要移除「$names」嗎？移除後就不會再跟它同步，檔案不會被刪掉。", "移除", {
            remove(checked); checked = emptySet()
        }) { confirm = false }
    }
}

@Composable
private fun CheckRow(on: Boolean, toggle: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = toggle).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = on, onCheckedChange = { toggle() },
            colors = CheckboxDefaults.colors(checkedColor = C.gold, uncheckedColor = C.sub, checkmarkColor = C.navy),
        )
        Spacer(Modifier.width(4.dp))
        content()
    }
}

// ================= 回收區 =================

@Composable
fun TrashScreen(s: UiState, daysLeft: (TrashItem) -> Int, restore: (Set<String>) -> Unit, delete: (Set<String>) -> Unit, back: () -> Unit) =
    Page("回收區", s.version) {
        var checked by remember { mutableStateOf(setOf<String>()) }
        var confirm by remember { mutableStateOf(false) }
        var hint by remember { mutableStateOf(false) }
        val ids = s.trash.map { it.id }.toSet()
        val sel = checked intersect ids
        BigText("其他手機刪掉、或被新版本取代的檔案，會在這裡保留 30 天。", color = C.sub, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp), maxLines = 4)
        if (s.trash.isEmpty()) {
            Card { BigText("回收區是空的", center = true, modifier = Modifier.fillMaxWidth()) }
        } else {
            // 工具列：先勾選，再按按鈕
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HalfButton(if (sel.size == ids.size) "全不選" else "全選", size = 20.sp) { checked = if (sel.size == ids.size) emptySet() else ids; hint = false }
                HalfButton("還原", size = 20.sp) { if (sel.isEmpty()) hint = true else { restore(sel); checked = emptySet() } }
                HalfButton("永久刪除", color = C.red, size = 20.sp) { if (sel.isEmpty()) hint = true else confirm = true }
            }
            if (hint) BigText("請先勾選檔案", color = C.amber, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            Spacer(Modifier.height(10.dp))
            Card {
                s.trash.forEach { t ->
                    CheckRow(t.id in sel, { checked = if (t.id in checked) checked - t.id else checked + t.id; hint = false }) {
                        Column(Modifier.weight(1f)) {
                            BigText(t.name, size = 20.sp, maxLines = 2)
                            BigText("還剩 ${daysLeft(t)} 天・${t.reason}", color = C.sub, size = 16.sp, maxLines = 2)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        GoldButton("返回", filled = false, onClick = back)
        if (confirm) {
            ConfirmDialog("永久刪除", "確定要永久刪除勾選的 ${sel.size} 個檔案嗎？刪除後就救不回來了。", "永久刪除", {
                delete(sel); checked = emptySet()
            }) { confirm = false }
        }
    }

// ================= 第一次使用 =================

class SetupState(val storage: Boolean, val notify: Boolean, val needNotify: Boolean)

@Composable
fun SetupScreen(
    version: String,
    st: SetupState,
    askStorage: () -> Unit,
    askNotify: () -> Unit,
    done: () -> Unit,
) = Page("第一次使用", version) {
    var warn by remember { mutableStateOf(false) }
    BigText("請依序完成下面的設定，同步才能正常運作", size = 20.sp, center = true, modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp))
    val n = 2
    Step(1, "允許存取檔案", "才能讀寫同步資料夾（一定要）", st.storage, askStorage)
    if (st.needNotify) Step(n, "允許通知", "傳檔時通知列會顯示進度", st.notify, askNotify)
    Spacer(Modifier.height(6.dp))
    GoldButton("開始使用") { if (st.storage) done() else warn = true }
    if (warn && !st.storage) BigText("第 1 項「允許存取檔案」一定要完成", color = C.red, size = 19.sp, center = true, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
}

@Composable
private fun Step(n: Int, title: String, desc: String, ok: Boolean, ask: () -> Unit) {
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(18.dp)).background(if (ok) C.green else C.gold), contentAlignment = Alignment.Center) {
                Text("$n", color = C.navy, fontSize = 20.sp, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.width(12.dp))
            BigText(title, modifier = Modifier.weight(1f))
        }
        BigText(desc, color = C.sub, size = 18.sp, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        if (ok) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CheckCircle, null, tint = C.green, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(8.dp))
                Text("已完成", color = C.green, fontSize = 21.sp)
            }
        } else GoldButton("去設定", filled = false, onClick = ask)
    }
}

// ================= 同步區的檔案（沒有檔案管理 App 時用） =================

@Composable
fun FilesScreen(s: UiState, files: List<FileEntry>, open: (FileEntry) -> Unit, back: () -> Unit) = Page("同步區", s.version) {
    BigText(s.folder, color = C.sub, size = 18.sp, center = true, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
    if (files.isEmpty()) {
        Card { BigText("同步區是空的", center = true, modifier = Modifier.fillMaxWidth()) }
    } else {
        val shown = files.take(300)
        Card {
            shown.forEach { f ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { open(f) }.padding(vertical = 8.dp),
                ) {
                    BigText(f.path.substringAfterLast('/'), size = 20.sp, maxLines = 2)
                    val dir = f.path.substringBeforeLast('/', "")
                    BigText((if (dir.isEmpty()) "" else "$dir・") + SyncFiles.fmtSize(f.size), color = C.sub, size = 16.sp, maxLines = 1)
                }
            }
        }
        if (files.size > shown.size) BigText("只列出最新的 ${shown.size} 個，共 ${fmtNum(files.size)} 個", color = C.sub, size = 17.sp, center = true, modifier = Modifier.fillMaxWidth())
    }
    Spacer(Modifier.height(6.dp))
    GoldButton("返回", filled = false, onClick = back)
}
