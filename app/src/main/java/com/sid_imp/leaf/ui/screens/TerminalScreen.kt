package com.sid_imp.leaf.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sid_imp.leaf.terminal.Vt100Terminal
import com.sid_imp.leaf.ui.theme.*
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TerminalConnectionMode {
    OFFLINE,
    ADB_PTY,
    ADB_SHELL,
    FASTBOOT
}

@Composable
fun TerminalScreen(
    terminal: Vt100Terminal,
    mode: TerminalConnectionMode,
    isConnected: Boolean,
    isConnecting: Boolean,
    statusText: String,
    isRecording: Boolean = false,
    recordingLabel: String = "",
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSendRaw: (ByteArray) -> Unit,
    onSendLine: (String) -> Unit,
    onResize: (cols: Int, rows: Int) -> Unit,
    onClear: () -> Unit,
    onStartRecording: (Uri, String) -> Boolean = { _, _ -> false },
    onStopRecording: () -> Unit = {}
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val density = LocalDensity.current
    val revision by terminal.revision.collectAsState()
    val snapshot = remember(revision) { terminal.snapshot() }

    var fontSizeSp by remember { mutableStateOf(12f) }
    var inputText by remember { mutableStateOf("") }
    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }
    var showQuickChips by remember { mutableStateOf(true) }
    var showSaveMenu by remember { mutableStateOf(false) }
    var cursorBlink by remember { mutableStateOf(true) }
    var commandHistory by remember { mutableStateOf(listOf<String>()) }
    var historyIndex by remember { mutableStateOf(-1) }

    val saveAsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val txt = terminal.getPlainText()
            runCatching {
                context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                    out.write(txt.toByteArray(Charsets.UTF_8))
                } ?: error("Could not open selected file")
                Toast.makeText(context, "Saved log file", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(context, "Save failed: ${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val recordAsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "leaf_record.txt"
            if (onStartRecording(uri, name)) {
                Toast.makeText(context, "Recording live output to $name", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(context, "Failed to start recording", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val listState = rememberLazyListState()
    val textMeasurer = rememberTextMeasurer()

    LaunchedEffect(Unit) {
        while (true) {
            delay(550)
            cursorBlink = !cursorBlink
        }
    }

    // Auto-scroll to bottom when new output arrives (unless user scrolled up)
    LaunchedEffect(snapshot.lines.size, revision, snapshot.inAltScreen) {
        if (snapshot.inAltScreen) {
            listState.scrollToItem(snapshot.scrollbackCount)
        } else {
            val total = snapshot.lines.size
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearBottom = total <= 1 || lastVisible >= total - 5
            if (nearBottom && total > 0) {
                listState.scrollToItem(total - 1)
            }
        }
    }

    val charMetrics = remember(fontSizeSp, density) {
        val result = textMeasurer.measure(
            text = AnnotatedString("M"),
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp * 1.25f).sp
            )
        )
        Pair(
            result.size.width.coerceAtLeast(1),
            result.size.height.coerceAtLeast(1)
        )
    }

    fun sendWithModifiers(raw: String) {
        if (raw.isEmpty()) return
        if (mode == TerminalConnectionMode.FASTBOOT) {
            onSendLine(raw)
            return
        }
        val out = ArrayList<Byte>()
        for (ch in raw) {
            var code = ch.code
            if (ctrlActive && ch.isLetter()) {
                code = (ch.uppercaseChar().code) and 0x1F
                ctrlActive = false
            } else if (ctrlActive && ch == ' ') {
                code = 0
                ctrlActive = false
            }
            if (altActive) {
                out.add(0x1B)
                altActive = false
            }
            if (code in 0..127) {
                out.add(code.toByte())
            } else {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) out.add(b)
            }
        }
        onSendRaw(out.toByteArray())
    }

    fun sendArrow(code: Char) {
        val prefix = if (terminal.applicationCursorKeys) "\u001bO" else "\u001b["
        onSendRaw("$prefix$code".toByteArray(Charsets.UTF_8))
    }

    fun submitInput() {
        val text = inputText
        if (text.isNotEmpty()) {
            commandHistory = (commandHistory.filterNot { it == text } + text).takeLast(50)
            historyIndex = -1
        }
        if (mode == TerminalConnectionMode.FASTBOOT) {
            if (text.isNotBlank()) onSendLine(text)
        } else {
            if (ctrlActive || altActive) {
                sendWithModifiers(text)
            } else {
                onSendRaw((text + "\r").toByteArray(Charsets.UTF_8))
            }
        }
        inputText = ""
    }

    val modeLabel = when (mode) {
        TerminalConnectionMode.ADB_PTY -> "ADB PTY"
        TerminalConnectionMode.ADB_SHELL -> "ADB Shell"
        TerminalConnectionMode.FASTBOOT -> "Fastboot"
        TerminalConnectionMode.OFFLINE -> "Offline"
    }
    val modeColor = when (mode) {
        TerminalConnectionMode.ADB_PTY -> OneUiEmerald
        TerminalConnectionMode.ADB_SHELL -> OneUiMint
        TerminalConnectionMode.FASTBOOT -> OneUiCyan
        TerminalConnectionMode.OFFLINE -> Color(0xFFFF6B6B)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0F14))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
            .windowInsetsPadding(WindowInsets.systemBars)
            .imePadding()
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF101720))
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1A2430))
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Terminal",
                        fontFamily = IosRoundedFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color.White,
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(modeColor.copy(alpha = 0.16f))
                            .border(0.75.dp, modeColor.copy(alpha = 0.5f), CircleShape)
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = if (isConnecting) "Connecting..." else modeLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = modeColor,
                            maxLines = 1
                        )
                    }
                    if (isRecording) {
                        Spacer(modifier = Modifier.width(5.dp))
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color(0xFFFF4D4D).copy(alpha = 0.22f))
                                .border(0.75.dp, Color(0xFFFF4D4D), CircleShape)
                                .clickable {
                                    onStopRecording()
                                    Toast.makeText(context, "Stopped recording", Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "REC",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFFFF6B6B),
                                maxLines = 1
                            )
                        }
                    }
                }
                Text(
                    text = if (isRecording && recordingLabel.isNotBlank()) {
                        "REC → $recordingLabel"
                    } else {
                        statusText.ifBlank { "${snapshot.cols}×${snapshot.rows}" }
                    },
                    fontSize = 10.sp,
                    color = if (isRecording) Color(0xFFFF8A8A) else Color(0xFF8B98A8),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            SmallHeaderIcon(
                icon = if (isConnected && mode != TerminalConnectionMode.FASTBOOT) Icons.Default.Stop else Icons.Default.Refresh,
                contentDescription = if (isConnected) "Stop session" else "Reconnect",
                tint = if (isConnected && mode != TerminalConnectionMode.FASTBOOT) Color(0xFFFF6B6B) else OneUiEmerald
            ) {
                if (isConnected && mode != TerminalConnectionMode.FASTBOOT) onDisconnect() else onReconnect()
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box {
                SmallHeaderIcon(
                    icon = Icons.Default.Download,
                    contentDescription = "Save or record logs",
                    tint = if (isRecording) Color(0xFFFF6B6B) else Color(0xFFD5E1EE)
                ) {
                    showSaveMenu = true
                }
                DropdownMenu(
                    expanded = showSaveMenu,
                    onDismissRequest = { showSaveMenu = false },
                    modifier = Modifier.background(Color(0xFF141D28))
                ) {
                    DropdownMenuItem(
                        text = { Text("Save to Download/LeafFlasher", color = Color.White, fontSize = 13.sp) },
                        onClick = {
                            showSaveMenu = false
                            saveTerminalLogToDownloads(context, terminal.getPlainText())
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Save As… (custom folder)", color = Color.White, fontSize = 13.sp) },
                        onClick = {
                            showSaveMenu = false
                            saveAsLauncher.launch(terminalLogFileName())
                        }
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = if (isRecording) "Stop Live Record" else "Start Live Record… (no limit)",
                                color = if (isRecording) Color(0xFFFF6B6B) else OneUiEmerald,
                                fontSize = 13.sp
                            )
                        },
                        onClick = {
                            showSaveMenu = false
                            if (isRecording) {
                                onStopRecording()
                                Toast.makeText(context, "Stopped recording", Toast.LENGTH_SHORT).show()
                            } else {
                                recordAsLauncher.launch(terminalLogFileName().replace("leaf_terminal_", "leaf_live_"))
                            }
                        }
                    )
                }
            }
            Spacer(modifier = Modifier.width(4.dp))
            SmallHeaderIcon(Icons.Default.Share, "Share .txt") {
                shareTerminalLogAsFile(context, terminal.getPlainText())
            }
            Spacer(modifier = Modifier.width(4.dp))
            SmallHeaderIcon(Icons.Default.DeleteSweep, "Clear") { onClear() }
        }

        // Quick-command chips
        if (showQuickChips) {
            val chips = if (mode == TerminalConnectionMode.FASTBOOT) {
                listOf("getvar all", "getvar current-slot", "getvar product", "reboot bootloader", "reboot recovery", "reboot")
            } else {
                listOf(
                    "su",
                    "su -c dmesg",
                    "su -c \"dmesg -w\"",
                    "logcat -d",
                    "logcat",
                    "logcat -c",
                    "dmesg",
                    "getprop",
                    "ps -A",
                    "uname -a",
                    "df -h",
                    "top",
                    "ls -la /sdcard"
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0D141C))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                chips.forEach { cmd ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF172230))
                            .border(0.75.dp, Color(0xFF263547), RoundedCornerShape(8.dp))
                            .clickable {
                                if (mode == TerminalConnectionMode.FASTBOOT) {
                                    onSendLine(cmd)
                                } else {
                                    onSendRaw((cmd + "\r").toByteArray(Charsets.UTF_8))
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = cmd,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = OneUiMint
                        )
                    }
                }
            }
        }

        // Terminal Output Viewport
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color(0xFF070B0F))
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .onSizeChanged { size ->
                    val cw = charMetrics.first
                    val ch = charMetrics.second
                    val newCols = (size.width / cw).coerceIn(20, 240)
                    val newRows = (size.height / ch).coerceIn(8, 120)
                    if (newCols != snapshot.cols || newRows != snapshot.rows) {
                        onResize(newCols, newRows)
                    }
                }
        ) {
            val baseStyle = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp * 1.25f).sp,
                color = Color(Vt100Terminal.DEFAULT_FG)
            )

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize()
            ) {
                val startIdx = if (snapshot.inAltScreen) snapshot.scrollbackCount else 0
                val visibleLines = if (startIdx > 0 && startIdx < snapshot.lines.size) {
                    snapshot.lines.subList(startIdx, snapshot.lines.size)
                } else {
                    snapshot.lines
                }

                itemsIndexed(visibleLines) { idx, row ->
                    val absIdx = startIdx + idx
                    val isCursorRow = snapshot.cursorVisible &&
                        absIdx == snapshot.scrollbackCount + snapshot.cursorRow
                    val lineAnnotated = remember(row, isCursorRow, snapshot.cursorCol, cursorBlink) {
                        renderRow(
                            row = row,
                            cursorCol = if (isCursorRow && cursorBlink) snapshot.cursorCol else -1
                        )
                    }
                    Text(
                        text = lineAnnotated,
                        style = baseStyle,
                        softWrap = false,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Extra Keys Toolbar (ESC / TAB / CTRL / ALT / ^C / ^D / ^Z / ^L / arrows)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF101720))
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            KeyChip("ESC") { onSendRaw(byteArrayOf(0x1B)) }
            KeyChip("TAB") { onSendRaw(byteArrayOf(0x09)) }
            KeyChip("CTRL", active = ctrlActive) { ctrlActive = !ctrlActive }
            KeyChip("ALT", active = altActive) { altActive = !altActive }
            KeyChip("^C", tint = Color(0xFFFF6B6B)) { onSendRaw(byteArrayOf(0x03)) }
            KeyChip("^D") { onSendRaw(byteArrayOf(0x04)) }
            KeyChip("^Z") { onSendRaw(byteArrayOf(0x1A)) }
            KeyChip("^L") { onSendRaw(byteArrayOf(0x0C)) }
            KeyChip("↑") {
                if (mode == TerminalConnectionMode.FASTBOOT) {
                    if (commandHistory.isNotEmpty()) {
                        historyIndex = if (historyIndex < 0) commandHistory.lastIndex else (historyIndex - 1).coerceAtLeast(0)
                        inputText = commandHistory[historyIndex]
                    }
                } else {
                    sendArrow('A')
                }
            }
            KeyChip("↓") {
                if (mode == TerminalConnectionMode.FASTBOOT) {
                    if (historyIndex >= 0) {
                        historyIndex++
                        if (historyIndex >= commandHistory.size) {
                            historyIndex = -1
                            inputText = ""
                        } else {
                            inputText = commandHistory[historyIndex]
                        }
                    }
                } else {
                    sendArrow('B')
                }
            }
            KeyChip("←") { sendArrow('D') }
            KeyChip("→") { sendArrow('C') }
            KeyChip("HOME") { onSendRaw("\u001b[H".toByteArray(Charsets.UTF_8)) }
            KeyChip("END") { onSendRaw("\u001b[F".toByteArray(Charsets.UTF_8)) }
            KeyChip("PGUP") { onSendRaw("\u001b[5~".toByteArray(Charsets.UTF_8)) }
            KeyChip("PGDN") { onSendRaw("\u001b[6~".toByteArray(Charsets.UTF_8)) }
            KeyChip("COPY") {
                val txt = terminal.getPlainText()
                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("LeafFlasher Terminal", txt))
                Toast.makeText(context, "Copied terminal output", Toast.LENGTH_SHORT).show()
            }
            KeyChip("A−") { fontSizeSp = (fontSizeSp - 1f).coerceAtLeast(9f) }
            KeyChip("A+") { fontSizeSp = (fontSizeSp + 1f).coerceAtMost(20f) }
            KeyChip(if (showQuickChips) "Chips−" else "Chips+") { showQuickChips = !showQuickChips }
        }

        // Command Input Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF141D28))
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (mode == TerminalConnectionMode.FASTBOOT) "fastboot>" else "$",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = modeColor,
                modifier = Modifier.padding(end = 6.dp)
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0A0F14))
                    .border(0.75.dp, Color(0xFF28374A), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                if (inputText.isEmpty()) {
                    Text(
                        text = if (mode == TerminalConnectionMode.FASTBOOT) {
                            "Type fastboot command..."
                        } else {
                            "Type command (sh, su, logcat, dmesg...)"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = Color(0xFF5D6B7C),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = inputText,
                    onValueChange = { newVal ->
                        if (newVal.contains('\n')) {
                            val parts = newVal.split('\n')
                            inputText = parts.first()
                            submitInput()
                            val rest = parts.drop(1).joinToString("\n")
                            if (rest.isNotEmpty()) inputText = rest
                        } else {
                            inputText = newVal
                        }
                    },
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = Color.White
                    ),
                    cursorBrush = SolidColor(OneUiEmerald),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrect = false,
                        imeAction = ImeAction.Send
                    ),
                    keyboardActions = KeyboardActions(onSend = { submitInput() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(OneUiEmerald)
                    .clickable { submitInput() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send",
                    tint = Color(0xFF06130B),
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    }
}

@Composable
private fun SmallHeaderIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color = Color(0xFFD5E1EE),
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Color(0xFF1A2430))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun KeyChip(
    label: String,
    active: Boolean = false,
    tint: Color = Color(0xFFD5E1EE),
    onClick: () -> Unit
) {
    val bg = if (active) OneUiEmerald.copy(alpha = 0.25f) else Color(0xFF1A2430)
    val border = if (active) OneUiEmerald else Color(0xFF2B3A4D)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(0.75.dp, border, RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 11.sp,
            color = if (active) OneUiEmerald else tint
        )
    }
}

private fun terminalLogFileName(): String {
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    return "leaf_terminal_$stamp.txt"
}

private fun shareTerminalLogAsFile(context: Context, content: String) {
    if (content.isBlank()) {
        Toast.makeText(context, "Terminal output is empty", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val dir = File(context.cacheDir, "shared_logs").apply { mkdirs() }
        val file = File(dir, terminalLogFileName())
        file.writeText(content, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(context.contentResolver, file.name, uri)
        }
        val chooser = Intent.createChooser(share, "Share ${file.name}").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(chooser)
    }.onFailure { err ->
        Toast.makeText(context, "Share failed: ${err.message}", Toast.LENGTH_SHORT).show()
    }
}

private fun saveTerminalLogToDownloads(context: Context, content: String) {
    if (content.isBlank()) {
        Toast.makeText(context, "Terminal output is empty", Toast.LENGTH_SHORT).show()
        return
    }
    val fileName = terminalLogFileName()
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/LeafFlasher")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create file in Downloads")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            } ?: error("Could not open output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            Toast.makeText(context, "Saved to Download/LeafFlasher/$fileName", Toast.LENGTH_LONG).show()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "LeafFlasher"
            ).apply { mkdirs() }
            val file = File(dir, fileName)
            file.writeText(content, Charsets.UTF_8)
            Toast.makeText(context, "Saved to ${file.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }.onFailure { err ->
        Toast.makeText(context, "Save failed: ${err.message}", Toast.LENGTH_SHORT).show()
    }
}

private fun renderRow(row: Array<Vt100Terminal.Cell>, cursorCol: Int): AnnotatedString {
    var lastNonBlank = row.size - 1
    while (lastNonBlank >= 0 && row[lastNonBlank].ch == ' ' && row[lastNonBlank].bg == Vt100Terminal.DEFAULT_BG && lastNonBlank != cursorCol) {
        lastNonBlank--
    }
    if (cursorCol in row.indices && cursorCol > lastNonBlank) lastNonBlank = cursorCol
    if (lastNonBlank < 0) return AnnotatedString(" ")

    return buildAnnotatedString {
        for (c in 0..lastNonBlank) {
            val cell = row[c]
            val isCursor = (c == cursorCol)
            val isReverse = (cell.attrs and Vt100Terminal.ATTR_REVERSE) != 0 || isCursor
            var fg = Color(cell.fg)
            var bg = if (cell.bg == Vt100Terminal.DEFAULT_BG) Color.Transparent else Color(cell.bg)
            if (isReverse) {
                val tmp = fg
                fg = if (bg == Color.Transparent) Color(0xFF070B0F) else bg
                bg = if (isCursor) Color(0xFF3DDC84) else tmp
            }
            if ((cell.attrs and Vt100Terminal.ATTR_DIM) != 0) fg = fg.copy(alpha = 0.65f)
            val style = SpanStyle(
                color = fg,
                background = bg,
                fontWeight = if ((cell.attrs and Vt100Terminal.ATTR_BOLD) != 0) FontWeight.Bold else null,
                fontStyle = if ((cell.attrs and Vt100Terminal.ATTR_ITALIC) != 0) FontStyle.Italic else null,
                textDecoration = when {
                    (cell.attrs and Vt100Terminal.ATTR_UNDERLINE) != 0 && (cell.attrs and Vt100Terminal.ATTR_STRIKE) != 0 ->
                        TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
                    (cell.attrs and Vt100Terminal.ATTR_UNDERLINE) != 0 -> TextDecoration.Underline
                    (cell.attrs and Vt100Terminal.ATTR_STRIKE) != 0 -> TextDecoration.LineThrough
                    else -> null
                }
            )
            val start = length
            append(cell.ch)
            if (cell.fg != Vt100Terminal.DEFAULT_FG ||
                cell.bg != Vt100Terminal.DEFAULT_BG ||
                cell.attrs != 0 ||
                isCursor
            ) {
                addStyle(style, start, length)
            }
        }
    }
}
