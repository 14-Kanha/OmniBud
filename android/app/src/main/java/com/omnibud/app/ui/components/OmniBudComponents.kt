package com.omnibud.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.omnibud.app.ui.theme.OmniColors
import com.omnibud.app.ui.theme.OmniMonoFamily
import kotlin.math.PI
import kotlin.math.sin

/**
 * OmniBud's signature 5-pill circular equalizer mark.
 * - Idle state (Laptop Speakers): static proportions in muted OmniSlate (#586F7C).
 * - Active state (TWS Streaming): subtle real-time pulse driven by audioLevel (0f..1f)
 *   rendered in the brand's exact two-tone palette (#04724D, #B8DBD9, #586F7C, #F4F4F9).
 */
@Composable
fun OmniBudPillVisualizer(
    isActive: Boolean,
    audioLevel: Float,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp
) {
    val infiniteTransition = rememberInfiniteTransition(label = "omnibud_pills")
    val phase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pill_phase"
    )

    Canvas(modifier = modifier.size(size)) {
        val side = minOf(this.size.width, this.size.height)
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val circleRadius = side * 0.46f

        val circlePath = Path().apply {
            addOval(Rect(cx - circleRadius, cy - circleRadius, cx + circleRadius, cy + circleRadius))
        }

        // Five vertical pill columns matching the OmniBud mark geometry
        val barWidth = side * 0.115f
        val barPitch = side * 0.185f
        val xOffsets = floatArrayOf(-2f, -1f, 0f, 1f, 2f)
        val baseHeights = floatArrayOf(0.50f, 0.80f, 0.92f, 0.80f, 0.50f)
        val splitRatios = floatArrayOf(0.68f, 0.38f, 0.55f, 0.56f, 0.38f)

        val topColorsActive = arrayOf(
            OmniColors.OmniEmerald,
            OmniColors.OmniMint,
            OmniColors.OmniEmerald,
            OmniColors.OmniSlate,
            OmniColors.OmniMint
        )
        val bottomColorsActive = arrayOf(
            OmniColors.OmniMint,
            OmniColors.OmniSlate,
            OmniColors.OmniMint,
            OmniColors.OmniWhite,
            OmniColors.OmniEmerald
        )

        val clampedLevel = audioLevel.coerceIn(0f, 1f)
        clipPath(circlePath) {
            for (i in 0 until 5) {
                val barX = cx + xOffsets[i] * barPitch - barWidth / 2f
                val pulse = if (isActive) {
                    val wave = (sin(phase + i * 1.15f) * 0.5f + 0.5f)
                    val energy = 0.25f + clampedLevel * 0.75f
                    (baseHeights[i] * (0.76f + 0.24f * wave * energy)).coerceIn(0.28f, 0.96f)
                } else {
                    baseHeights[i]
                }

                val barH = side * pulse
                val barTop = cy - barH / 2f
                val corner = CornerRadius(barWidth / 2f, barWidth / 2f)

                val pillPath = Path().apply {
                    addRoundRect(RoundRect(barX, barTop, barX + barWidth, barTop + barH, corner))
                }

                clipPath(pillPath) {
                    if (!isActive) {
                        drawRoundRect(
                            color = OmniColors.OmniSlate,
                            topLeft = Offset(barX, barTop),
                            size = Size(barWidth, barH),
                            cornerRadius = corner
                        )
                    } else {
                        val splitShift = if (isActive) (sin(phase + i * 0.9f) * 0.04f * (0.4f + clampedLevel)) else 0f
                        val splitY = barTop + barH * (splitRatios[i] + splitShift).coerceIn(0.22f, 0.78f)

                        // Bottom segment fills full pill first
                        drawRoundRect(
                            color = bottomColorsActive[i],
                            topLeft = Offset(barX, barTop),
                            size = Size(barWidth, barH),
                            cornerRadius = corner
                        )
                        // Top segment overlays with curved rounded cap at the split junction
                        val capHeight = (splitY - barTop).coerceAtLeast(barWidth)
                        drawRoundRect(
                            color = topColorsActive[i],
                            topLeft = Offset(barX, barTop - barWidth * 0.2f),
                            size = Size(barWidth, capHeight + barWidth * 0.2f),
                            cornerRadius = corner
                        )
                    }
                }
            }
        }
    }
}

/**
 * Modular Braun / Teenage Engineering rectangular hardware card:
 * #0D1113 surface, 12dp radius, 1dp border (#586F7C @ 50% idle, #04724D @ 100% active).
 */
@Composable
fun HardwareCard(
    modifier: Modifier = Modifier,
    isActive: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val borderColor by animateColorAsState(
        targetValue = if (isActive) OmniColors.OmniEmerald else OmniColors.OmniSlate.copy(alpha = 0.5f),
        animationSpec = tween(220),
        label = "card_border"
    )
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.SurfaceDark,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content
        )
    }
}

/**
 * Uppercase JetBrains/monospace hardware telemetry pill badge.
 */
@Composable
fun TelemetryBadge(
    text: String,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val bg = if (isActive) OmniColors.OmniEmerald else OmniColors.SurfaceElevated
    val fg = if (isActive) OmniColors.OmniWhite else OmniColors.OmniMuted
    val border = if (isActive) OmniColors.OmniEmerald else OmniColors.OmniSlate.copy(alpha = 0.6f)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            fontFamily = OmniMonoFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.06.em,
            color = fg,
            maxLines = 1
        )
    }
}

/**
 * Flat tactile slider: 4dp track (#161D20 bg, #04724D active fill),
 * vertical pill thumb (10dp x 20dp, #B8DBD9 fill, 2dp #000000 border).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OmniSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val interactionSource = remember { MutableInteractionSource() }
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp),
        thumb = {
            Box(
                modifier = Modifier
                    .width(10.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (enabled) OmniColors.OmniMint else OmniColors.OmniSlate)
                    .border(2.dp, OmniColors.BgBlack, RoundedCornerShape(999.dp))
            )
        },
        track = { sliderState ->
            val fraction = if (valueRange.endInclusive > valueRange.start) {
                ((sliderState.value - valueRange.start) / (valueRange.endInclusive - valueRange.start)).coerceIn(0f, 1f)
            } else 0f
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(OmniColors.SurfaceElevated)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (enabled) OmniColors.OmniEmerald else OmniColors.OmniSlate)
                )
            }
        },
        colors = SliderDefaults.colors(
            activeTrackColor = OmniColors.OmniEmerald,
            inactiveTrackColor = OmniColors.SurfaceElevated,
            thumbColor = OmniColors.OmniMint
        )
    )
}

@Composable
fun OmniSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        colors = SwitchDefaults.colors(
            checkedThumbColor = OmniColors.OmniMint,
            checkedTrackColor = OmniColors.OmniEmerald,
            checkedBorderColor = OmniColors.OmniEmerald,
            uncheckedThumbColor = OmniColors.OmniMuted,
            uncheckedTrackColor = OmniColors.SurfaceElevated,
            uncheckedBorderColor = OmniColors.OmniSlate
        )
    )
}

enum class BtRuleChipState { INCLUDE, EXCLUDE, IGNORE }

/**
 * 3-way segmented pill selector for Bluetooth device rules:
 * Include (#04724D fill, #F4F4F9 text) | Exclude (#161D20 fill, #586F7C border) | Ignore.
 */
@Composable
fun BluetoothRuleSegmentedControl(
    selected: BtRuleChipState,
    onSelect: (BtRuleChipState) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(OmniColors.BgBlack)
            .border(1.dp, OmniColors.OmniSlate.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        RuleChip("INC", selected == BtRuleChipState.INCLUDE, isInclude = true) { onSelect(BtRuleChipState.INCLUDE) }
        RuleChip("EXC", selected == BtRuleChipState.EXCLUDE, isInclude = false) { onSelect(BtRuleChipState.EXCLUDE) }
        RuleChip("IGN", selected == BtRuleChipState.IGNORE, isInclude = false) { onSelect(BtRuleChipState.IGNORE) }
    }
}

@Composable
private fun RuleChip(
    label: String,
    active: Boolean,
    isInclude: Boolean,
    onClick: () -> Unit
) {
    val bg = when {
        active && isInclude -> OmniColors.OmniEmerald
        active -> OmniColors.SurfaceElevated
        else -> Color.Transparent
    }
    val fg = when {
        active && isInclude -> OmniColors.OmniWhite
        active -> OmniColors.OmniMint
        else -> OmniColors.OmniMuted
    }
    val border = when {
        active && !isInclude -> OmniColors.OmniSlate
        else -> Color.Transparent
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = OmniMonoFamily,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.06.em,
            color = fg
        )
    }
}
