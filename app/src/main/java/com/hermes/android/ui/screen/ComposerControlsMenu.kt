package com.hermes.android.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hermes.android.R
import com.hermes.android.ui.design.HxIcons
import com.hermes.android.ui.icons.filled.DataUsage
import com.hermes.android.ui.icons.filled.Psychology
import com.hermes.android.ui.icons.filled.Security

internal data class ComposerControlsState(
    val approvalMode: String,
    val reasoningLevel: String,
    val contextPercent: Int?,
    val hasActiveSession: Boolean,
    val onApprovalModeChange: (String) -> Unit,
    val onReasoningLevelChange: (String) -> Unit,
    val onOpenContext: () -> Unit,
    val onOpenChanges: () -> Unit,
    /** Non-null on Built-in Linux only, where the local browser/desktop exists. */
    val onOpenDesktop: (() -> Unit)? = null,
    val onOpenSettings: () -> Unit,
)

private enum class ControlsPage { Main, Approvals, Effort }

private val TurboGreen = Color(0xFF2ECC71)
private val SmartAmber = Color(0xFFF59E0B)

@Composable
private fun approvalLabel(mode: String): String = when (mode.lowercase()) {
    "off" -> stringResource(R.string.off)
    "smart" -> stringResource(R.string.smart)
    else -> stringResource(R.string.manual)
}

@Composable
private fun approvalIndicatorColor(mode: String): Color? = when (mode.lowercase()) {
    "off" -> TurboGreen
    "smart" -> SmartAmber
    else -> null
}

@Composable
internal fun ComposerControlsButton(controls: ComposerControlsState) {
    var open by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf(ControlsPage.Main) }
    val indicator = approvalIndicatorColor(controls.approvalMode)

    fun close() {
        open = false
        page = ControlsPage.Main
    }

    Box {
        IconButton(
            onClick = {
                page = ControlsPage.Main
                open = true
            },
            modifier = Modifier.size(40.dp),
        ) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                Icon(
                    HxIcons.Sliders,
                    contentDescription = stringResource(R.string.more),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                if (indicator != null) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 2.dp, y = (-2).dp)
                            .size(8.dp)
                            .background(indicator, CircleShape)
                            .border(1.5.dp, MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                    )
                }
            }
        }

        DropdownMenu(
            expanded = open,
            onDismissRequest = ::close,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.widthIn(min = 248.dp, max = 292.dp),
        ) {
            when (page) {
                ControlsPage.Main -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Hermes",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                    ControlMenuRow(
                        icon = Icons.Default.Security,
                        title = stringResource(R.string.command_approval_2),
                        value = approvalLabel(controls.approvalMode),
                        valueColor = indicator ?: MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = { page = ControlsPage.Approvals },
                    )
                    ControlMenuRow(
                        icon = Icons.Default.Psychology,
                        title = stringResource(R.string.effort),
                        value = reasoningLevelLabel(controls.reasoningLevel),
                        valueColor = MaterialTheme.colorScheme.primary,
                        onClick = { page = ControlsPage.Effort },
                    )
                    val pct = controls.contextPercent
                    val pctColor = when {
                        pct == null -> MaterialTheme.colorScheme.onSurfaceVariant
                        pct >= 90 -> MaterialTheme.colorScheme.error
                        pct >= 70 -> SmartAmber
                        else -> TurboGreen
                    }
                    ControlMenuRow(
                        icon = Icons.Default.DataUsage,
                        title = stringResource(R.string.context),
                        value = pct?.let { "$it%" },
                        valueColor = pctColor,
                        enabled = controls.hasActiveSession,
                        onClick = {
                            close()
                            controls.onOpenContext()
                        },
                    )
                    ControlMenuRow(
                        icon = HxIcons.Undo,
                        title = stringResource(R.string.changes),
                        enabled = controls.hasActiveSession,
                        onClick = {
                            close()
                            controls.onOpenChanges()
                        },
                    )
                    controls.onOpenDesktop?.let { openDesktop ->
                        ControlMenuRow(
                            icon = HxIcons.Globe,
                            title = stringResource(R.string.browser_desktop),
                            onClick = {
                                close()
                                openDesktop()
                            },
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                    ControlMenuRow(
                        icon = HxIcons.Settings,
                        title = stringResource(R.string.drawer_settings),
                        onClick = {
                            close()
                            controls.onOpenSettings()
                        },
                    )
                }

                ControlsPage.Approvals -> {
                    ControlSubpageHeader(stringResource(R.string.command_approval_2)) {
                        page = ControlsPage.Main
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                    val modes = listOf("manual", "smart", "off")
                    modes.forEach { mode ->
                        ControlOptionRow(
                            label = approvalLabel(mode),
                            selected = controls.approvalMode.equals(mode, ignoreCase = true),
                            onClick = {
                                controls.onApprovalModeChange(mode)
                                close()
                            },
                        )
                    }
                }

                ControlsPage.Effort -> {
                    ControlSubpageHeader(stringResource(R.string.effort)) {
                        page = ControlsPage.Main
                    }
                    HorizontalDivider(thickness = 0.5.dp)
                    reasoningLevels.forEach { level ->
                        ControlOptionRow(
                            label = reasoningLevelLabel(level),
                            selected = controls.reasoningLevel.equals(level, ignoreCase = true),
                            onClick = {
                                controls.onReasoningLevelChange(level)
                                close()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlSubpageHeader(title: String, onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ControlMenuRow(
    icon: ImageVector,
    title: String,
    value: String? = null,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
            modifier = Modifier.size(19.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = valueColor.copy(alpha = contentAlpha),
                maxLines = 1,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f * contentAlpha),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun ControlOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                HxIcons.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
