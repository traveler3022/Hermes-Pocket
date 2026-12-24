package com.hermes.android.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hermes.android.R
import com.hermes.android.ui.design.HxCellPos
import com.hermes.android.ui.design.HxSheetCell
import com.hermes.android.ui.design.HxSheetHeader
import com.hermes.android.ui.design.HxSheetHint
import com.hermes.android.ui.design.HxSheetSection
import com.hermes.android.ui.design.HxSheetSubtitle
import com.hermes.android.ui.design.HxSheetTick
import com.hermes.android.ui.design.HxSheetTitle
import com.hermes.android.ui.design.hxCellPos
import com.hermes.android.ui.design.hxSheetColor
import com.hermes.android.ui.icons.filled.StarBorder
import com.hermes.android.ui.viewmodel.ModelOption
// Rows shared by the pages of ModelPickerSheet.

internal fun providerLabel(model: ModelOption): String = model.providerName.ifBlank { model.provider }

internal fun cellPos(index: Int, count: Int): HxCellPos = hxCellPos(index, count)

@Composable
internal fun sheetColor(): Color = hxSheetColor()

@Composable
internal fun SelectedMark(selected: Boolean) = HxSheetTick(selected)

@Composable
internal fun SheetHeader(title: String, onBack: (() -> Unit)?) = HxSheetHeader(title, onBack)

@Composable
internal fun SheetSection(title: String) = HxSheetSection(title)

@Composable
internal fun SheetHint(text: String) = HxSheetHint(text)

@Composable
private fun lineColor(): Color = MaterialTheme.colorScheme.outlineVariant

/** A plain choice row (Automatic, an effort level): title, optional line, tick when chosen. */
@Composable
internal fun ChoiceRow(
    title: String,
    selected: Boolean,
    pos: HxCellPos,
    subtitle: String? = null,
    badge: String? = null,
    onClick: () -> Unit,
) {
    HxSheetCell(
        pos = pos,
        onClick = onClick,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HxSheetTitle(title)
                if (badge != null) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clip(RoundedCornerShape(50))
                            .background(lineColor())
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        },
        subtitle = subtitle?.let { { HxSheetSubtitle(it, lines = 2) } },
        trailing = { HxSheetTick(selected) },
    )
}

@Composable
internal fun NavRow(
    title: String,
    value: String?,
    highlighted: Boolean = false,
    subtitle: String? = null,
    subtitleWarning: Boolean = false,
    pos: HxCellPos = HxCellPos.Single,
    onClick: () -> Unit,
) {
    HxSheetCell(
        pos = pos,
        onClick = onClick,
        title = { HxSheetTitle(title, emphasized = highlighted) },
        subtitle = subtitle?.let { { HxSheetSubtitle(it, warning = subtitleWarning, lines = 2) } },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (highlighted) {
                    Box(
                        Modifier
                            .padding(end = 8.dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
                if (value != null) {
                    Text(
                        value,
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
        },
    )
}

@Composable
internal fun ModelRow(
    model: ModelOption,
    subtitle: String?,
    selected: Boolean,
    starred: Boolean,
    starEnabled: Boolean,
    pos: HxCellPos = HxCellPos.Single,
    onClick: () -> Unit,
    onToggleStar: () -> Unit,
) {
    HxSheetCell(
        pos = pos,
        onClick = onClick,
        title = { HxSheetTitle(model.modelId) },
        subtitle = subtitle?.let { { HxSheetSubtitle(it) } },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HxSheetTick(selected)
                IconButton(onClick = onToggleStar, enabled = starEnabled, modifier = Modifier.size(40.dp)) {
                    Icon(
                        if (starred) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = if (starred) stringResource(R.string.unstar) else stringResource(R.string.star),
                        tint = when {
                            starred -> Color(0xFFF5B400)
                            starEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        },
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
    )
}

/**
 * One line for a provider's login limits: "Session 42% · Weekly 18%", plus when the fullest
 * window resets; "Limited until …" when the whole login is out. Null when Hermes sent none.
 */
@Composable
internal fun usageLine(option: ModelOption): String? {
    option.limitedUntil?.let { until ->
        return stringResource(R.string.usage_limited_until, usageTime(until) ?: until)
    }
    if (option.usage.isEmpty()) return null
    val gauges = option.usage.joinToString(" · ") { "${it.label} ${it.usedPercent}%" }
    val fullest = option.usage.maxBy { it.usedPercent }
    val reset = fullest.resetsAt?.let(::usageTime) ?: return gauges
    return gauges + " · " + stringResource(R.string.usage_resets_at, reset)
}

/** An ISO instant as the phone's local time; with the date when it isn't today. */
private fun usageTime(iso: String): String? = try {
    val at = java.time.OffsetDateTime.parse(iso).atZoneSameInstant(java.time.ZoneId.systemDefault())
    val today = java.time.LocalDate.now()
    val pattern = if (at.toLocalDate() == today) "HH:mm" else "d MMM HH:mm"
    at.format(java.time.format.DateTimeFormatter.ofPattern(pattern))
} catch (e: java.time.format.DateTimeParseException) {
    null
}
