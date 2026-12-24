package com.hermes.android.ui.design

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hermes.android.R

/*
 * The one look of every bottom sheet: raised rounded cards over the sheet, a centred
 * title, and rows of a fixed height. Colours are palette roles only (sheet
 * surfaceContainer, cards surfaceBright, hairlines outlineVariant), so each theme
 * paints it in its own day and night.
 */

/** Corner radius of a card, and the left inset of its hairline. */
object HxSheet {
    val cardRadius = 20.dp
    val rowInset = 20.dp
}

val HxSheetShape: Shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

/** The sheet's own surface; pass it as the sheet's containerColor. */
@Composable
fun hxSheetColor(): Color = MaterialTheme.colorScheme.surfaceContainer

@Composable
private fun cardColor(): Color = MaterialTheme.colorScheme.surfaceBright

@Composable
private fun lineColor(): Color = MaterialTheme.colorScheme.outlineVariant

/** Where a row sits in its card: it decides the rounded corners and the hairline above it. */
enum class HxCellPos { Single, First, Middle, Last }

fun hxCellPos(index: Int, count: Int): HxCellPos = when {
    count <= 1 -> HxCellPos.Single
    index == 0 -> HxCellPos.First
    index == count - 1 -> HxCellPos.Last
    else -> HxCellPos.Middle
}

/**
 * One row's slice of its card: its share of the rounded shape and, between rows,
 * a hairline inset from the start edge.
 */
@Composable
fun Modifier.hxGroupedCell(pos: HxCellPos): Modifier {
    val r = HxSheet.cardRadius
    val shape = when (pos) {
        HxCellPos.Single -> RoundedCornerShape(r)
        HxCellPos.First -> RoundedCornerShape(topStart = r, topEnd = r)
        HxCellPos.Middle -> RoundedCornerShape(0.dp)
        HxCellPos.Last -> RoundedCornerShape(bottomStart = r, bottomEnd = r)
    }
    val line = lineColor()
    val divider = pos == HxCellPos.Middle || pos == HxCellPos.Last
    return this
        .fillMaxWidth()
        .clip(shape)
        .background(cardColor())
        .then(
            if (divider) {
                Modifier.drawBehind {
                    val inset = HxSheet.rowInset.toPx()
                    val rtl = layoutDirection == LayoutDirection.Rtl
                    drawLine(
                        color = line,
                        start = Offset(if (rtl) 0f else inset, 0f),
                        end = Offset(if (rtl) size.width - inset else size.width, 0f),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            } else {
                Modifier
            },
        )
}

/**
 * One row of a card, 52 dp tall at least. [leading] sits before the title, [trailing]
 * after it. Without [onClick] and [onLongClick] the row only shows its content.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HxSheetCell(
    pos: HxCellPos,
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    subtitle: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    val interaction = when {
        onLongClick != null -> Modifier.combinedClickable(enabled = enabled, onClick = onClick ?: {}, onLongClick = onLongClick)
        onClick != null -> Modifier.clickable(enabled = enabled, onClick = onClick)
        else -> Modifier
    }
    Row(
        modifier = modifier
            .hxGroupedCell(pos)
            .then(interaction)
            .heightIn(min = 52.dp)
            .padding(start = if (leading != null) HxSpace.md else HxSheet.rowInset, end = HxSpace.md, top = HxSpace.md, bottom = HxSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(HxSpace.md))
        }
        Column(modifier = Modifier.weight(1f)) {
            title()
            subtitle?.invoke()
        }
        trailing()
    }
}

/** A row with plain text, the common case: a title, an optional line under it, a tick when chosen. */
@Composable
fun HxSheetRow(
    title: String,
    pos: HxCellPos,
    subtitle: String? = null,
    emphasized: Boolean = false,
    subtitleWarning: Boolean = false,
    selected: Boolean = false,
    showTick: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
) {
    HxSheetCell(
        pos = pos,
        onClick = onClick,
        enabled = enabled,
        leading = leading,
        title = { HxSheetTitle(title, emphasized = emphasized) },
        subtitle = subtitle?.let { { HxSheetSubtitle(it, warning = subtitleWarning, lines = 2) } },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showTick) HxSheetTick(selected)
                trailing()
            }
        },
    )
}

/** The row's main line: 17 sp, one line, cut with an ellipsis. */
@Composable
fun HxSheetTitle(text: String, emphasized: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp),
        fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** A smaller line under the title, or in red for a warning. */
@Composable
fun HxSheetSubtitle(text: String, warning: Boolean = false, lines: Int = 1) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 2.dp),
    )
}

/** The tick at the end of a chosen row; it keeps its place on the others. */
@Composable
fun HxSheetTick(selected: Boolean) {
    Icon(
        Icons.Default.Check,
        contentDescription = null,
        tint = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        modifier = Modifier.padding(start = HxSpace.sm, end = HxSpace.sm).size(22.dp),
    )
}

/**
 * The sheet's title, centred over the whole width so it stays put between pages.
 * [onBack] adds a round raised button on the start side.
 */
@Composable
fun HxSheetHeader(title: String, onBack: (() -> Unit)?) {
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(bottom = HxSpace.sm),
        contentAlignment = Alignment.Center,
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(44.dp)
                    .hxSoftShadow(radius = 6.dp, shape = CircleShape)
                    .clip(CircleShape)
                    .background(cardColor())
                    .clickable(onClickLabel = stringResource(R.string.back), onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp),
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 56.dp),
        )
    }
}

/** The name of a group of rows, over its card. */
@Composable
fun HxSheetSection(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = HxSheet.rowInset, top = HxSpace.lg, bottom = HxSpace.sm),
    )
}

/** A footnote under a card. */
@Composable
fun HxSheetHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = HxSheet.rowInset, end = HxSheet.rowInset, top = HxSpace.sm, bottom = HxSpace.xs),
    )
}
