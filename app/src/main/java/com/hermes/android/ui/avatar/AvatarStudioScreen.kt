package com.hermes.android.ui.avatar

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermes.android.R
import com.hermes.android.domain.avatar.AgentMood
import com.hermes.android.domain.avatar.AvatarPreset
import com.hermes.android.domain.avatar.AvatarSize
import com.hermes.android.ui.design.HermesScaffold
import com.hermes.android.ui.icons.filled.PhotoCamera
import com.hermes.android.ui.viewmodel.AvatarViewModel
import com.hermes.android.ui.viewmodel.ProfilesViewModel
import kotlinx.coroutines.delay

/**
 * Avatar studio page opened by tapping the header avatar or from Settings -> Appearance.
 * Shows the live 5-mood preview, bundled animated mascot & 5-mood presets, gallery photo
 * picker, user video clip (global or per mood), header disc size, and gallery export.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AvatarStudioScreen(
    onNavigateBack: () -> Unit,
    viewModel: AvatarViewModel = hiltViewModel(),
    profilesViewModel: ProfilesViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val avatarState by viewModel.state.collectAsStateWithLifecycle()
    val activePet by viewModel.activePet.collectAsStateWithLifecycle()
    val petGallery by viewModel.gallery.collectAsStateWithLifecycle()
    val galleryLoading by viewModel.galleryLoading.collectAsStateWithLifecycle()
    val petThumbs by viewModel.thumbs.collectAsStateWithLifecycle()
    val genStatus by viewModel.genStatus.collectAsStateWithLifecycle()
    val genState by viewModel.gen.collectAsStateWithLifecycle()
    val avatarSize by viewModel.avatarSize.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.loadHermesPets()
    }
    val profilesState by profilesViewModel.uiState.collectAsStateWithLifecycle()
    val activeProfile by profilesViewModel.active.collectAsStateWithLifecycle()

    val resolvedProfile = profilesState.profiles.firstOrNull {
        if (activeProfile == null) it.isDefault else it.name == activeProfile
    }
    val profileTitle = resolvedProfile?.title ?: stringResource(R.string.app_name)
    val serverProfileName = resolvedProfile?.name ?: activeProfile
    val serverAvatarBytes = serverProfileName?.let { profilesState.avatars[it] }

    var menuExpanded by remember { mutableStateOf(false) }
    var previewMood by remember { mutableStateOf(AgentMood.IDLE) }

    val clipChooser = rememberOwnClipChooser()
    OwnClipChooserHost(state = clipChooser, viewModel = viewModel)

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.adoptPhoto(uri, serverProfileName)
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is AvatarViewModel.Event.Exported -> {
                    Toast.makeText(
                        context,
                        context.getString(
                            R.string.avatar_export_done,
                            event.result.pictures,
                            event.result.clips,
                        ),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                AvatarViewModel.Event.ExportEmpty -> {
                    Toast.makeText(
                        context,
                        context.getString(R.string.avatar_export_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                AvatarViewModel.Event.PhotoFailed -> {
                    Toast.makeText(
                        context,
                        context.getString(R.string.avatar_photo_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                is AvatarViewModel.Event.Message -> {
                    Toast.makeText(context, event.text, Toast.LENGTH_LONG).show()
                }
                else -> Unit
            }
        }
    }

    // Cycle preview across all 5 moods so the user sees every pose and motion live.
    LaunchedEffect(avatarState.updatedAt) {
        previewMood = AgentMood.IDLE
        val order = listOf(
            AgentMood.IDLE,
            AgentMood.WORKING,
            AgentMood.WAITING,
            AgentMood.HAPPY,
            AgentMood.ERROR,
        )
        var i = 0
        while (true) {
            delay(if (previewMood == AgentMood.IDLE) 2600L else 2000L)
            i = (i + 1) % order.size
            previewMood = order[i]
        }
    }

    HermesScaffold(
        title = stringResource(R.string.avatar_studio_title),
        subtitle = profileTitle,
        onBack = onNavigateBack,
        actions = {
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.more),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.avatar_choose_photo)) },
                        onClick = {
                            menuExpanded = false
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.avatar_own_clip_menu)) },
                        onClick = {
                            menuExpanded = false
                            clipChooser.choose()
                        },
                    )
                    if (avatarState.ownClip != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.avatar_own_clip_default)) },
                            onClick = {
                                menuExpanded = false
                                viewModel.clearOwnClip()
                            },
                        )
                    }
                    if (avatarState.hasExportableFiles) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.avatar_menu_export)) },
                            enabled = !busy,
                            onClick = {
                                menuExpanded = false
                                viewModel.exportToGallery()
                            },
                        )
                    }
                    if (avatarState.hasCustomOrPreset || activePet != null || serverAvatarBytes != null) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.avatar_menu_reset),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                viewModel.resetToDefault(serverProfileName)
                            },
                        )
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            // 1. Live 5-mood preview disc
            item(key = "preview") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp, bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val pop = remember { Animatable(1f) }
                    LaunchedEffect(avatarState.updatedAt) {
                        if (avatarState.updatedAt > 0L) {
                            pop.snapTo(0.82f)
                            pop.animateTo(
                                1f,
                                spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessLow,
                                ),
                            )
                        }
                    }
                    AgentAvatarDisc(
                        state = avatarState,
                        mood = previewMood,
                        discSize = 148.dp,
                        petSprite = activePet,
                        serverAvatarBytes = serverAvatarBytes,
                        modifier = Modifier.scale(pop.value),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = profileTitle,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(previewMood.labelRes()),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 2. Built-in animated mascot + 4 bundled five-mood presets
            item(key = "presets") {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(
                        text = stringResource(R.string.avatar_presets_title),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.avatar_presets_body),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    val isDefaultSelected = activePet == null && !avatarState.hasCustomOrPreset && (avatarState.preferBuiltIn || serverAvatarBytes == null)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        item(key = "default-mascot") {
                            PresetCard(
                                title = stringResource(R.string.avatar_preset_default_name),
                                subtitle = stringResource(R.string.avatar_preset_animated_tag),
                                drawableRes = R.drawable.avatar_default_idle,
                                selected = isDefaultSelected,
                                onClick = { viewModel.resetToDefault(serverProfileName) },
                            )
                        }
                        items(AvatarPreset.entries, key = { it.id }) { preset ->
                            PresetCard(
                                title = stringResource(preset.nameRes()),
                                subtitle = stringResource(R.string.avatar_preset_five_moods_tag),
                                drawableRes = preset.drawableFor(AgentMood.IDLE),
                                selected = activePet == null && avatarState.preset == preset && avatarState.customBasePath == null,
                                onClick = { viewModel.selectPreset(preset, serverProfileName) },
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    OutlinedButton(
                        onClick = {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = CircleShape,
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoCamera,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.avatar_choose_photo),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            // 2b. Hermes native animated companion generator + Petdex gallery (`pet.*`)
            item(key = "hermes-pets") {
                HermesPetStudioSection(
                    activePet = activePet,
                    gallery = petGallery,
                    galleryLoading = galleryLoading,
                    thumbs = petThumbs,
                    genStatus = genStatus,
                    gen = genState,
                    previewMood = previewMood,
                    busy = busy,
                    onRefreshGallery = { viewModel.loadHermesPets(force = true) },
                    onLoadThumb = viewModel::loadPetThumb,
                    onSelectPet = viewModel::selectHermesPet,
                    onPromptChange = viewModel::setGenPrompt,
                    onPetNameChange = viewModel::setGenPetName,
                    onReferencePicked = viewModel::setReferenceImage,
                    onProviderSelect = viewModel::setGenProvider,
                    onGenerateDrafts = viewModel::startGenerateDrafts,
                    onSelectDraft = viewModel::selectDraft,
                    onHatch = viewModel::startHatch,
                    onAdoptHatched = viewModel::adoptHatched,
                    onDiscardHatched = viewModel::discardHatched,
                    onCancelGen = viewModel::cancelGeneration,
                )
            }

            // 3. Header disc size selector (exact 5 sizes)
            item(key = "size") {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    HorizontalDivider()
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.avatar_size_title),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AvatarSize.entries.forEach { option ->
                            FilterChip(
                                selected = avatarSize == option,
                                onClick = { viewModel.setAvatarSize(option) },
                                label = { Text(stringResource(option.labelRes()), maxLines = 1) },
                            )
                        }
                    }
                }
            }

            // 4. Own clip (global or per mood)
            item(key = "own-clip") {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    HorizontalDivider()
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.avatar_own_clip_title),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            if (avatarState.ownClip != null) R.string.avatar_own_clip_on
                            else R.string.avatar_own_clip_body
                        ),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = { clipChooser.choose() },
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        ) {
                            Text(
                                text = stringResource(
                                    if (avatarState.ownClip != null) R.string.avatar_own_clip_replace
                                    else R.string.avatar_own_clip_choose
                                ),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (avatarState.ownClip != null) {
                            Button(
                                onClick = { viewModel.clearOwnClip() },
                                modifier = Modifier.weight(1f).height(44.dp),
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.avatar_own_clip_default),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    AgentMood.entries.forEach { state ->
                        val hasMoodClip = avatarState.ownMoodClips.containsKey(state)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(state.labelRes()),
                                modifier = Modifier.weight(1f),
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            TextButton(onClick = { clipChooser.choose(state) }) {
                                Text(
                                    stringResource(
                                        if (hasMoodClip) R.string.avatar_own_clip_replace
                                        else R.string.avatar_own_clip_choose
                                    )
                                )
                            }
                            if (hasMoodClip) {
                                TextButton(onClick = { viewModel.clearOwnClip(state) }) {
                                    Text(stringResource(R.string.avatar_own_clip_mood_remove))
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.avatar_own_clip_local),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetCard(
    title: String,
    subtitle: String,
    drawableRes: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        border = if (selected) BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary) else null,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    ) {
        Column(Modifier.width(112.dp).padding(bottom = 8.dp)) {
            Box(Modifier.size(112.dp)) {
                Image(
                    painter = painterResource(drawableRes),
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (selected) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(22.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }
            Text(
                text = title,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
