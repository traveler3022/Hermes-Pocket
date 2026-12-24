package com.hermes.android.ui.avatar

import android.content.Context
import com.hermes.android.ui.design.HxSheetShape
import com.hermes.android.ui.design.hxSheetColor
import android.graphics.BitmapFactory
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermes.android.R
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.OwnClipProbe
import com.hermes.android.domain.avatar.OwnClipRefusal
import com.hermes.android.domain.avatar.OwnClipRules
import com.hermes.android.ui.viewmodel.AvatarViewModel

class OwnClipChooserState internal constructor() {
    internal var request by mutableIntStateOf(0)
    internal var mood by mutableStateOf<AgentMood?>(null)

    fun choose(mood: AgentMood? = null) {
        this.mood = mood
        request += 1
    }
}

@Composable
fun rememberOwnClipChooser(): OwnClipChooserState = remember { OwnClipChooserState() }

internal fun clipRefusalText(
    context: Context,
    refusal: OwnClipRefusal,
    probe: OwnClipProbe,
): String = when (refusal) {
    OwnClipRefusal.FORMAT -> context.getString(R.string.avatar_own_clip_refused_format)
    OwnClipRefusal.TOO_LONG -> context.getString(
        R.string.avatar_own_clip_refused_long,
        ((probe.durationMs ?: 0L) / 1000L).toInt(),
    )
    OwnClipRefusal.TOO_LARGE -> context.getString(
        R.string.avatar_own_clip_refused_large,
        probe.bytes?.let { Formatter.formatShortFileSize(context, it) }
            ?: ("> " + Formatter.formatShortFileSize(context, OwnClipRules.MAX_BYTES)),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OwnClipChooserHost(
    state: OwnClipChooserState,
    viewModel: AvatarViewModel,
) {
    val context = LocalContext.current
    val busy by viewModel.clipBusy.collectAsStateWithLifecycle()
    val pendingSelection by viewModel.pendingClip.collectAsStateWithLifecycle()
    var refusalMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is AvatarViewModel.Event.ClipRefused ->
                    refusalMessage = clipRefusalText(context, event.refusal, event.probe)
                AvatarViewModel.Event.ClipUnreadable ->
                    refusalMessage = context.getString(R.string.avatar_own_clip_unreadable)
                else -> Unit
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.importOwnClip(uri, state.mood)
    }
    LaunchedEffect(state.request) {
        if (state.request > 0) {
            runCatching {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }.onFailure {
                refusalMessage = context.getString(R.string.avatar_own_clip_unreadable)
            }
        }
    }

    if (busy && pendingSelection == null) {
        Dialog(onDismissRequest = {}) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    }

    val selection = pendingSelection
    if (selection != null) {
        val pending = selection.pending
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val posterBitmap = remember(pending.posterPath) {
            pending.posterPath?.let { path ->
                runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
            }
        }
        ModalBottomSheet(
            onDismissRequest = { viewModel.cancelOwnClip() },
            sheetState = sheetState,
            containerColor = hxSheetColor(),
            shape = HxSheetShape,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.avatar_own_clip_preview_title),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.avatar_own_clip_preview_body),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))
                Box(
                    modifier = Modifier
                        .size(148.dp)
                        .clip(CircleShape)
                        .background(avatarDiscColor()),
                    contentAlignment = Alignment.Center,
                ) {
                    if (posterBitmap != null) {
                        Image(
                            bitmap = posterBitmap,
                            contentDescription = stringResource(R.string.avatar_own_clip_preview_title),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(148.dp),
                        )
                    }
                    LoopingClip(
                        key = "pending:${pending.filePath}:${pending.bytes}",
                        modifier = Modifier.size(148.dp),
                    ) { player ->
                        player.setDataSource(pending.filePath)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(
                        R.string.avatar_own_clip_details,
                        ((pending.durationMs + 500L) / 1000L).toInt(),
                        Formatter.formatShortFileSize(context, pending.bytes),
                    ),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = { viewModel.confirmOwnClip() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = CircleShape,
                ) {
                    Text(
                        text = stringResource(R.string.avatar_own_clip_use),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = { viewModel.cancelOwnClip() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.cancel), fontSize = 15.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.avatar_own_clip_local),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    val message = refusalMessage
    if (message != null) {
        AlertDialog(
            onDismissRequest = { refusalMessage = null },
            confirmButton = {
                TextButton(onClick = { refusalMessage = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            title = { Text(stringResource(R.string.avatar_own_clip_title)) },
            text = { Text(message) },
        )
    }
}
