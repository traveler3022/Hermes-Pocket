package com.hermes.android.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hermes.android.R
import com.hermes.android.ui.design.HxCellPos
import com.hermes.android.ui.design.HxSpace
import com.hermes.android.ui.viewmodel.ModelFavorite
import com.hermes.android.ui.viewmodel.ModelFavorites
import com.hermes.android.ui.viewmodel.ModelOption

private sealed interface ModelSheetPage {
    data object Main : ModelSheetPage
    data object Effort : ModelSheetPage
    data class Provider(val slug: String) : ModelSheetPage
}

// Providers with more models than this get a search box on their page.
private const val SEARCH_THRESHOLD = 12

/** Composer chip label: the model id without its vendor prefix ("anthropic/claude-x" → "claude-x"). */
internal fun shortModelName(model: String): String = model.substringAfterLast('/')

/**
 * The sheet's centred main header with a manual refresh button on the right
 * (the chat picker's "Refresh", mirroring AntiGem's picker header: a spinner
 * while the refresh runs). Same look as [HxSheetHeader]: centred title, round
 * button at the end.
 */
@Composable
private fun SheetHeaderWithRefresh(
    title: String,
    refreshing: Boolean,
    onRefresh: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(bottom = HxSpace.sm),
        contentAlignment = Alignment.Center,
    ) {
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
        IconButton(
            onClick = onRefresh,
            enabled = !refreshing,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 8.dp).size(40.dp),
        ) {
            if (refreshing) {
                CircularProgressIndicator(modifier = Modifier.size(17.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.refresh),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Chat model sheet, opened from the composer's model chip: starred models
 * first, then reasoning effort and the providers as nested pages. Models are
 * only listed inside their provider — the full catalogue is hundreds of rows
 * and the same model id is often served by several providers.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelPickerSheet(
    models: List<ModelOption>,
    favorites: List<ModelFavorite>,
    activeModel: String?,
    activeProvider: String?,
    reasoningLevel: String,
    isLoading: Boolean,
    onSelectModel: (ModelOption) -> Unit,
    onToggleFavorite: (ModelOption) -> Unit,
    onReasoningLevelChange: (String) -> Unit,
    onDismiss: () -> Unit,
    /** False where no effort applies (a task or MoA slot): the Effort row is left out. */
    showEffort: Boolean = true,
    /** Header of the main page; the sheet is also used to pick a task's or preset's model. */
    title: String? = null,
    /** Adds an "Automatic" row on top that hands the choice back to Hermes. */
    autoOption: (() -> Unit)? = null,
    autoSelected: Boolean = false,
    /** A manual refresh is running — the main header shows a small spinner. */
    refreshing: Boolean = false,
    /** Manual refresh button on the main header (null hides it, e.g. aux/MoA/cron pickers). */
    onRefresh: (() -> Unit)? = null,
) {
    var page by remember { mutableStateOf<ModelSheetPage>(ModelSheetPage.Main) }
    var query by remember { mutableStateOf("") }
    val byProvider = remember(models) { models.groupBy { it.provider } }
    // Same id under several providers: also match the provider, unless the
    // reported one isn't a slug in this list (then the id alone decides).
    val isActive: (ModelOption) -> Boolean = { model ->
        model.modelId == activeModel &&
            (activeProvider.isNullOrBlank() || activeProvider !in byProvider || model.provider == activeProvider)
    }
    fun open(next: ModelSheetPage) {
        query = ""
        page = next
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false),
        // Claude look (open-ui 2084): warm grey sheet, rows on raised rounded cards.
        containerColor = sheetColor(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        // No top inset: the default one grows as the sheet nears the status bar, so a
        // list just shorter than the screen moves its own Expanded anchor every frame,
        // the settle animation never ends and every tap is taken as a drag.
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom) },
    ) {
        LazyColumn(
            // Shrinks to make room for the pinned Effort card; never pushes it off screen.
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = HxSpace.lg, end = HxSpace.lg, bottom = HxSpace.lg),
        ) {
            when (val current = page) {
                ModelSheetPage.Main -> {
                    item {
                        if (onRefresh != null) {
                            SheetHeaderWithRefresh(
                                title = title ?: stringResource(R.string.model),
                                refreshing = refreshing,
                                onRefresh = onRefresh,
                            )
                        } else {
                            SheetHeader(title ?: stringResource(R.string.model), onBack = null)
                        }
                    }
                    if (autoOption != null) {
                        item {
                            ChoiceRow(
                                title = stringResource(R.string.aux_auto),
                                subtitle = stringResource(R.string.aux_auto_desc),
                                selected = autoSelected,
                                pos = HxCellPos.Single,
                                onClick = autoOption,
                            )
                        }
                        item { Spacer(Modifier.height(HxSpace.md)) }
                    }
                    if (favorites.isEmpty()) {
                        item {
                            SheetHint(
                                stringResource(R.string.star_models_inside_a_provider_to_pin, ModelFavorites.MAX)
                            )
                        }
                    }
                    itemsIndexed(favorites, key = { _, it -> "fav:${it.provider}/${it.modelId}" }) { index, favorite ->
                        val model = byProvider[favorite.provider]?.firstOrNull { it.modelId == favorite.modelId }
                            ?: ModelOption(favorite.provider, favorite.modelId, favorite.modelId, requiresApiKey = false)
                        ModelRow(
                            model = model,
                            subtitle = providerLabel(model),
                            selected = isActive(model),
                            starred = true,
                            starEnabled = true,
                            pos = cellPos(index, favorites.size),
                            onClick = { onSelectModel(model) },
                            onToggleStar = { onToggleFavorite(model) },
                        )
                    }
                    item { SheetSection(stringResource(R.string.providers)) }
                    when {
                        models.isEmpty() && isLoading -> item {
                            CircularProgressIndicator(modifier = Modifier.padding(HxSpace.sm))
                        }
                        models.isEmpty() -> item { SheetHint(stringResource(R.string.no_models_loaded)) }
                        else -> {
                            val slugs = byProvider.keys.sorted()
                            itemsIndexed(slugs, key = { _, it -> "provider:$it" }) { index, slug ->
                                val providerModels = byProvider.getValue(slug)
                                val first = providerModels.first()
                                NavRow(
                                    title = providerLabel(first),
                                    value = providerModels.size.toString(),
                                    highlighted = providerModels.any(isActive),
                                    subtitle = usageLine(first),
                                    subtitleWarning = first.limitedUntil != null || first.usage.any { it.usedPercent >= 90 },
                                    pos = cellPos(index, slugs.size),
                                ) { open(ModelSheetPage.Provider(slug)) }
                            }
                        }
                    }
                }

                ModelSheetPage.Effort -> {
                    item { SheetHeader(stringResource(R.string.effort)) { open(ModelSheetPage.Main) } }
                    itemsIndexed(reasoningLevels) { index, level ->
                        ChoiceRow(
                            title = reasoningLevelLabel(level),
                            selected = level == reasoningLevel,
                            pos = cellPos(index, reasoningLevels.size),
                            onClick = {
                                onReasoningLevelChange(level)
                                open(ModelSheetPage.Main)
                            },
                        )
                    }
                }

                is ModelSheetPage.Provider -> {
                    val providerModels = byProvider[current.slug].orEmpty()
                    val shown = if (query.isBlank()) {
                        providerModels
                    } else {
                        providerModels.filter { it.modelId.contains(query, ignoreCase = true) }
                    }
                    item {
                        SheetHeader(providerModels.firstOrNull()?.let(::providerLabel) ?: current.slug) {
                            open(ModelSheetPage.Main)
                        }
                    }
                    if (providerModels.size > SEARCH_THRESHOLD) {
                        item {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                placeholder = { Text(stringResource(R.string.search_models_2)) },
                                modifier = Modifier.fillMaxWidth().padding(bottom = HxSpace.md),
                            )
                        }
                    }
                    itemsIndexed(shown) { index, model ->
                        val starred = ModelFavorite(model.provider, model.modelId) in favorites
                        ModelRow(
                            model = model,
                            subtitle = null,
                            selected = isActive(model),
                            starred = starred,
                            starEnabled = starred || favorites.size < ModelFavorites.MAX,
                            pos = cellPos(index, shown.size),
                            onClick = { onSelectModel(model) },
                            onToggleStar = { onToggleFavorite(model) },
                        )
                    }
                    if (favorites.size >= ModelFavorites.MAX) {
                        item {
                            SheetHint(
                                stringResource(R.string.models_starred_unstar_one_to_add_another, ModelFavorites.MAX)
                            )
                        }
                    }
                }
            }
        }
        // Effort is pinned under the list on the main page as its own card: a long
        // provider list would otherwise scroll it away, and it changes mid-chat as
        // often as the model. Its page keeps Claude's two-step (round back button).
        if (showEffort && page == ModelSheetPage.Main) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = HxSpace.lg, end = HxSpace.lg, top = HxSpace.xs, bottom = HxSpace.lg),
            ) {
                NavRow(stringResource(R.string.effort), reasoningLevelLabel(reasoningLevel), pos = HxCellPos.Single) {
                    open(ModelSheetPage.Effort)
                }
            }
        }
    }
}
