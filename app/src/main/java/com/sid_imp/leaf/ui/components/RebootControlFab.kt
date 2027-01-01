package com.sid_imp.leaf.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.StayCurrentPortrait
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sid_imp.leaf.R
import com.sid_imp.leaf.fastboot.FastbootMode
import com.sid_imp.leaf.ui.theme.IosRoundedFontFamily
import com.sid_imp.leaf.ui.theme.LocalLeafUiMetrics
import com.sid_imp.leaf.ui.theme.OneUiAmber
import com.sid_imp.leaf.ui.theme.OneUiAmoledBlack
import com.sid_imp.leaf.ui.theme.OneUiCardSubtleRim
import com.sid_imp.leaf.ui.theme.OneUiCardSurface
import com.sid_imp.leaf.ui.theme.OneUiCyan
import com.sid_imp.leaf.ui.theme.OneUiDangerRed
import com.sid_imp.leaf.ui.theme.OneUiEmerald
import com.sid_imp.leaf.ui.theme.OneUiEmeraldDeep
import com.sid_imp.leaf.ui.theme.OneUiInnerTile
import com.sid_imp.leaf.ui.theme.OneUiMint
import com.sid_imp.leaf.ui.theme.OneUiTextPrimary

private data class RebootFabAction(
    val target: String,
    val labelRes: Int,
    val icon: ImageVector
)

private val rebootFabActions = listOf(
    RebootFabAction(target = "", labelRes = R.string.ui_reboot_system, icon = Icons.Default.PowerSettingsNew),
    RebootFabAction(target = "bootloader", labelRes = R.string.ui_bootloader, icon = Icons.Default.StayCurrentPortrait),
    RebootFabAction(target = "fastboot", labelRes = R.string.ui_fastbootd, icon = Icons.Default.Bolt),
    RebootFabAction(target = "recovery", labelRes = R.string.ui_recovery, icon = Icons.Default.RestartAlt)
)

@Composable
fun RebootControlFab(
    expanded: Boolean,
    mode: FastbootMode,
    bottomClearance: Dp,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    onReboot: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val metrics = LocalLeafUiMetrics.current
    val fabSize = if (metrics.isShortHeight) 48.dp else 54.dp

    val statusDotColor = when (mode) {
        FastbootMode.BOOTLOADER,
        FastbootMode.FASTBOOTD -> OneUiEmerald
        FastbootMode.ADB_SIDELOAD,
        FastbootMode.RECONNECTING -> OneUiCyan
        FastbootMode.ADB_RECOVERY,
        FastbootMode.ADB -> OneUiMint
        FastbootMode.OS_MTP -> OneUiAmber
        FastbootMode.DISCONNECTED -> OneUiDangerRed
    }

    val fabBg by animateColorAsState(
        targetValue = if (expanded) OneUiInnerTile else OneUiEmerald,
        animationSpec = tween(180),
        label = "rebootFabBg"
    )
    val fabFg by animateColorAsState(
        targetValue = if (expanded) OneUiTextPrimary else OneUiEmeraldDeep,
        animationSpec = tween(180),
        label = "rebootFabFg"
    )
    val fabShape = if (expanded) CircleShape else RoundedCornerShape(18.dp)
    val iconRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "rebootFabRotation"
    )

    Box(modifier = modifier.fillMaxSize()) {
        // Consuming scrim while expanded so taps never pass through to underlying content
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(120))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .windowInsetsPadding(
                    WindowInsets.navigationBars.union(
                        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
                    )
                )
                .padding(
                    end = metrics.screenHorizontalPaddingDp.dp,
                    bottom = bottomClearance
                ),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(160)) +
                    slideInVertically(
                        animationSpec = spring(
                            dampingRatio = 0.82f,
                            stiffness = Spring.StiffnessMedium
                        ),
                        initialOffsetY = { it / 3 }
                    ) +
                    scaleIn(
                        animationSpec = tween(160, easing = FastOutSlowInEasing),
                        initialScale = 0.9f
                    ),
                exit = fadeOut(tween(120)) +
                    slideOutVertically(
                        animationSpec = tween(120),
                        targetOffsetY = { it / 4 }
                    ) +
                    scaleOut(
                        animationSpec = tween(120),
                        targetScale = 0.92f
                    )
            ) {
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    rebootFabActions.forEach { action ->
                        val label = stringResource(action.labelRes)
                        Row(
                            modifier = Modifier
                                .shadow(
                                    elevation = 10.dp,
                                    shape = RoundedCornerShape(18.dp),
                                    ambientColor = Color.Black.copy(alpha = 0.5f),
                                    spotColor = Color.Black.copy(alpha = 0.5f)
                                )
                                .clip(RoundedCornerShape(18.dp))
                                .background(OneUiCardSurface)
                                .border(1.dp, OneUiCardSubtleRim, RoundedCornerShape(18.dp))
                                .oneUiBounceClick(pressedScale = 0.94f) {
                                    onDismiss()
                                    onReboot(action.target)
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = action.icon,
                                contentDescription = label,
                                tint = OneUiEmerald,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = label,
                                fontFamily = IosRoundedFontFamily,
                                fontSize = metrics.bodySp.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = OneUiTextPrimary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(fabSize)
                    .shadow(
                        elevation = 12.dp,
                        shape = fabShape,
                        ambientColor = OneUiEmerald.copy(alpha = 0.35f),
                        spotColor = OneUiEmerald.copy(alpha = 0.35f)
                    )
                    .clip(fabShape)
                    .background(fabBg)
                    .then(
                        if (expanded) {
                            Modifier.border(1.dp, OneUiCardSubtleRim, fabShape)
                        } else {
                            Modifier
                        }
                    )
                    .oneUiBounceClick(pressedScale = 0.90f, onClick = onToggle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Default.Close else Icons.Default.PowerSettingsNew,
                    contentDescription = stringResource(R.string.ui_reboot_controls),
                    tint = fabFg,
                    modifier = Modifier
                        .size(22.dp)
                        .graphicsLayer { rotationZ = iconRotation }
                )

                if (!expanded) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 9.dp, end = 9.dp)
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(OneUiAmoledBlack)
                            .padding(1.5.dp)
                            .clip(CircleShape)
                            .background(statusDotColor)
                    )
                }
            }
        }
    }
}
