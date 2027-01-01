package com.hermes.android.ui.screen

import com.hermes.android.ui.design.HxRadius
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.res.stringResource
import com.hermes.android.R
import com.hermes.android.ui.component.ContentBlock
import com.hermes.android.ui.component.ImageGallery
import com.hermes.android.ui.component.parseContentBlocks
import com.hermes.android.ui.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import com.hermes.android.ui.icons.filled.Code
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import com.hermes.android.ui.icons.filled.Stop
import com.hermes.android.ui.design.HxAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermes.android.ui.viewmodel.ConfigViewModel
import com.hermes.android.ui.viewmodel.ApprovalCardModel
import com.hermes.android.ui.viewmodel.ApprovalQueue
import com.hermes.android.ui.viewmodel.ChatConnectionState
import com.hermes.android.ui.viewmodel.ChatMessage
import com.hermes.android.ui.viewmodel.ChatViewModel
import com.hermes.android.ui.viewmodel.ErrorEvent
import com.hermes.android.ui.viewmodel.SessionItem
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.rememberCoroutineScope
import android.content.Context
import androidx.compose.foundation.shape.CircleShape
import com.hermes.android.ui.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Delete
import com.hermes.android.ui.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalFocusManager
import coil.compose.AsyncImage
import com.hermes.android.ui.design.HxSpace
import com.hermes.android.ui.design.HxHeaderCircleButton
import com.hermes.android.ui.design.HxIcons
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.platform.LocalResources

// Extracted composables (same package, no import needed):
// - ChatConnection.kt: ConnectionIndicator, ConnectionRetryBanner, ShimmerSkeleton
// - ChatContentBlocks.kt: InlineImageBlock, CodeBlockCard, MermaidBlockCard, HtmlBlockCard, ArtifactCard, extractCodeBlocks
// - WorkspaceDrawer.kt: WorkspaceDrawerSheet
// - AgentTodoCard.kt: AgentTodoCard
// - ChatMessages.kt: ThinkingBlock, MessageBubble
// - ChatInputBar.kt: InputBar
// - ChatUtils.kt: formatRelativeTime, highlightText, thinkingDotStr


/**
 * Main Chat screen.
 *
 * Depends ONLY on [ChatViewModel] — never on gateway or runtime packages
 * (Phase 1.5 Rule 1: Strict Layer Dependency).
 *
 * Features (Step 4):
 * - Message list with user/assistant/tool messages
 * - Streaming text appearance
 * - Tool call cards
 * - Slash command input
 * - Stop button (interrupt)
 * - Session drawer
 * - New conversation button
 * - Copy message (long-press) [#2]
 * - Code block copy button [#3]
 * - Scroll-to-bottom FAB [#4]
 * - Retry / Regenerate [#5]
 * - Better connection error retry [#7]
 * - Quick model switch from chat [#8]
 * - Search in current chat [#16]
 * - Save draft message [#23]
 * - Better session drawer with relative time [#26]
 * - Loading skeleton / shimmer [#32]
 *
 * Reference: migration-spec-v1.0, docs/06-migration-order/01-roadmap.md Step 4
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    onNavigateToSettings: () -> Unit = {},
    onNavigateToSessions: () -> Unit = {},
    onNavigateToRuntime: () -> Unit = {},
    onNavigateToCron: () -> Unit = {},
    onNavigateToGroups: () -> Unit = {},
    onNavigateToKanban: () -> Unit = {},
    onNavigateToMedia: () -> Unit = {},
    onNavigateToAvatarStudio: () -> Unit = {},
    onNavigateToDesktop: () -> Unit = {},
    sharedText: String? = null,
    onSharedTextTaken: () -> Unit = {},
    resumeSessionId: String? = null,
    // The phone's assistant gesture: a new object per invocation, until taken.
    assistOpen: Any? = null,
    onAssistTaken: () -> Unit = {},
    themeModeState: com.hermes.android.ui.theme.ThemeModeState? = null,
    viewModel: ChatViewModel = hiltViewModel(),
    // The model catalogue and the switch itself already live in ConfigViewModel
    // — including the part that is easy to get wrong, which is telling the live
    // session about the change rather than only the next one. Reaching for it
    // here keeps one implementation of that rather than a second copy.
    modelPicker: com.hermes.android.ui.viewmodel.ModelPickerViewModel = hiltViewModel(),
    profilesViewModel: com.hermes.android.ui.viewmodel.ProfilesViewModel = hiltViewModel(),
    projectsViewModel: com.hermes.android.ui.viewmodel.ProjectsViewModel = hiltViewModel(),
    subagents: com.hermes.android.ui.viewmodel.SubagentViewModel = hiltViewModel(),
    topicsViewModel: com.hermes.android.ui.viewmodel.TopicsViewModel = hiltViewModel(),
    drawerLayoutViewModel: com.hermes.android.ui.viewmodel.DrawerLayoutViewModel = hiltViewModel(),
    avatarViewModel: com.hermes.android.ui.viewmodel.AvatarViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val subagentSheet by subagents.sheet.collectAsStateWithLifecycle()
    val modelPickerState by modelPicker.uiState.collectAsStateWithLifecycle()
    val notification by viewModel.notification.collectAsStateWithLifecycle()
    val slashCommands by viewModel.slashCommands.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    val confirmTick = { haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm) }
    val resources = LocalResources.current
    val filesUnavailable = stringResource(R.string.no_files_app_found_open_your_file)
    var fullscreenImageUrl by remember { mutableStateOf<String?>(null) }
    var showChanges by remember { mutableStateOf(false) }
    var showContext by remember { mutableStateOf(false) }
    var drawerMenuTarget by remember { mutableStateOf<SessionItem?>(null) }
    var moveToProjectTarget by remember { mutableStateOf<SessionItem?>(null) }
    // Topics: the long-press menu, and its rename and start-fresh dialogs.
    var topicMenuTarget by remember { mutableStateOf<com.hermes.android.domain.topics.ChatTopic?>(null) }
    var topicRenameTarget by remember { mutableStateOf<com.hermes.android.domain.topics.ChatTopic?>(null) }
    var topicFreshTarget by remember { mutableStateOf<com.hermes.android.domain.topics.ChatTopic?>(null) }
    var reorderingTopics by remember { mutableStateOf(false) }
    val topics by topicsViewModel.topics.collectAsStateWithLifecycle()
    val drawerLayout by drawerLayoutViewModel.prefs.collectAsStateWithLifecycle()
    val drawerProjects by projectsViewModel.uiState.collectAsStateWithLifecycle()
    val topicFailedText = stringResource(R.string.topic_failed)
    // The topic whose chat is open, by the chat's stored id or its lineage's first id.
    val openTopic = run {
        val key = uiState.activeSessionKey ?: uiState.activeSessionId
        val lineage = uiState.sessions.firstOrNull { it.id == key }?.lineageRootId
        topics.firstOrNull { key != null && (it.sessionId == key || it.sessionId == lineage) }
    }
    val openTopicChatTitle = openTopic?.let { topic ->
        (uiState.sessions.firstOrNull { it.id == topic.sessionId }
            ?: uiState.sessions.firstOrNull { it.lineageRootId == topic.sessionId })?.title
    }
    LaunchedEffect(topicsViewModel) {
        topicsViewModel.events.collect { event ->
            when (event) {
                is com.hermes.android.ui.viewmodel.TopicsViewModel.Event.Open -> viewModel.resumeSession(event.sessionId)
                is com.hermes.android.ui.viewmodel.TopicsViewModel.Event.ListChanged -> viewModel.loadSessionList()
                is com.hermes.android.ui.viewmodel.TopicsViewModel.Event.Failed -> Toast.makeText(
                    context,
                    listOfNotNull(topicFailedText, event.message).joinToString(": "),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val movedToText = stringResource(R.string.moved_to_project)
    val subagentTexts = mapOf(
        com.hermes.android.ui.viewmodel.SubagentViewModel.QUEUED to stringResource(R.string.subagent_queued),
        com.hermes.android.ui.viewmodel.SubagentViewModel.REJECTED to stringResource(R.string.subagent_rejected),
        com.hermes.android.ui.viewmodel.SubagentViewModel.STOPPED to stringResource(R.string.subagent_stopped),
        com.hermes.android.ui.viewmodel.SubagentViewModel.ALREADY_ENDED to stringResource(R.string.subagent_ended),
    )
    LaunchedEffect(subagents) {
        subagents.messages.collect { key -> snackbarHostState.showSnackbar(subagentTexts[key] ?: key) }
    }
    // Another chat opened: the sheet's child belongs to the old one.
    LaunchedEffect(uiState.activeSessionId) {
        val open = subagents.sheet.value
        if (open != null && open.sessionId != uiState.activeSessionId) subagents.close()
    }
    val moveFailedText = stringResource(R.string.move_to_project_failed)
    LaunchedEffect(projectsViewModel) {
        projectsViewModel.moveResults.collect { result ->
            val text = when (result) {
                is com.hermes.android.ui.viewmodel.ProjectsViewModel.MoveResult.Moved ->
                    String.format(movedToText, result.projectLabel)
                is com.hermes.android.ui.viewmodel.ProjectsViewModel.MoveResult.Failed ->
                    listOfNotNull(moveFailedText, result.message).joinToString(": ")
            }
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }
    val chatArchivedText = stringResource(R.string.chat_archived)
    val undoText = stringResource(R.string.undo)
    LaunchedEffect(viewModel) {
        viewModel.archivedChats.collect { sessionId ->
            // Not awaited here: a second archive must not wait for the first bar to leave.
            launch {
                val result = snackbarHostState.showSnackbar(
                    message = chatArchivedText,
                    actionLabel = undoText,
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) viewModel.drawerUnarchive(sessionId)
            }
        }
    }
    var deleteFromMessageId by remember { mutableStateOf<String?>(null) }
    var showModelSheet by remember { mutableStateOf(false) }
    var showProfiles by remember { mutableStateOf(false) }
    val kanbanSwitchedOn by viewModel.kanbanSwitchedOn.collectAsStateWithLifecycle()
    val profilesState by profilesViewModel.uiState.collectAsStateWithLifecycle()
    val activeProfile by profilesViewModel.active.collectAsStateWithLifecycle()
    val avatarState by avatarViewModel.state.collectAsStateWithLifecycle()
    val avatarSize by avatarViewModel.avatarSize.collectAsStateWithLifecycle()
    // Null (the plain "Hermes" title) until the list is in, and for the default profile.
    val resolvedProfile = profilesState.profiles
        .firstOrNull { if (activeProfile == null) it.isDefault else it.name == activeProfile }
    val activeProfileTitle = resolvedProfile?.title
    val hasPendingInteractive = uiState.messages.any {
        it is ChatMessage.InteractiveRequest && !it.answered && !it.expired
    }
    val hasRunningSubagent = uiState.messages.any {
        it is ChatMessage.SubagentCard && !it.isComplete
    }
    val isMakingToolRunning = uiState.messages.any { msg ->
        msg is ChatMessage.ToolCall && msg.isRunning && (
            msg.toolName.contains("write", ignoreCase = true) ||
                msg.toolName.contains("edit", ignoreCase = true) ||
                msg.toolName.contains("patch", ignoreCase = true) ||
                msg.toolName.contains("image", ignoreCase = true) ||
                msg.toolName.contains("create", ignoreCase = true) ||
                msg.toolName.contains("terminal", ignoreCase = true)
            )
    }

    // Feature #4: Detect if user has scrolled away from bottom
    val showScrollToBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            chatAwayFromBottom(layoutInfo.totalItemsCount, layoutInfo.visibleItemsInfo.lastOrNull()?.index)
        }
    }

    // Feature #16: Filter messages based on search query
    // Long chats render a window — the latest turns, with older ones added as
    // the list is scrolled to the top (ChatHistoryWindow). Search spans all.
    val windowedMessages = rememberChatHistoryWindow(
        messages = uiState.messages,
        listState = listState,
        resetKey = uiState.sessionLoadedAt,
        enabled = uiState.searchQuery.isBlank(),
    )
    val filteredMessages = remember(windowedMessages, uiState.searchQuery) {
        // Last-resort safety net: the LazyColumn below is keyed by message id
        // (required for correct animation/scroll behavior), and Compose treats
        // a repeated key as fatal — it crashes the whole screen rather than
        // just misrendering. A duplicate id should never reach here (event
        // handlers update in place instead of appending when an id already
        // exists), but distinctBy costs nothing on a chat-length list and
        // means a future event-handling bug degrades to "a message is
        // missing" instead of a hard crash.
        val deduped = windowedMessages.distinctBy { it.id }
        if (uiState.searchQuery.isBlank()) {
            deduped
        } else {
            val query = uiState.searchQuery.lowercase()
            deduped.filter { msg ->
                when (msg) {
                    is ChatMessage.User -> msg.text.lowercase().contains(query)
                    is ChatMessage.Assistant -> msg.text.lowercase().contains(query)
                    is ChatMessage.ToolCall -> (msg.toolName.lowercase().contains(query) ||
                            msg.argsText?.lowercase()?.contains(query) == true ||
                            msg.resultText?.lowercase()?.contains(query) == true)
                    is ChatMessage.Status -> msg.text.lowercase().contains(query)
                    is ChatMessage.InteractiveRequest -> msg.question.lowercase().contains(query)
                    is ChatMessage.SubagentCard -> msg.text.lowercase().contains(query)
                }
            }
        }
    }

    // An agent turn is not one message. The gateway opens a new assistant
    // message for every stretch of narration between tool calls, so a single
    // question can produce a dozen — and left alone, the chat fills up with the
    // agent talking to itself on the way to an answer.
    //
    // Whatever a turn did on the way is collected in list order and shown in a
    // trace rather than as loose cards and fragments. List order is also what
    // gives that trace a true sequence: reasoning and tool events carry no
    // shared ordering key, but the order they arrived in is one.
    //
    // Two independent choices shape what folds:
    //
    //  • Narration — off by default, so only the message that ends a turn stays
    //    on the chat surface. A reader who wants the running commentary turns it
    //    back on in Settings, and then every fragment keeps its place in the
    //    flow with its own reasoning and its own tools beneath it.
    //  • Search — while a query is active nothing folds at all, tool cards
    //    included, because a hit must never be hidden inside a closed sheet.
    val searching = uiState.searchQuery.isNotBlank()
    val foldNarration = !searching && themeModeState?.showInlineNarration != true
    //
    // The cache hands back the previous list for every trace whose content is
    // unchanged: a fresh list per rebuild (every 80ms while streaming) made
    // every visible bubble recompose, and long chats crawled.
    val turnWorkCache = remember { TurnWorkCache() }
    val turnWork: Map<String, List<HxTraceItem>> =
        remember(filteredMessages, foldNarration, searching) {
            if (searching) {
                emptyMap()
            } else {
                turnWorkCache.build(filteredMessages, foldNarration)
            }
        }

    // What folded into a trace leaves the flow: every tool card a trace
    // carries, and — when narration is folded — every assistant message but
    // the one ending its turn.
    val visibleMessages = remember(filteredMessages, turnWork, searching) {
        visibleChatMessages(filteredMessages, turnWork, searching)
    }

    // With short replies folded, a turn's whole trace hangs off the reply that
    // ends it, and that moves to a new bubble every time an interim reply is
    // sealed. A sheet held by the bubble closed with it, mid-turn. So in this
    // mode the sheet belongs to the turn and lives here, and stays open while
    // the turn moves on beneath it. Unfolded, each reply keeps its own sheet.
    val traceOwners = remember(filteredMessages, foldNarration) {
        if (foldNarration) traceOwnersByTurn(filteredMessages) else emptyMap()
    }
    val traceTurnOf = remember(traceOwners) {
        traceOwners.entries.associate { (turn, owner) -> owner to turn }
    }
    var openTraceTurn by remember { mutableStateOf<String?>(null) }
    val traceElapsed = remember { mutableStateMapOf<String, Long?>() }

    // What the agent is doing right now (null = idle). Derived, not stored —
    // the running tool cards / streaming flags already carry the state.
    // Shown in the connection-status slot of the top bar while a turn runs
    // (user decision: working state replaces the connection chip, no extra
    // chrome), and reused to gate the live plan (todo) strip so it only
    // appears while the plan is actually being executed.
    // Removed: agent activity text was distracting - ConnectionIndicator handles it
    val agentActivity: String? = null

    // The drawer's own state is the only source of truth (as in Aether): nothing
    // drives it from the ViewModel any more. The old two-way sync let a late
    // showSessionDrawer write (e.g. a chat finishing loading) call open()/close()
    // on the sheet while the user was handling it.
    //
    // The ViewModel only mirrors it, to refresh the chat list while it is open.
    // Hiding the keyboard lives here so it also covers the drawer being swiped
    // open: otherwise the keyboard stays up and covers the foot of the sheet.
    // 840dp is where Material puts "expanded" width: tablets, unfolded phones, landscape on big phones.
    val wideLayout = LocalConfiguration.current.screenWidthDp >= 840
    LaunchedEffect(drawerState.isOpen, wideLayout) {
        if (drawerState.isOpen || wideLayout) {
            if (drawerState.isOpen) {
                keyboardController?.hide()
                focusManager.clearFocus()
            }
            // However it opened (hamburger or swipe), or always there on a wide screen: a current chat list.
            viewModel.onSessionDrawerOpened()
            profilesViewModel.load()
            // The drawer's project chips and Topics section: another device may have changed either.
            projectsViewModel.load()
            topicsViewModel.refresh()
        } else {
            viewModel.closeSessionDrawer()
        }
    }

    // When a new message arrives, scroll the latest USER message to the TOP
    // of the viewport. This mirrors the Gemini / ChatGPT mobile pattern: the
    // user's question stays pinned at the top of the visible area, leaving
    // room below for the AI's reply to stream in. The eye stays at the top,
    // no constant scroll-chasing, no flicker.
    //
    // We deliberately do NOT auto-scroll during streaming. Earlier attempts
    // keyed an effect off the streaming content length and ran a scroll on
    // every token — that caused an infinite render loop (scrollToItem flips
    // isScrollInProgress, which re-collects, which re-launches the effect,
    // which scrolls again, every second).
    //
    // Keying on messages.size (as this used to) has the same problem one
    // level up: a single agent turn appends more than one item — a tool-call
    // card per tool it runs, a status line, a sub-agent card, the assistant's
    // own placeholder message before text starts arriving — so the size
    // changes repeatedly through one turn, and every change re-ran the
    // scroll and snapped back to the top of the (unchanged) user message.
    // That's what "keeps jumping to the top while it's still writing, can't
    // read it" was: not a per-token loop, but the same re-trigger one layer
    // up. Key on the last user message's *id* instead — it only changes when
    // a genuinely new user turn starts, so this now fires once per turn,
    // not once per item the agent happens to add while answering it.
    //
    // scrollToItem (instant) is used instead of animateScrollToItem so there
    // is no animation in flight to be cancelled/restarted by the next event.
    //
    // The index must come from visibleMessages — the list the LazyColumn
    // renders. uiState.messages still holds the tool-call cards it hides, so
    // its index pointed further down and pushed the message above the screen.

    // Diagnostic: a turn running with no reply drawn. Says in the connection journal
    // whether the reply is missing from the state or only from what the list draws.
    val streamingInState = uiState.messages.lastOrNull { it is ChatMessage.Assistant && it.isStreaming }?.id
    val replyDrawn = streamingInState != null && visibleMessages.any { it.id == streamingInState }
    LaunchedEffect(uiState.isSending, streamingInState, replyDrawn, uiState.activeSessionId) {
        if (!uiState.isSending || replyDrawn) return@LaunchedEffect
        kotlinx.coroutines.delay(4_000)
        timber.log.Timber.w(
            "[Render] turn running, no reply drawn: session=${uiState.activeSessionId} " +
                "inState=${streamingInState != null} messages=${uiState.messages.size} " +
                "windowed=${windowedMessages.size} visible=${visibleMessages.size}",
        )
    }
    // The rules live in ChatScroll.kt (chatPinKey / chatPinIndex), tested in ChatScrollTest.
    PinNewestTurn(listState, visibleMessages)

    // Jump to last message whenever a session is loaded/resumed
    LaunchedEffect(uiState.sessionLoadedAt) {
        if (uiState.sessionLoadedAt > 0L && visibleMessages.isNotEmpty()) {
            listState.scrollToChatEnd(visibleMessages.lastIndex, animate = false)
        }
    }

    // Show error snackbar with auto-dismiss based on severity
    LaunchedEffect(uiState.errorEvent) {
        uiState.errorEvent?.let { event ->
            snackbarHostState.showSnackbar(
                message = (event as? ErrorEvent.Critical)?.messageRes?.let { resources.getString(it) } ?: event.message,
                // One that stays until dismissed carries the button that dismisses it.
                withDismissAction = event.autoDismissMs <= 0,
                duration = if (event.autoDismissMs > 0) SnackbarDuration.Short else SnackbarDuration.Indefinite,
            )
            // Auto-dismiss after specified duration (0 = manual only)
            if (event.autoDismissMs > 0) {
                delay(event.autoDismissMs)
            }
            viewModel.clearErrorEvent()
        }
    }

    // Feature #23: Save draft when input changes (debounced via LaunchedEffect).
    // Empty text is saved too: it removes the draft, which otherwise came back after a restart.
    LaunchedEffect(uiState.inputText) {
        kotlinx.coroutines.delay(500L)
        viewModel.saveDraft()
    }

    // Pre-fill input from share intent
    LaunchedEffect(resumeSessionId) {
        if (!resumeSessionId.isNullOrBlank()) {
            viewModel.openRouteSession(resumeSessionId)
        }
    }

    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrBlank()) {
            viewModel.updateInputText(sharedText)
            onSharedTextTaken()
        }
    }

    // Opened by the assistant gesture: a new chat, and the voice input asks at once.
    var voiceRequest by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(assistOpen) {
        if (assistOpen != null) {
            viewModel.openAssistantChat()
            voiceRequest = assistOpen
            onAssistTaken()
        }
    }

    // The chat list's sheet content, in the modal drawer or, on a wide screen, the permanent one.
    val drawerBody: @Composable ColumnScope.() -> Unit = {
                // Pinned chats first, each group by last update in the chosen order.
                val drawerSessions = remember(uiState.sessions, uiState.drawerPinnedIds, uiState.drawerSortNewest) {
                    val byTime = if (uiState.drawerSortNewest) {
                        uiState.sessions.sortedByDescending { it.updatedAt }
                    } else {
                        uiState.sessions.sortedBy { it.updatedAt }
                    }
                    byTime.sortedByDescending { it.id in uiState.drawerPinnedIds }
                }
                val closeDrawerThen: (() -> Unit) -> Unit = { action ->
                    if (!wideLayout) scope.launch { drawerState.close() }
                    action()
                }
                // Read here as values, not inside the row lambdas: rows reading uiState
                // re-ran on every streaming flush, drawer closed or not.
                val sessionActivity = uiState.sessionActivity
                val waitingIds = remember(uiState.pendingApprovals) {
                    ApprovalQueue.waitingIds(uiState.pendingApprovals)
                }
                WorkspaceDrawerSheet(
                    sessions = drawerSessions,
                    // Rows are keyed by stored id; the live id never matched one, so the
                    // open chat was never highlighted.
                    activeSessionId = uiState.activeSessionKey ?: uiState.activeSessionId,
                    pulseOf = { session ->
                        when {
                            session.id in waitingIds -> SessionPulse.Waiting
                            sessionActivity[session.id]?.isRunning == true -> SessionPulse.Running
                            sessionActivity[session.id]?.failed == true -> SessionPulse.Failed
                            else -> SessionPulse.None
                        }
                    },
                    unreadOf = { session -> sessionActivity[session.id]?.unreadReplies ?: 0 },
                    pinnedIds = uiState.drawerPinnedIds,
                    destinations = rememberWorkspaceDestinations(
                        onScheduled = { closeDrawerThen(onNavigateToCron) },
                        onGroups = { closeDrawerThen(onNavigateToGroups) },
                        onKanban = if (kanbanSwitchedOn && viewModel.kanbanAvailable) {
                            { closeDrawerThen(onNavigateToKanban) }
                        } else {
                            null
                        },
                        onMedia = { closeDrawerThen(onNavigateToMedia) },
                        onFiles = {
                            closeDrawerThen {
                                if (!openLinuxFiles(context, viewModel.linuxFiles)) {
                                    Toast.makeText(context, filesUnavailable, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                    ),
                    onSearch = { closeDrawerThen(onNavigateToSessions) },
                    onNewChat = {
                        confirmTick()
                        closeDrawerThen { viewModel.newConversation() }
                    },
                    onSessionClick = { session -> closeDrawerThen { viewModel.resumeSession(session.id) } },
                    onSessionLongClick = { session -> drawerMenuTarget = session },
                    onSettings = { closeDrawerThen(onNavigateToSettings) },
                    profileTitle = activeProfileTitle,
                    onProfileClick = {
                        profilesViewModel.load()
                        showProfiles = true
                    },
                    topics = topics,
                    onTopicClick = { topic ->
                        // The row the list has for the topic's chat, by its id or its lineage's first id.
                        val row = uiState.sessions.firstOrNull { it.id == topic.sessionId }
                            ?: uiState.sessions.firstOrNull { it.lineageRootId == topic.sessionId }
                        closeDrawerThen { viewModel.resumeSession(row?.id ?: topic.sessionId) }
                    },
                    onTopicLongClick = { topicMenuTarget = it },
                    projects = drawerProjects.projects,
                    reorderingTopics = reorderingTopics,
                    layout = drawerLayout,
                    onReordered = { ids ->
                        reorderingTopics = false
                        if (ids != topics.map { it.id }) topicsViewModel.reorder(ids)
                    },
                )

                // ── A topic's verbs, from its row's long press ─────────────
                topicMenuTarget?.let { topic ->
                    val at = topics.indexOfFirst { it.id == topic.id }
                    val above = topics.getOrNull(at - 1)?.takeIf { at >= 0 }
                    val below = topics.getOrNull(at + 1)?.takeIf { at >= 0 }
                    val act: (() -> Unit) -> () -> Unit = { block -> { topicMenuTarget = null; block() } }
                    ActionSheet(onDismiss = { topicMenuTarget = null }) {
                        ActionSheetHeader(topic.name, stringResource(R.string.topic_label))
                        ActionSheetRow(stringResource(R.string.topic_start_fresh), HxIcons.RotateCcw, act {
                            topicFreshTarget = topic
                        })
                        ActionSheetRow(stringResource(R.string.topic_rename), HxIcons.Pencil, act {
                            topicRenameTarget = topic
                        })
                        above?.let { other ->
                            ActionSheetRow(stringResource(R.string.topic_move_up), HxIcons.ArrowUp, act {
                                topicsViewModel.move(topic, other)
                            })
                        }
                        below?.let { other ->
                            ActionSheetRow(stringResource(R.string.topic_move_down), HxIcons.ArrowDown, act {
                                topicsViewModel.move(topic, other)
                            })
                        }
                        if (above != null || below != null) {
                            ActionSheetRow(stringResource(R.string.topic_reorder), HxIcons.GripVertical, act {
                                reorderingTopics = true
                            })
                        }
                        ActionSheetRow(stringResource(R.string.topic_remove), HxIcons.X, act {
                            confirmTick()
                            topicsViewModel.remove(topic)
                        })
                    }
                }

                // ── Rename a topic: its chat takes the same name ───────────
                topicRenameTarget?.let { topic ->
                    var name by remember(topic.id) { mutableStateOf(topic.name) }
                    val chatTitle = (uiState.sessions.firstOrNull { it.id == topic.sessionId }
                        ?: uiState.sessions.firstOrNull { it.lineageRootId == topic.sessionId })?.title
                    HxAlertDialog(
                        onDismissRequest = { topicRenameTarget = null },
                        title = { Text(stringResource(R.string.topic_rename)) },
                        text = {
                            Column {
                                Text(
                                    stringResource(R.string.topic_rename_detail),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = name,
                                    onValueChange = { name = it },
                                    singleLine = true,
                                    placeholder = { Text(topic.name) },
                                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                                )
                            }
                        },
                        // A topic always has a name, so Save waits for one.
                        confirmButton = {
                            Button(
                                enabled = name.isNotBlank(),
                                onClick = {
                                    topicRenameTarget = null
                                    topicsViewModel.rename(topic, name, chatTitle)
                                },
                            ) { Text(stringResource(R.string.save)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { topicRenameTarget = null }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                }

                // ── Start a topic fresh: its chat goes to the archive ──────
                topicFreshTarget?.let { topic ->
                    val chatTitle = (uiState.sessions.firstOrNull { it.id == topic.sessionId }
                        ?: uiState.sessions.firstOrNull { it.lineageRootId == topic.sessionId })?.title
                    HxAlertDialog(
                        onDismissRequest = { topicFreshTarget = null },
                        title = { Text(stringResource(R.string.topic_start_fresh_title, topic.name)) },
                        text = { Text(stringResource(R.string.topic_start_fresh_detail, topic.name)) },
                        confirmButton = {
                            Button(onClick = {
                                topicFreshTarget = null
                                confirmTick()
                                closeDrawerThen { topicsViewModel.startFresh(topic, chatTitle) }
                            }) { Text(stringResource(R.string.topic_start_fresh)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { topicFreshTarget = null }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                }

                // ── Long-press: the chat's actions, as a sheet ──────────────
                drawerMenuTarget?.let { target ->
                    val pinned = target.id in uiState.drawerPinnedIds
                    // "Active 5m ago"; a chat active this minute needs no line.
                    val age = ageOf(target.updatedAt, System.currentTimeMillis())
                        ?.takeIf { it.second != AgeUnit.Now }
                        ?.let { stringResource(R.string.chat_active_ago, shortAgeText(it)) }
                    val act: (() -> Unit) -> () -> Unit = { block -> { drawerMenuTarget = null; block() } }
                    ActionSheet(onDismiss = { drawerMenuTarget = null }) {
                        ActionSheetHeader(target.title, age)
                        ActionSheetRow(stringResource(R.string.rename), HxIcons.Pencil, act {
                            viewModel.drawerShowRename(target.id, target.title)
                        })
                        // A chat a topic already holds is in the Topics section, not here.
                        if (topics.none { it.sessionId == target.id || it.sessionId == target.lineageRootId }) {
                            ActionSheetRow(stringResource(R.string.topic_make), HxIcons.Hash, act {
                                confirmTick()
                                topicsViewModel.make(target)
                            })
                        }
                        ActionSheetRow(
                            if (pinned) stringResource(R.string.unpin) else stringResource(R.string.pin),
                            if (pinned) HxIcons.PinOff else HxIcons.Pin,
                            act {
                                confirmTick()
                                viewModel.drawerTogglePin(target.id)
                            },
                        )
                        ActionSheetRow(stringResource(R.string.move_to_project), HxIcons.FolderInput, act {
                            projectsViewModel.load()
                            moveToProjectTarget = target
                        })
                        ActionSheetRow(stringResource(R.string.archive), HxIcons.Archive, act {
                            confirmTick()
                            viewModel.drawerArchive(target.id)
                        })
                        ActionSheetRow(stringResource(R.string.delete), HxIcons.Trash2, act {
                            viewModel.drawerShowDelete(target.id)
                        }, destructive = true)
                    }
                }

                // ── Move to project: the desktop's session menu item ───────
                moveToProjectTarget?.let { target ->
                    val projectsState by projectsViewModel.uiState.collectAsStateWithLifecycle()
                    // The "no project" bucket has no folder to move into.
                    val targets = projectsState.projects.filter { it.path.isNotBlank() }
                    HxAlertDialog(
                        onDismissRequest = { moveToProjectTarget = null },
                        title = { Text(stringResource(R.string.move_to_project)) },
                        text = {
                            when {
                                projectsState.isLoading && targets.isEmpty() ->
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                targets.isEmpty() -> Text(stringResource(R.string.move_no_projects))
                                else -> LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                                    items(targets, key = { it.id }) { project ->
                                        TextButton(onClick = {
                                            moveToProjectTarget = null
                                            projectsViewModel.moveSession(target.id, project)
                                        }) {
                                            Text(project.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {},
                        dismissButton = {
                            TextButton(onClick = { moveToProjectTarget = null }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                }

                // ── Rename dialog ──────────────────────────────────────────
                uiState.drawerRenameTarget?.let { rename ->
                    HxAlertDialog(
                        onDismissRequest = { viewModel.drawerHideRename() },
                        title = { Text(stringResource(R.string.rename_chat)) },
                        text = {
                            OutlinedTextField(
                                value = rename.inputText,
                                onValueChange = { viewModel.drawerUpdateRenameText(it) },
                                singleLine = true,
                                placeholder = { Text(rename.currentTitle) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        confirmButton = {
                            Button(onClick = { viewModel.drawerConfirmRename() }) {
                                Text(stringResource(R.string.save))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { viewModel.drawerHideRename() }) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                    )
                }

                // ── Delete confirm dialog ──────────────────────────────────
                if (uiState.drawerDeleteTarget != null) {
                    val targetSession = uiState.sessions.find { it.id == uiState.drawerDeleteTarget }
                    HxAlertDialog(
                        onDismissRequest = { viewModel.drawerHideDelete() },
                        title = { Text(stringResource(R.string.delete_chat)) },
                        text = {
                            Text(
                                stringResource(
                                    R.string.chat_will_be_deleted,
                                    targetSession?.title ?: stringResource(R.string.this_chat),
                                )
                            )
                        },
                        // Red text, as every other delete in the app confirms.
                        confirmButton = {
                            TextButton(onClick = {
                                confirmTick()
                                viewModel.drawerConfirmDelete()
                            }) {
                                Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { viewModel.drawerHideDelete() }) {
                                Text(stringResource(R.string.cancel))
                            }
                        },
                    )
                }
    }

    val chatBody: @Composable () -> Unit = {
        Scaffold(
            topBar = {
                // The activity is edge-to-edge, and a plain Column does not
                // consume the status bar inset the way the Material TopAppBar
                // this replaced did — without this the chrome draws under the
                // status bar and off the top of the screen.
                //
                // The messages scroll on under the bar (as in Aether): the bar's
                // background fades from near-solid to clear, so text passing
                // beneath it stays faintly visible instead of being cut off.
                val barColor = MaterialTheme.colorScheme.background
                Column(
                    modifier = Modifier
                        .background(
                            Brush.verticalGradient(
                                0.0f to barColor.copy(alpha = 0.98f),
                                0.28f to barColor.copy(alpha = 0.92f),
                                0.58f to barColor.copy(alpha = 0.52f),
                                0.82f to barColor.copy(alpha = 0.18f),
                                1.0f to barColor.copy(alpha = 0f),
                            )
                        )
                        .statusBarsPadding(),
                ) {
                    // Floating chrome instead of a flat Material app bar: circular buttons
                    // anchored to the top corners, with the live agent avatar disc and name
                    // pill dead-center between them (collapses back to the compact status
                    // indicator when avatar size is set to Hidden).
                    val avatarDiscDp = avatarSize.discDp?.dp
                    val isConnectingNow = uiState.connectionState == ChatConnectionState.Connecting ||
                        uiState.connectionState == ChatConnectionState.Reconnecting
                    val isWakingNow = isConnectingNow && uiState.connectingSince > 0L && uiState.messages.isEmpty()
                    val agentMood = com.hermes.android.ui.avatar.rememberAgentMood(
                        isWorking = uiState.isSending || agentActivity != null,
                        isMaking = uiState.isSending && isMakingToolRunning,
                        isWaiting = uiState.pendingApproval != null || hasPendingInteractive || hasRunningSubagent,
                        isWaking = isWakingNow,
                        isConnecting = isConnectingNow,
                        hasError = uiState.errorEvent != null || uiState.connectionState == ChatConnectionState.Failed,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (!wideLayout) {
                            Box(Modifier.align(Alignment.TopStart)) {
                                HxHeaderCircleButton(
                                    icon = HxIcons.MenuShort,
                                    contentDescription = stringResource(R.string.sessions),
                                    onClick = { scope.launch { drawerState.open() } },
                                )
                            }
                        }
                        if (avatarDiscDp != null) {
                            val pillStatus = when {
                                uiState.connectionState == ChatConnectionState.Failed ->
                                    stringResource(R.string.connection_error)
                                uiState.connectionState == ChatConnectionState.Disconnected ->
                                    stringResource(R.string.tap_to_connect)
                                agentMood == com.hermes.android.domain.avatar.AgentMood.WAKING ->
                                    stringResource(R.string.avatar_mood_waking)
                                agentMood == com.hermes.android.domain.avatar.AgentMood.CONNECTING ->
                                    stringResource(R.string.avatar_mood_connecting)
                                agentMood == com.hermes.android.domain.avatar.AgentMood.WAITING ->
                                    stringResource(R.string.avatar_mood_waiting)
                                agentMood == com.hermes.android.domain.avatar.AgentMood.MAKING ->
                                    uiState.thinkingStatus.ifBlank { stringResource(R.string.avatar_mood_making) }
                                uiState.isSending ->
                                    uiState.thinkingStatus.ifBlank { stringResource(R.string.avatar_mood_working) }
                                else -> null
                            }
                            val pillStatusColor = when {
                                uiState.connectionState == ChatConnectionState.Failed ->
                                    MaterialTheme.colorScheme.error
                                agentMood == com.hermes.android.domain.avatar.AgentMood.WAITING ||
                                    agentMood == com.hermes.android.domain.avatar.AgentMood.WAKING ||
                                    agentMood == com.hermes.android.domain.avatar.AgentMood.CONNECTING ->
                                    MaterialTheme.colorScheme.primary
                                else ->
                                    MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Column(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(horizontal = 96.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                com.hermes.android.ui.avatar.AgentAvatarDisc(
                                    state = avatarState,
                                    mood = agentMood,
                                    discSize = avatarDiscDp,
                                    contentDescription = stringResource(R.string.avatar_studio_title),
                                    onClick = onNavigateToAvatarStudio,
                                )
                                if (!pillStatus.isNullOrBlank()) {
                                    com.hermes.android.ui.avatar.AvatarNamePill(
                                        name = null,
                                        statusLine = pillStatus,
                                        statusColor = pillStatusColor,
                                        overlapDisc = true,
                                        onClick = {
                                            if (uiState.connectionState != ChatConnectionState.Connected) {
                                                onNavigateToRuntime()
                                            } else {
                                                showProfiles = true
                                            }
                                        },
                                    )
                                }
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(horizontal = 96.dp)
                                    .clickable { onNavigateToRuntime() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    if (agentActivity != null) {
                                        AgentWorkingIndicator(agentActivity)
                                    } else {
                                        ConnectionIndicator(
                                            state = uiState.connectionState,
                                            connectingSince = uiState.connectingSince,
                                            bootEstimateMs = uiState.bootEstimateMs,
                                        )
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.align(Alignment.TopEnd),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HxHeaderCircleButton(
                                icon = HxIcons.NewChat,
                                contentDescription = stringResource(R.string.new_chat),
                                onClick = {
                                    confirmTick()
                                    viewModel.newConversation()
                                },
                                iconSize = 25.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            // Context and search moved behind ⋮ so the bar keeps
                            // only new chat; nothing the old buttons did is gone.
                            Box {
                                var showOverflow by remember { mutableStateOf(false) }
                                HxHeaderCircleButton(
                                    icon = if (uiState.showSearch) Icons.Default.Close else Icons.Default.MoreVert,
                                    contentDescription = if (uiState.showSearch) stringResource(R.string.close_search) else stringResource(R.string.more),
                                    onClick = {
                                        if (uiState.showSearch) viewModel.toggleSearch() else showOverflow = true
                                    },
                                )
                                DropdownMenu(
                                    expanded = showOverflow,
                                    onDismissRequest = { showOverflow = false },
                                ) {
                                    // A topic's chat starts fresh in place: the topic stays, its chat is filed away.
                                    openTopic?.let { topic ->
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.topic_start_fresh)) },
                                            leadingIcon = { Icon(HxIcons.RotateCcw, contentDescription = null) },
                                            onClick = {
                                                showOverflow = false
                                                topicFreshTarget = topic
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.search_messages)) },
                                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                        onClick = {
                                            showOverflow = false
                                            viewModel.toggleSearch()
                                        },
                                    )
                                    DropdownMenuItem(
                                        // Named as the sheet it opens is titled.
                                        text = { Text(stringResource(R.string.context)) },
                                        leadingIcon = { Icon(Icons.Default.DataUsage, contentDescription = null) },
                                        onClick = {
                                            showOverflow = false
                                            showContext = true
                                        },
                                    )
                                    // Checkpoints, file restore and undo. The sheet has been here
                                    // since July with nothing that opened it, and /rollback is left
                                    // out of the / list because this is where it lives.
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.changes)) },
                                        leadingIcon = { Icon(HxIcons.Undo, contentDescription = null) },
                                        enabled = uiState.activeSessionId != null,
                                        onClick = {
                                            showOverflow = false
                                            showChanges = true
                                        },
                                    )
                                }
                            }
                        }
                    }
                    // Feature #16: Search bar (below TopAppBar)
                    AnimatedVisibility(
                        visible = uiState.showSearch,
                        enter = slideInVertically() + fadeIn(),
                        exit = slideOutVertically() + fadeOut(),
                    ) {
                        OutlinedTextField(
                            value = uiState.searchQuery,
                            onValueChange = { viewModel.updateSearchQuery(it) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            placeholder = { Text(stringResource(R.string.search_messages_2)) },
                            singleLine = true,
                            leadingIcon = {
                                Icon(Icons.Default.Search, contentDescription = null)
                            },
                            trailingIcon = {
                                if (uiState.searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.clear))
                                    }
                                }
                            },
                            shape = RoundedCornerShape(HxRadius.lg),
                        )
                    }
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            // Only the message list runs under the top bar; anything shown above
            // it (banners, the loading skeleton) keeps the bar's space clear.
            val topBarHeight = padding.calculateTopPadding()
            val showsBanner = uiState.connectionState == ChatConnectionState.Failed ||
                uiState.connectionState == ChatConnectionState.Disconnected ||
                uiState.connectionState == ChatConnectionState.Connecting && uiState.messages.isEmpty() ||
                notification != null
            Column(
                modifier = Modifier
                    // The top padding goes to the message list instead, so it runs under the bar.
                    .padding(bottom = padding.calculateBottomPadding())
                    // The navigation bar is in [padding]; without consuming it the
                    // composer's imePadding() added it again on top of the keyboard.
                    .consumeWindowInsets(padding)
                    .fillMaxSize()
                    // On a wide screen the messages and the composer keep a readable
                    // width, centred, instead of lines running across the whole display.
                    .wrapContentWidth(Alignment.CenterHorizontally)
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
            ) {
                if (showsBanner) Spacer(Modifier.height(topBarHeight))
                // Feature #7: Connection error retry banner
                if (uiState.connectionState == ChatConnectionState.Failed ||
                    uiState.connectionState == ChatConnectionState.Disconnected
                ) {
                    ConnectionRetryBanner(
                        state = uiState.connectionState,
                        onRetry = { viewModel.retryConnection() },
                    )
                }

                // Feature #32: Shimmer skeleton when connecting
                if (uiState.connectionState == ChatConnectionState.Connecting && uiState.messages.isEmpty()) {
                    ShimmerSkeleton()
                } else {
                    // Notification banner
                    notification?.let { notif ->
                        Surface(
                            color = when (notif.level) {
                                "error" -> MaterialTheme.colorScheme.errorContainer
                                "warn" -> MaterialTheme.colorScheme.tertiaryContainer
                                "success" -> MaterialTheme.colorScheme.primaryContainer
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            shape = RoundedCornerShape(HxRadius.md),
                        ) {
                            // A notice the server sends with no time limit stays until the
                            // server clears it, so the reader can put it away too.
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = notif.text ?: "",
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                IconButton(onClick = viewModel::dismissNotification) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.close),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Message list
                    val copiedToast = stringResource(R.string.copied)
                    val codeCopiedToast = stringResource(R.string.code_copied)
                    // The list and its scroll-to-bottom button share a box, so the button sits
                    // at the foot of the list, above the composer and with it above the
                    // keyboard. As the Scaffold's FAB it was placed at the screen's foot, on
                    // top of the composer's send button.
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            // HxSpace.screen, the same inset every other screen
                            // uses. The chat had a hand-written 12dp, which is
                            // why its text ran to the edges while the rest of
                            // the app breathed — and a long reply with no margin
                            // reads as a wall rather than as a message.
                            .padding(horizontal = HxSpace.screen),
                        // Tight gap by default; itemsIndexed adds extra top
                        // padding when a message starts a new group (turn),
                        // so the eye reads turn boundaries instead of a flat
                        // evenly-spaced list.
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        // More at the top than the bottom: the first message
                        // sits directly under the top bar and needs clearing
                        // from it, while the composer already brings its own
                        // padding to the bottom edge.
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            // A new question pins to the first row: no extra gap above it,
                            // only the bar's own height.
                            top = if (showsBanner) HxSpace.xl else topBarHeight,
                            bottom = HxSpace.md,
                        ),
                    ) {
                        if (visibleMessages.isEmpty() &&
                            uiState.connectionState == ChatConnectionState.Connected
                        ) {
                            item {
                                if (uiState.searchQuery.isNotBlank()) {
                                    Box(
                                        modifier = Modifier.fillParentMaxSize(),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.no_matching_messages),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                } else {
                                    // A new chat opens empty: no greeting, no suggestions.
                                    EmptyChatBody(Modifier.fillParentMaxSize())
                                }
                            }
                        }
                        val lastAssistantId = visibleMessages.lastOrNull { it is ChatMessage.Assistant }?.id
                        // contentType lets the list reuse a scrolled-off row only for a row of the
                        // same kind (user bubble, reply, tool card…) instead of rebuilding it.
                        itemsIndexed(
                            visibleMessages,
                            key = { _, m -> m.id },
                            contentType = { _, m -> m::class },
                        ) { index, message ->
                            val isLastAssistant = message is ChatMessage.Assistant &&
                                    !message.isStreaming &&
                                    message.id == lastAssistantId
                            // Grouped == previous message is from the same side
                            // (user vs agent). Used to show the agent avatar only
                            // once per run and tighten consecutive bubbles.
                            val prev = visibleMessages.getOrNull(index - 1)
                            val next = visibleMessages.getOrNull(index + 1)
                            val grouped = prev != null &&
                                    (prev is ChatMessage.User) == (message is ChatMessage.User)
                            val isLastInGroup = next == null ||
                                    (next is ChatMessage.User) != (message is ChatMessage.User)

                            // Tool/subagent/request cards should stand apart
                            // from the surrounding prose instead of being glued
                            // to it (they're "objects", not continuous text).
                            val isCard = message is ChatMessage.ToolCall ||
                                    message is ChatMessage.SubagentCard ||
                                    message is ChatMessage.InteractiveRequest
                            val prevIsCard = prev is ChatMessage.ToolCall ||
                                    prev is ChatMessage.SubagentCard ||
                                    prev is ChatMessage.InteractiveRequest
                            val topPad = when {
                                prev == null -> 0.dp
                                !grouped -> 18.dp                 // user <-> agent turn boundary
                                isCard != prevIsCard -> 16.dp     // text <-> card: give the card air
                                isCard && prevIsCard -> 8.dp      // stacked cards: a little gap between them
                                else -> 0.dp                      // continuous prose from one speaker
                            }

                            Box(
                                modifier = Modifier
                                    // New messages fade in; nothing glides. A
                                    // placement spring made every message drift
                                    // to its new spot whenever something above
                                    // it changed height (a thinking line
                                    // settling, a trace folding, older turns
                                    // loading), so the text never felt fixed
                                    // to the page.
                                    // No fade-out: switching chats removes every row
                                    // at once, and the old chat's rows lingered on top
                                    // of the new chat's while they faded.
                                    .animateItem(
                                        fadeInSpec = tween(220),
                                        placementSpec = null,
                                        fadeOutSpec = null,
                                    )
                                    .padding(top = topPad),
                            ) {
                            MessageBubble(
                                message = message,
                                grouped = grouped,
                                isLastInGroup = isLastInGroup,
                                searchQuery = uiState.searchQuery,
                                isLastAssistant = isLastAssistant,
                                isSending = uiState.isSending,
                                onCopyMessage = { text ->
                                    confirmTick()
                                    clipboardManager.setText(AnnotatedString(text))
                                    Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                                },
                                onCopyCode = { code ->
                                    confirmTick()
                                    clipboardManager.setText(AnnotatedString(code))
                                    Toast.makeText(context, codeCopiedToast, Toast.LENGTH_SHORT).show()
                                },
                                traceItems = turnWork[message.id].orEmpty(),
                                thinkingStatus = if (message is ChatMessage.Assistant && message.isStreaming) {
                                    uiState.thinkingStatus
                                } else {
                                    ""
                                },
                                onRetry = { viewModel.retryLastMessage() },
                                onRespondToClarify = viewModel::respondToClarify,
                                onRespondToClarifyBatch = viewModel::respondToClarifyBatch,
                                onSkipClarify = viewModel::skipClarify,
                                onRespondToSudo = viewModel::respondToSudo,
                                onRespondToSecret = viewModel::respondToSecret,
                                onImageClick = { url -> fullscreenImageUrl = url },
                                resolveUrl = viewModel::resolveMediaUrl,
                                onBranch = { viewModel.branchSession() },
                                onDownloadFile = { url, name -> viewModel.downloadFile(url, name) },
                                readPreview = viewModel::readPreviewFile,
                                readServerHtml = viewModel::readServerHtml,
                                resolvePreviewUrl = viewModel::resolvePreviewUrl,
                                previewShareUri = viewModel::previewShareUri,
                                onPreviewSend = viewModel::sendHiddenPrompt,
                                onEditMessage = viewModel::startEditing,
                                onDeleteMessage = { id -> deleteFromMessageId = id },
                                reactionsEnabled = themeModeState?.messageReactions == true,
                                kaomoji = themeModeState?.kaomojiStatus == true,
                                onOpenTraceSheet = traceTurnOf[message.id]?.let { turn -> { openTraceTurn = turn } },
                                onTraceElapsed = { seconds -> traceElapsed[message.id] = seconds },
                                onReact = viewModel::reactToMessage,
                                onOpenSubagent = uiState.activeSessionId?.let { sid ->
                                    { subagentId: String, text: String -> subagents.open(sid, subagentId, text) }
                                },
                            )
                            }
                        }
                        // Trailing spacer so the last user message can be
                        // scrolled to the TOP of the viewport — but ONLY while
                        // the AI is still composing its reply (isSending or
                        // the last message is an Assistant that isStreaming).
                        // Once the reply is done, the spacer collapses to zero
                        // so the user can scroll normally and there's no large
                        // empty gap at the bottom of the conversation.
                        //
                        // Without this spacer (while streaming), the last user
                        // message can't be scrolled to the top — Compose pins
                        // it to the bottom because there's nothing below it to
                        // fill the visible area. With it, the user's question
                        // stays pinned at the top while the AI's reply streams
                        // in below, mirroring the Gemini / ChatGPT mobile UX.
                        val lastMsg = filteredMessages.lastOrNull()
                        val isAwaitingReply = uiState.isSending ||
                            (lastMsg is ChatMessage.Assistant && lastMsg.isStreaming)
                        // Always-present item animating between 600dp and 0 —
                        // conditionally removing it made the whole tail of the
                        // list snap upward the instant a reply finished. Kept
                        // in composition with a stable key so the collapse is
                        // a smooth ease-out instead of a jump cut.
                        item(key = "streaming-tail-spacer") {
                            // One viewport tall — just enough to lift the user
                            // message to the top (a fixed 600dp overshot once the
                            // composer grew). Sized by fillParentMaxHeight at
                            // layout time: reading listState.layoutInfo here made
                            // every scroll frame touch this item and scrolling lag.
                            val spacerFraction by animateFloatAsState(
                                targetValue = if (isAwaitingReply) 1f else 0f,
                                animationSpec = tween(durationMillis = 450),
                                label = "streamingTailSpacer",
                            )
                            Spacer(modifier = Modifier.fillParentMaxHeight(spacerFraction))
                        }
                    }
                    // Feature #4: scroll-to-bottom, in the header buttons' style. Named in full:
                    // inside this Column the ColumnScope overload would be picked, and fail.
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showScrollToBottom,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 12.dp, bottom = 8.dp),
                    ) {
                        HxHeaderCircleButton(
                            icon = Icons.Default.KeyboardArrowDown,
                            contentDescription = stringResource(R.string.scroll_to_bottom),
                            onClick = {
                                scope.launch {
                                    if (visibleMessages.isNotEmpty()) {
                                        listState.scrollToChatEnd(visibleMessages.lastIndex, animate = true)
                                    }
                                }
                            },
                            size = 40.dp,
                        )
                    }
                    }
                }

                // Agent's live task list for the current turn (todos from
                // tool.start / tool.complete), pinned above the input bar.
                // Only while the turn is actually running (agentActivity !=
                // null) — user decision: the plan is execution feedback, not
                // permanent furniture, and the chat must stay uncluttered.
                if (uiState.activeTodos.isNotEmpty() && agentActivity != null) {
                    AgentTodoCard(todos = uiState.activeTodos)
                }

                // Editing a sent message: say so above the composer, with the way out.
                if (uiState.editingMessageId != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = HxSpace.screen, end = 4.dp, top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.editing_message_sending_replaces_it_and),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = viewModel::cancelEditing) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.cancel_edit),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                // Tool approval (approval.request): a card docked above the composer, not
                // a modal, so the chat above stays readable; see ChatApprovalSheet.kt.
                val approvalCard = remember(
                    uiState.pendingApprovals, uiState.activeSessionId, uiState.activeSessionKey, uiState.sessions,
                ) {
                    ApprovalCardModel.of(
                        uiState.pendingApprovals, uiState.activeSessionId, uiState.activeSessionKey, uiState.sessions,
                    )
                }
                approvalCard?.let { card ->
                    // Keyed by request: the next queued one gets a fresh card, not the answered one's scroll.
                    key(card.request.requestId) {
                        ApprovalCard(
                            card = card,
                            onRespond = { choice -> viewModel.respondToApproval(card.request.requestId, choice) },
                        )
                    }
                }

                // Input bar
                InputBar(
                    text = uiState.inputText,
                    isSending = uiState.isSending,
                    isAttaching = uiState.isAttaching,
                    pendingAttachments = uiState.pendingAttachments,
                    slashCommands = slashCommands,
                    onTextChange = viewModel::updateInputText,
                    // Sending puts the keyboard away, so the reply has the screen
                    // to stream into instead of the bottom third of it.
                    onSend = {
                        keyboardController?.hide()
                        focusManager.clearFocus()
                        // A topic keeps its place: /new (or its alias /reset) files its chat away
                        // and a new one takes over, instead of opening an unrelated chat.
                        val command = uiState.inputText.trim().substringBefore(' ').lowercase()
                        val topic = openTopic
                        if (topic != null && (command == "/new" || command == "/reset") && uiState.pendingAttachments.isEmpty()) {
                            viewModel.updateInputText("")
                            topicsViewModel.startFresh(topic, openTopicChatTitle)
                        } else {
                            viewModel.sendMessage()
                        }
                    },
                    onStop = viewModel::stopGeneration,
                    onSteer = viewModel::steerAgent,
                    onQueue = viewModel::queueMessage,
                    queuedSends = uiState.queuedSends,
                    onEditQueued = viewModel::editQueued,
                    onCancelQueued = viewModel::cancelQueued,
                    onAttachFiles = viewModel::attachFromUris,
                    onPasteImages = viewModel::attachPastedImages,
                    newCameraPhotoUri = viewModel::newCameraPhotoUri,
                    onPasteLongText = viewModel::attachPastedText,
                    onRemoveAttachment = viewModel::removeAttachment,
                    activeModel = modelPickerState.activeModel,
                    onModelClick = { showModelSheet = true },
                    controls = ComposerControlsState(
                        approvalMode = uiState.approvalMode,
                        reasoningLevel = uiState.reasoningLevel,
                        contextPercent = uiState.contextPercent,
                        hasActiveSession = uiState.activeSessionId != null,
                        onApprovalModeChange = viewModel::setApprovalMode,
                        onReasoningLevelChange = viewModel::setReasoningLevel,
                        onOpenContext = { showContext = true },
                        onOpenChanges = { showChanges = true },
                        onOpenDesktop = onNavigateToDesktop.takeIf { viewModel.isBuiltInLinux },
                        onOpenSettings = onNavigateToSettings,
                    ),
                    voiceRequest = voiceRequest,
                    onVoiceRequestTaken = { voiceRequest = null },
                )
            }
        }
    }

    if (wideLayout) {
        // A tablet or an unfolded phone: the chat list stays beside the chat.
        PermanentNavigationDrawer(
            drawerContent = {
                PermanentDrawerSheet(
                    modifier = Modifier.fillMaxHeight().width(322.dp),
                    drawerContainerColor = MaterialTheme.colorScheme.surface,
                    drawerContentColor = MaterialTheme.colorScheme.onSurface,
                    content = drawerBody,
                )
            },
            content = chatBody,
        )
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.fillMaxHeight().width(322.dp),
                    drawerContainerColor = MaterialTheme.colorScheme.surface,
                    drawerContentColor = MaterialTheme.colorScheme.onSurface,
                    drawerShape = RoundedCornerShape(topEnd = HxRadius.lg, bottomEnd = HxRadius.lg),
                    content = drawerBody,
                )
            },
            content = chatBody,
        )
    }

    deleteFromMessageId?.let { messageId ->
        HxAlertDialog(
            onDismissRequest = { deleteFromMessageId = null },
            title = { Text(stringResource(R.string.delete_message)) },
            text = {
                Text(
                    stringResource(R.string.this_message_and_everything_after_it),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteFromMessageId = null
                    viewModel.deleteFromMessage(messageId)
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteFromMessageId = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    openTraceTurn?.let { turn ->
        val owner = traceOwners[turn]
        val items = owner?.let { turnWork[it] }.orEmpty()
        if (items.isEmpty()) {
            // Another chat, or search unfolded the turn: nothing left to show.
            LaunchedEffect(turn) { openTraceTurn = null }
        } else {
            val ownerMessage = filteredMessages.firstOrNull { it.id == owner } as? ChatMessage.Assistant
            HxThinkingSheet(
                items = items,
                isComplete = ownerMessage?.isStreaming != true,
                elapsedSeconds = traceElapsed[owner],
                onDismiss = { openTraceTurn = null },
            )
        }
    }

    // Fullscreen image viewer — rendered at ChatScreen level (outside LazyColumn) to avoid BadTokenException
    fullscreenImageUrl?.let { imageUrl ->
        // Every image the replies show, in order, so the viewer can page through them.
        val images = remember(imageUrl) {
            uiState.messages.filterIsInstance<ChatMessage.Assistant>().flatMap { message ->
                parseContentBlocks(message.text).filterIsInstance<ContentBlock.Image>()
                    .map { viewModel.resolveMediaUrl(it.url) }
            }.distinct().let { if (imageUrl in it) it else listOf(imageUrl) }
        }
        Dialog(
            onDismissRequest = { fullscreenImageUrl = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            ImageGallery(
                images = images,
                initialPage = images.indexOf(imageUrl),
                onDismiss = { fullscreenImageUrl = null },
                onSave = { viewModel.downloadFile(it, "") },
            )
        }
    }

    subagentSheet?.let { sheet ->
        SubagentSheet(
            sheet = sheet,
            onSteer = subagents::steer,
            onStop = subagents::stop,
            onDismiss = subagents::close,
        )
    }

    uiState.sideQuestion?.let { sideQuestion ->
        SideQuestionSheet(sideQuestion = sideQuestion, onDismiss = viewModel::closeSideQuestion)
    }

    if (showChanges) {
        uiState.activeSessionId?.let { sid ->
            ChangesSheet(
                sessionId = sid,
                snackbarHostState = snackbarHostState,
                onDismiss = { showChanges = false },
                onTranscriptChanged = viewModel::reloadTranscript,
            )
        }
    }

    if (showContext) {
        uiState.activeSessionId?.let { sid ->
            ContextSheet(
                sessionId = sid,
                snackbarHostState = snackbarHostState,
                onDismiss = { showContext = false },
            )
        }
    }

    ChatModelPicker(
        viewModel = modelPicker,
        chat = uiState,
        showSheet = showModelSheet,
        snackbarHostState = snackbarHostState,
        onReasoningLevelChange = viewModel::setReasoningLevel,
        onDismissSheet = { showModelSheet = false },
    )

    if (showProfiles) {
        ProfilePickerSheet(
            state = profilesState,
            active = activeProfile,
            onSelect = { profile ->
                showProfiles = false
                profilesViewModel.select(profile)
                if (!wideLayout) scope.launch { drawerState.close() }
            },
            onCreate = { name, description, copyCurrent, copyKeys ->
                profilesViewModel.create(name, description, copyCurrent, copyKeys) {
                    showProfiles = false
                    if (!wideLayout) scope.launch { drawerState.close() }
                }
            },
            onEdit = profilesViewModel::openEditor,
            onSave = profilesViewModel::save,
            onDelete = profilesViewModel::delete,
            onSetAvatar = profilesViewModel::setAvatar,
            onCloseEditor = profilesViewModel::closeEditor,
            onClearError = profilesViewModel::clearError,
            onDismiss = {
                profilesViewModel.closeEditor()
                showProfiles = false
            },
        )
    }
}

/**
 * Scrolls to the end of the chat: the foot of the last message at the foot of the list.
 * scrollToItem alone puts the message's top at the top, which for a reply taller than the
 * screen is its first lines. [lastIndex] is the last message, not the spacer after it.
 */
private suspend fun androidx.compose.foundation.lazy.LazyListState.scrollToChatEnd(lastIndex: Int, animate: Boolean) {
    if (lastIndex < 0) return
    // Already on screen: one move to its foot, not a jump to its top first.
    if (layoutInfo.visibleItemsInfo.none { it.index == lastIndex }) {
        if (animate) animateScrollToItem(lastIndex) else scrollToItem(lastIndex)
    }
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == lastIndex } ?: return
    val below = item.offset + item.size - (info.viewportEndOffset - info.afterContentPadding)
    if (below > 0) {
        if (animate) animateScrollBy(below.toFloat()) else scrollBy(below.toFloat())
    }
}
