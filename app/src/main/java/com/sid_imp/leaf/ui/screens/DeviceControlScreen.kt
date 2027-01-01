package com.sid_imp.leaf.ui.screens
import androidx.compose.ui.res.stringResource

import com.sid_imp.leaf.R

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sid_imp.leaf.ui.CommandRunStatus
import com.sid_imp.leaf.ui.FeatureInfoKey
import com.sid_imp.leaf.ui.MainViewModel
import com.sid_imp.leaf.ui.components.LeavesConsoleCard
import com.sid_imp.leaf.ui.components.OneUiCard
import com.sid_imp.leaf.ui.components.OneUiFeatureInfoDialog
import com.sid_imp.leaf.ui.components.OneUiInfoButton
import com.sid_imp.leaf.ui.components.UnifiedRomPickerDialog
import com.sid_imp.leaf.ui.components.oneUiBounceClick
import com.sid_imp.leaf.ui.theme.*

@Composable
fun DeviceControlScreen(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier
) {
    val isLogExpanded by viewModel.isLogExpanded.collectAsState()
    val isFormattingData by viewModel.isFormattingData.collectAsState()
    val isGrabbingLogs by viewModel.isGrabbingLogs.collectAsState()
    val grabLogsPercent by viewModel.grabLogsProgressPercent.collectAsState()
    val grabLogsStatus by viewModel.grabLogsStatusText.collectAsState()
    val lastGrabbedLogName by viewModel.lastGrabbedLogName.collectAsState()
    val fastbootMode by viewModel.fastbootMode.collectAsState()
    val deviceInfo by viewModel.deviceInfo.collectAsState()
    val commandState by viewModel.commandRunnerState.collectAsState()

    var customCommand by remember { mutableStateOf("") }
    var activeFeatureInfo by remember { mutableStateOf<Pair<FeatureInfoKey, Rect?>?>(null) }
    var showAttachPicker by remember { mutableStateOf(false) }
    var attachPickerOrigin by remember { mutableStateOf<Rect?>(null) }
    val attachDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.attachCommandFile(uri)
        }
    }
    val terminalScrollState = rememberScrollState()
    LaunchedEffect(commandState.terminalLines.size) {
        terminalScrollState.animateScrollTo(terminalScrollState.maxValue)
    }
    val isAdb = fastbootMode.isAdbConnected
    val currentSlot = deviceInfo?.currentSlot?.lowercase()
    val metrics = LocalLeafUiMetrics.current
    val sectionGap = metrics.sectionGapDp.dp

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = metrics.maxContentWidthDp.dp)
                .fillMaxSize()
                .imePadding()
                .padding(
                    horizontal = metrics.screenHorizontalPaddingDp.dp,
                    vertical = if (metrics.isShortHeight) 4.dp else 6.dp
                )
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(if (metrics.isShortHeight) 4.dp else 6.dp))

            // 1. Command Runner Terminal Card
            OneUiCard(
                contentPadding = PaddingValues(metrics.cardPaddingDp.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = null,
                            tint = OneUiEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.ui_command_runner),
                            fontFamily = IosRoundedFontFamily,
                            color = OneUiTextPrimary,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = metrics.cardTitleSp.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (commandState.terminalLines.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(OneUiInnerTile)
                                .oneUiBounceClick(pressedScale = 0.94f) {
                                    viewModel.clearCommandTerminal()
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "Clear",
                                fontFamily = IosRoundedFontFamily,
                                fontSize = metrics.microSp.sp,
                                fontWeight = FontWeight.Bold,
                                color = OneUiTextSecondary
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    OneUiInfoButton(
                        onClick = { bounds -> activeFeatureInfo = FeatureInfoKey.COMMAND_RUNNER to bounds }
                    )
                }

                // Upper Status Banner (Success / Failed / Running)
                if (commandState.status != CommandRunStatus.IDLE) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val isSuccess = commandState.status == CommandRunStatus.SUCCESS
                    val isFailed = commandState.status == CommandRunStatus.FAILED
                    val bannerBg = when {
                        isSuccess -> OneUiEmerald.copy(alpha = 0.16f)
                        isFailed -> OneUiDangerRed.copy(alpha = 0.16f)
                        else -> OneUiCyan.copy(alpha = 0.16f)
                    }
                    val bannerAccent = when {
                        isSuccess -> OneUiEmerald
                        isFailed -> OneUiDangerRed
                        else -> OneUiCyan
                    }
                    val bannerIcon = when {
                        isSuccess -> Icons.Default.CheckCircle
                        isFailed -> Icons.Default.Error
                        else -> Icons.Default.Sync
                    }
                    val statusPrefix = when {
                        isSuccess -> "Success"
                        isFailed -> "Failed"
                        else -> "Running"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(OneUiChipShape)
                            .background(bannerBg)
                            .border(1.dp, bannerAccent.copy(alpha = 0.45f), OneUiChipShape)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = bannerIcon,
                            contentDescription = statusPrefix,
                            tint = bannerAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (commandState.statusText.isNotBlank()) {
                                "$statusPrefix  •  ${commandState.statusText}"
                            } else {
                                statusPrefix
                            },
                            fontFamily = IosRoundedFontFamily,
                            fontSize = metrics.captionSp.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = bannerAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.height(if (metrics.isShortHeight) 10.dp else 12.dp))

                // Dynamic Terminal Output Window (minimal until command runs, expands with stack)
                val maxTerminalHeight = if (metrics.isShortHeight) 280.dp else 360.dp
                val targetTerminalHeight = if (commandState.terminalLines.isEmpty() && commandState.status == CommandRunStatus.IDLE) {
                    42.dp
                } else {
                    (28 + commandState.terminalLines.size.coerceAtLeast(1) * 18).dp
                        .coerceIn(72.dp, maxTerminalHeight)
                }
                val animatedTerminalHeight by animateDpAsState(
                    targetValue = targetTerminalHeight,
                    animationSpec = tween(durationMillis = 220),
                    label = "commandTerminalHeight"
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(animatedTerminalHeight)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF070D0A))
                        .border(1.dp, Color(0xFF1A2D23), RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    if (commandState.terminalLines.isEmpty()) {
                        Text(
                            text = if (isAdb) {
                                "$ Ready — type 'adb shell ...', 'adb devices', or attach a .zip for 'adb sideload'"
                            } else {
                                "$ Ready — type a command or attach an .img file (e.g. fastboot flash boot)"
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = metrics.captionSp.sp,
                            color = OneUiTextMuted
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(terminalScrollState),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            commandState.terminalLines.forEach { line ->
                                val lineColor = when {
                                    line.startsWith("✓") -> OneUiEmerald
                                    line.startsWith("✗") -> OneUiDangerRed
                                    line.startsWith(">") -> OneUiCyan
                                    line.startsWith("(bootloader)") -> OneUiMint
                                    else -> OneUiTextPrimary
                                }
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = metrics.captionSp.sp,
                                    lineHeight = (metrics.captionSp + 4f).sp,
                                    color = lineColor
                                )
                            }
                        }
                    }
                }

                // Attached File Chip
                if (commandState.attachedUri != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(CircleShape)
                            .background(OneUiEmerald.copy(alpha = 0.14f))
                            .border(1.dp, OneUiEmerald.copy(alpha = 0.42f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.AttachFile,
                            contentDescription = null,
                            tint = OneUiEmerald,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "${commandState.attachedName} (${viewModel.formatBytes(commandState.attachedSizeBytes)})",
                            fontFamily = IosRoundedFontFamily,
                            fontSize = metrics.captionSp.sp,
                            fontWeight = FontWeight.Bold,
                            color = OneUiTextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(OneUiInnerTile)
                                .oneUiBounceClick(pressedScale = 0.90f) {
                                    viewModel.clearAttachedCommandFile()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Detach",
                                tint = OneUiTextSecondary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                val inputHeight = metrics.actionPillMinHeightDp.dp.coerceAtLeast(44.dp)
                val submitCommand: () -> Unit = {
                    if (customCommand.isNotBlank()) {
                        viewModel.executeCustomCommand(customCommand)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(inputHeight)
                            .clip(CircleShape)
                            .background(OneUiInnerTile)
                            .padding(horizontal = metrics.cardPaddingDp.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        BasicTextField(
                            value = customCommand,
                            onValueChange = { customCommand = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .onPreviewKeyEvent { evt ->
                                    if (evt.type == KeyEventType.KeyUp &&
                                        (evt.key == Key.Enter || evt.key == Key.NumPadEnter)
                                    ) {
                                        submitCommand()
                                        true
                                    } else {
                                        false
                                    }
                                },
                            singleLine = true,
                            cursorBrush = SolidColor(OneUiEmerald),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = { submitCommand() },
                                onDone = { submitCommand() }
                            ),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                color = OneUiTextPrimary,
                                fontSize = metrics.subtitleSp.sp
                            ),
                            decorationBox = { innerTextField ->
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    if (customCommand.isEmpty()) {
                                        Text(
                                            text = if (isAdb) "adb shell ..., sideload" else "fastboot flash boot, getvar all...",
                                            fontSize = metrics.captionSp.sp,
                                            color = OneUiTextMuted,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    innerTextField()
                                }
                            }
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // Attach File Button (Inbuilt File Manager)
                    Box(
                        modifier = Modifier
                            .size(inputHeight)
                            .onGloballyPositioned { coords -> attachPickerOrigin = coords.boundsInWindow() }
                            .clip(CircleShape)
                            .background(
                                if (commandState.attachedUri != null) {
                                    OneUiEmerald.copy(alpha = 0.22f)
                                } else {
                                    OneUiInnerTile
                                }
                            )
                            .oneUiBounceClick(pressedScale = 0.90f) {
                                showAttachPicker = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.AttachFile,
                            contentDescription = "Attach File",
                            tint = if (commandState.attachedUri != null) OneUiEmerald else OneUiTextPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    Box(
                        modifier = Modifier
                            .size(inputHeight)
                            .clip(CircleShape)
                            .background(OneUiEmerald)
                            .oneUiBounceClick(pressedScale = 0.90f) {
                                submitCommand()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = stringResource(R.string.ui_run_command),
                            tint = OneUiEmeraldDeep,
                            modifier = Modifier.size(21.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(sectionGap))

            // 2. Set Active Slot OneUI Card
            OneUiCard(
                contentPadding = PaddingValues(metrics.cardPaddingDp.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.SwapHoriz,
                            contentDescription = null,
                            tint = OneUiEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.ui_set_active_slot),
                            fontFamily = IosRoundedFontFamily,
                            color = OneUiTextPrimary,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = metrics.cardTitleSp.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    OneUiInfoButton(
                        onClick = { bounds -> activeFeatureInfo = FeatureInfoKey.SET_ACTIVE_SLOT to bounds }
                    )
                }

                Spacer(modifier = Modifier.height(if (metrics.isShortHeight) 10.dp else 12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("a" to "Slot A", "b" to "Slot B").forEach { (slotKey, label) ->
                        val isCurrent = currentSlot == slotKey
                        val bg by animateColorAsState(
                            targetValue = if (isCurrent) OneUiActiveSurface else OneUiInnerTile,
                            animationSpec = tween(180),
                            label = "activeSlotTileBg"
                        )
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = metrics.actionPillMinHeightDp.dp)
                                .clip(CircleShape)
                                .background(bg)
                                .oneUiBounceClick(pressedScale = 0.96f) { viewModel.setActiveSlot(slotKey) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (isCurrent) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(OneUiEmerald)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Text(
                                text = label,
                                fontFamily = IosRoundedFontFamily,
                                fontSize = metrics.bodySp.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (isCurrent) OneUiEmerald else OneUiTextPrimary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(sectionGap))

            // 3b. Grab Device Logs Card (OS ADB, Recovery ADB, Bootloader & FastbootD)
            OneUiCard(
                contentPadding = PaddingValues(metrics.cardPaddingDp.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Description,
                            contentDescription = null,
                            tint = OneUiEmerald,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.pc_grab_logs_title),
                            fontFamily = IosRoundedFontFamily,
                            color = OneUiTextPrimary,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = metrics.cardTitleSp.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OneUiInfoButton(
                        onClick = { bounds -> activeFeatureInfo = FeatureInfoKey.GRAB_LOGS to bounds }
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.pc_grab_logs_sub),
                    fontFamily = IosRoundedFontFamily,
                    color = OneUiTextSecondary,
                    fontSize = metrics.captionSp.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )

                if (isGrabbingLogs) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(OneUiInnerTile)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = grabLogsStatus.ifBlank { stringResource(R.string.pc_grab_logs_btn) },
                                    fontFamily = IosRoundedFontFamily,
                                    color = OneUiEmerald,
                                    fontSize = metrics.captionSp.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${grabLogsPercent.coerceIn(0, 100)}%",
                                    fontFamily = IosRoundedFontFamily,
                                    color = OneUiTextPrimary,
                                    fontSize = metrics.captionSp.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(7.dp)
                                    .clip(CircleShape)
                                    .background(OneUiCardSurface)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth((grabLogsPercent.coerceIn(0, 100) / 100f))
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .background(OneUiEmerald)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isGrabbingLogs) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = metrics.actionPillMinHeightDp.dp)
                                .clip(CircleShape)
                                .background(OneUiDangerSurface)
                                .oneUiBounceClick(pressedScale = 0.96f) { viewModel.cancelGrabDeviceLogs() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = null,
                                tint = OneUiDangerRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_cancel),
                                fontFamily = IosRoundedFontFamily,
                                color = OneUiDangerRed,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = metrics.bodySp.sp
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .weight(if (lastGrabbedLogName.isNotBlank()) 1.5f else 1f)
                                .defaultMinSize(minHeight = metrics.actionPillMinHeightDp.dp)
                                .clip(CircleShape)
                                .background(OneUiEmerald)
                                .oneUiBounceClick(pressedScale = 0.96f) { viewModel.grabDeviceLogs() }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = null,
                                tint = OneUiEmeraldDeep,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.pc_grab_logs_btn),
                                fontFamily = IosRoundedFontFamily,
                                color = OneUiEmeraldDeep,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = metrics.bodySp.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (lastGrabbedLogName.isNotBlank()) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = metrics.actionPillMinHeightDp.dp)
                                    .clip(CircleShape)
                                    .background(OneUiInnerTile)
                                    .oneUiBounceClick(pressedScale = 0.96f) { viewModel.shareGrabbedLogs() }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Share,
                                    contentDescription = null,
                                    tint = OneUiMint,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = stringResource(R.string.ui_share_zip),
                                    fontFamily = IosRoundedFontFamily,
                                    color = OneUiMint,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = metrics.subtitleSp.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(sectionGap))

            // 4. Crimson Format Data Card
            OneUiCard(
                modifier = Modifier.oneUiBounceClick(enabled = !isFormattingData, pressedScale = 0.975f) {
                    viewModel.formatData()
                },
                containerColor = if (isFormattingData) OneUiDangerActiveSurface else OneUiDangerSurface,
                contentPadding = PaddingValues(
                    horizontal = metrics.innerCardPaddingDp.dp.coerceAtLeast(12.dp),
                    vertical = 12.dp
                )
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(metrics.badgeMediumSizeDp.dp)
                                .clip(CircleShape)
                                .background(OneUiDangerBadge),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteForever,
                                contentDescription = stringResource(R.string.ui_format_data),
                                tint = OneUiDangerRed,
                                modifier = Modifier.size((metrics.badgeMediumSizeDp * 0.50f).dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(if (metrics.isCompactWidth) 10.dp else 12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isFormattingData) "Formatting Data..." else "Format Data",
                                fontFamily = IosRoundedFontFamily,
                                fontSize = metrics.bodySp.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = OneUiDangerRed,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = stringResource(R.string.ui_erases_all_files_apps_lock_data),
                                fontFamily = IosRoundedFontFamily,
                                fontSize = metrics.captionSp.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = OneUiTextMuted,
                                maxLines = if (metrics.isNarrowOrZoomed) 2 else 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (metrics.isCompactWidth) 6.dp else 8.dp)
                    ) {
                        OneUiInfoButton(
                            onClick = { bounds -> activeFeatureInfo = FeatureInfoKey.FORMAT_DATA to bounds },
                            tint = OneUiDangerRed,
                            badgeBg = OneUiDangerBadge
                        )
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            tint = OneUiDangerRed,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(sectionGap))

            LeavesConsoleCard(
                logsFlow = viewModel.logs,
                isExpanded = isLogExpanded,
                onToggleExpanded = { viewModel.toggleLogExpanded() },
                onClearLogs = { viewModel.clearLogs() },
                onShareLog = { viewModel.shareLogFile() },
                consoleHeight = metrics.consoleDefaultHeightDp.dp
            )

            Spacer(modifier = Modifier.height(if (metrics.isShortHeight) 68.dp else 78.dp))
        }
    }

    activeFeatureInfo?.let { (infoKey, origin) ->
        OneUiFeatureInfoDialog(
            featureKey = infoKey,
            originBounds = origin,
            onDismiss = { activeFeatureInfo = null }
        )
    }

    if (showAttachPicker) {
        UnifiedRomPickerDialog(
            originBounds = attachPickerOrigin,
            attachFileMode = true,
            onDismissRequest = { showAttachPicker = false },
            onZipFileSelected = { pickedFile ->
                showAttachPicker = false
                viewModel.attachCommandFile(pickedFile)
            },
            onFileSelected = { pickedFile ->
                showAttachPicker = false
                viewModel.attachCommandFile(pickedFile)
            },
            onLaunchSystemZipPicker = {
                showAttachPicker = false
                attachDocumentLauncher.launch(arrayOf("*/*"))
            }
        )
    }
}
