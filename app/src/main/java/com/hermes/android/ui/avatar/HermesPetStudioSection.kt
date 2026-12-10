package com.hermes.android.ui.avatar

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.hermes.android.R
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.PetDraft
import com.hermes.android.domain.avatar.PetGalleryEntry
import com.hermes.android.domain.avatar.PetGallerySnapshot
import com.hermes.android.domain.avatar.PetGenStatus
import com.hermes.android.domain.avatar.PetSpriteSheet
import com.hermes.android.ui.icons.filled.AutoAwesome
import com.hermes.android.ui.icons.filled.PhotoCamera
import com.hermes.android.ui.viewmodel.AvatarViewModel

/**
 * Tab 1 helper: Auto-create animated companion from a reference photo and/or description.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HermesAutoGeneratorSection(
    genStatus: PetGenStatus?,
    gen: AvatarViewModel.PetGenerationUiState,
    previewMood: AgentMood,
    busy: Boolean,
    onPromptChange: (String) -> Unit,
    onPetNameChange: (String) -> Unit,
    onReferencePicked: (Uri?) -> Unit,
    onProviderSelect: (String) -> Unit,
    onGenerateDrafts: () -> Unit,
    onSelectDraft: (Int) -> Unit,
    onHatch: () -> Unit,
    onAdoptHatched: () -> Unit,
    onDiscardHatched: () -> Unit,
    onCancelGen: () -> Unit,
) {
    val refPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) onReferencePicked(uri)
    }

    Column(Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.avatar_hermes_gen_title),
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.avatar_hermes_gen_body),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        val canGenerate = genStatus?.available == true
        if (genStatus != null && !canGenerate) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.avatar_hermes_gen_unavailable),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
            return
        }

        val isGenerating = gen.phase == AvatarViewModel.GenPhase.GENERATING
        val isHatching = gen.phase == AvatarViewModel.GenPhase.HATCHING

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (gen.referenceUri != null) {
                Box(Modifier.size(56.dp)) {
                    AsyncImage(
                        model = gen.referenceUri,
                        contentDescription = stringResource(R.string.avatar_hermes_ref_photo),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(12.dp)),
                    )
                    Surface(
                        onClick = { onReferencePicked(null) },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(22.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.clear),
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = {
                    refPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                enabled = !isGenerating && !isHatching,
                modifier = Modifier.weight(1f).height(44.dp),
                shape = CircleShape,
            ) {
                Icon(
                    imageVector = Icons.Default.PhotoCamera,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        if (gen.referenceUri != null) R.string.avatar_hermes_ref_change
                        else R.string.avatar_hermes_ref_photo
                    ),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = gen.prompt,
            onValueChange = onPromptChange,
            enabled = !isGenerating && !isHatching,
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 3,
            placeholder = { Text(stringResource(R.string.avatar_hermes_prompt_hint)) },
            shape = RoundedCornerShape(14.dp),
        )

        val providers = genStatus?.providers.orEmpty()
        if (providers.size > 1) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                providers.forEach { p ->
                    val active = gen.selectedProvider == p.name ||
                        (gen.selectedProvider.isBlank() && p.isDefault)
                    FilterChip(
                        selected = active,
                        onClick = { onProviderSelect(p.name) },
                        label = { Text(p.label, maxLines = 1) },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onGenerateDrafts,
                enabled = !isGenerating && !isHatching &&
                    (gen.prompt.isNotBlank() || gen.referenceUri != null),
                modifier = Modifier.weight(1f).height(46.dp),
                shape = CircleShape,
            ) {
                if (isGenerating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.avatar_hermes_generating), fontSize = 14.sp)
                } else {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.avatar_hermes_generate_btn), fontSize = 14.sp)
                }
            }
            if (isGenerating || isHatching) {
                OutlinedButton(
                    onClick = onCancelGen,
                    modifier = Modifier.height(46.dp),
                    shape = CircleShape,
                ) {
                    Text(stringResource(R.string.cancel), fontSize = 14.sp)
                }
            }
        }

        if (gen.error != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = gen.error,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (isGenerating || gen.phase == AvatarViewModel.GenPhase.CHOOSING || isHatching) {
            Spacer(Modifier.height(14.dp))
            for (row in 0 until 2) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (col in 0 until 2) {
                        val idx = row * 2 + col
                        DraftTile(
                            draft = gen.drafts.getOrNull(idx),
                            loading = isGenerating,
                            selected = gen.selectedDraftIndex == idx,
                            enabled = !isGenerating && !isHatching,
                            onClick = { onSelectDraft(idx) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (row == 0) Spacer(Modifier.height(10.dp))
            }
        }

        if (gen.phase == AvatarViewModel.GenPhase.CHOOSING && gen.selectedDraftIndex != null) {
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = gen.petName,
                onValueChange = onPetNameChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.avatar_hermes_name_label)) },
                shape = RoundedCornerShape(14.dp),
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onHatch,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = CircleShape,
            ) {
                Text(
                    text = stringResource(R.string.avatar_hermes_hatch_btn),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (isHatching) {
            Spacer(Modifier.height(12.dp))
            val progressText = if (gen.hatchTotal > 0) {
                stringResource(
                    R.string.avatar_hermes_hatch_progress,
                    gen.hatchState.orEmpty(),
                    gen.hatchDone,
                    gen.hatchTotal,
                )
            } else {
                stringResource(R.string.avatar_hermes_hatching)
            }
            Text(
                text = progressText,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            if (gen.hatchTotal > 0) {
                LinearProgressIndicator(
                    progress = { (gen.hatchDone.toFloat() / gen.hatchTotal.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        val hatched = gen.hatched
        if (gen.phase == AvatarViewModel.GenPhase.PREVIEW && hatched != null) {
            Spacer(Modifier.height(16.dp))
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (hatched.sheet != null) {
                        Box(
                            modifier = Modifier
                                .size(120.dp)
                                .clip(CircleShape)
                                .background(avatarDiscColor()),
                            contentAlignment = Alignment.Center,
                        ) {
                            PetSpriteCanvas(
                                sheet = hatched.sheet,
                                mood = previewMood,
                                modifier = Modifier.size(120.dp),
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Text(
                        text = hatched.displayName,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onAdoptHatched,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            shape = CircleShape,
                        ) {
                            Text(stringResource(R.string.avatar_hermes_adopt_btn))
                        }
                        TextButton(
                            onClick = onDiscardHatched,
                            enabled = !busy,
                        ) {
                            Text(stringResource(R.string.avatar_hermes_discard_btn))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tab 2: Dedicated Hermes Pet gallery (`pet.gallery` + `pet.thumb` + `pet.select` / `pet.disable`).
 */
@Composable
internal fun HermesPetGallerySection(
    activePet: PetSpriteSheet?,
    gallery: PetGallerySnapshot?,
    galleryLoading: Boolean,
    thumbs: Map<String, ByteArray>,
    busy: Boolean,
    onRefreshGallery: () -> Unit,
    onLoadThumb: (PetGalleryEntry) -> Unit,
    onSelectPet: (String) -> Unit,
    onDisablePet: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.avatar_hermes_gallery_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.avatar_hermes_gallery_body),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (galleryLoading) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                IconButton(onClick = onRefreshGallery) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.avatar_hermes_gallery_refresh),
                    )
                }
            }
        }

        if (activePet != null) {
            Spacer(Modifier.height(10.dp))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = activePet.displayName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = onDisablePet, enabled = !busy) {
                        Text(stringResource(R.string.avatar_hermes_pet_turn_off))
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        val petsList = gallery?.pets.orEmpty()
        if (petsList.isEmpty()) {
            Text(
                text = stringResource(
                    if (galleryLoading) R.string.avatar_hermes_gallery_loading
                    else R.string.avatar_hermes_gallery_empty
                ),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return
        }

        // Clean 3-column grid so the user sees all Hermes pets cleanly without endless horizontal scroll.
        val rows = petsList.chunked(3)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rows.forEach { rowEntries ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowEntries.forEach { entry ->
                        LaunchedEffect(entry.slug) { onLoadThumb(entry) }
                        val thumbBytes = thumbs[entry.slug]
                        val thumbBitmap = remember(thumbBytes) {
                            thumbBytes?.let { b ->
                                runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
                            }
                        }
                        val selected = activePet?.slug == entry.slug
                        Surface(
                            onClick = { onSelectPet(entry.slug) },
                            enabled = !busy,
                            shape = RoundedCornerShape(16.dp),
                            border = if (selected) BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary) else null,
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(
                                modifier = Modifier.padding(bottom = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1f)
                                        .background(avatarDiscColor()),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (thumbBitmap != null) {
                                        Image(
                                            bitmap = thumbBitmap,
                                            contentDescription = entry.displayName,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize().padding(6.dp),
                                        )
                                    } else {
                                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                    }
                                    if (selected) {
                                        Surface(
                                            shape = CircleShape,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(6.dp)
                                                .size(20.dp),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onPrimary,
                                                    modifier = Modifier.size(13.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                                Text(
                                    text = entry.displayName,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                    repeat(3 - rowEntries.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftTile(
    draft: PetDraft?,
    loading: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    val bitmap = remember(draft) {
        draft?.let { d ->
            runCatching { BitmapFactory.decodeByteArray(d.imageBytes, 0, d.imageBytes.size)?.asImageBitmap() }.getOrNull()
        }
    }
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .then(if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
            .then(if (enabled && bitmap != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (selected) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(24.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        } else if (loading) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        }
    }
}
