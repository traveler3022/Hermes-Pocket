package com.hermes.android.ui.screen

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermes.android.R
import com.hermes.android.domain.session.CheckpointDiff
import com.hermes.android.ui.design.HxIcons
import com.hermes.android.ui.design.HermesEmptyState
import com.hermes.android.ui.design.HxRadius
import com.hermes.android.ui.design.HxSpace
import com.hermes.android.ui.design.HxSheetShape
import com.hermes.android.ui.design.hxSheetColor
import com.hermes.android.ui.viewmodel.ChangesViewModel

/**
 * "Changes" sheet — checkpoint diff/restore for the current chat session
 * (rollback.list/diff/restore, session.undo). Opened over ChatScreen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChangesSheet(
    sessionId: String,
    snackbarHostState: SnackbarHostState,
    onDismiss: () -> Unit,
    onTranscriptChanged: () -> Unit,
    viewModel: ChangesViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(sessionId) { viewModel.load(sessionId) }
    LaunchedEffect(uiState.transcriptChanges) {
        if (uiState.transcriptChanges > 0) onTranscriptChanged()
    }
    LaunchedEffect(uiState.error) {
        uiState.error?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearError()
        }
    }
    LaunchedEffect(uiState.lastActionMessage) {
        uiState.lastActionMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearActionMessage()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = hxSheetColor(),
        shape = HxSheetShape,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = HxSpace.screen)
                .padding(bottom = HxSpace.xl),
            verticalArrangement = Arrangement.spacedBy(HxSpace.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.changes), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { viewModel.undoLastTurn() }) {
                    Icon(HxIcons.Undo, contentDescription = null, modifier = Modifier.height(18.dp))
                    Spacer(Modifier.height(0.dp))
                    Text(stringResource(R.string.undo_last_turn))
                }
            }

            val diff = uiState.selectedDiff; val hash = uiState.selectedHash
            when {
                diff != null && hash != null -> DiffView(
                    diff = diff,
                    hash = hash,
                    isRestoring = uiState.isRestoring,
                    onBack = { viewModel.closeDiff() },
                    onRestore = { hash -> viewModel.restore(hash) },
                )
                uiState.isLoadingDiff -> LoadingRow()
                uiState.isLoading -> LoadingRow()
                uiState.checkpoints.isEmpty() -> HermesEmptyState(
                    icon = HxIcons.Undo,
                    title = stringResource(R.string.no_checkpoints_yet),
                    caption = stringResource(R.string.checkpoints_appear_here_after_the_agent),
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(HxSpace.sm),
                ) {
                    items(uiState.checkpoints, key = { it.hash }) { cp ->
                        Surface(
                            shape = RoundedCornerShape(HxRadius.md),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { viewModel.viewDiff(cp.hash) },
                        ) {
                            Column(modifier = Modifier.padding(HxSpace.md)) {
                                Text(
                                    cp.message.ifBlank { cp.hash.take(8) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    cp.timestamp,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffView(
    diff: CheckpointDiff,
    hash: String,
    isRestoring: Boolean,
    onBack: () -> Unit,
    onRestore: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(HxSpace.sm)) {
        if (diff.stat.isNotBlank()) {
            Text(
                diff.stat,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            shape = RoundedCornerShape(HxRadius.md),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Capped in height, so it scrolls both ways: past 320dp the lines were cut off
            // with no way to reach them. Code lines are not wrapped.
            Text(
                text = diff.rendered ?: diff.diff.ifBlank { stringResource(R.string.no_changes) },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                softWrap = false,
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .horizontalScroll(rememberScrollState())
                    .padding(HxSpace.md),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(HxSpace.sm)) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
            TextButton(
                onClick = { onRestore(hash) },
                enabled = !isRestoring,
            ) { Text(if (isRestoring) stringResource(R.string.restoring) else stringResource(R.string.restore_this_version)) }
        }
    }
}

@Composable
private fun LoadingRow() {
    Row(modifier = Modifier.fillMaxWidth().padding(HxSpace.lg)) { CircularProgressIndicator() }
}
