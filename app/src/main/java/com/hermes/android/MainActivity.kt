package com.hermes.android

import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.dropUnlessResumed
import kotlinx.coroutines.launch
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.hermes.android.ui.i18n.AppLanguageState
import com.hermes.android.ui.i18n.ProvideAppLanguage
import com.hermes.android.ui.theme.Hermes2Theme
import com.hermes.android.ui.theme.ThemeModeState
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @javax.inject.Inject
    lateinit var setupState: com.hermes.android.domain.setup.SetupProgress

    @javax.inject.Inject
    lateinit var runtimeSelection: com.hermes.android.runtime.RuntimeSelection

    /** Where markdown tables remember the column widths a reader dragged to. */
    @javax.inject.Inject
    lateinit var tableColumnWidths: com.hermes.android.domain.markdown.TableColumnWidths

    /** Latest notification tap that reached the running activity (onNewIntent). */
    private val notificationOpen = mutableStateOf<NotificationOpen?>(null)

    /**
     * Text shared into the app, until the chat has taken it. Read from the launch
     * intent on every onCreate and handed to every chat screen created, it pasted
     * itself over the composer again after a rotation or when a chat was opened
     * from Tasks.
     */
    private val pendingShare = mutableStateOf<String?>(null)

    /**
     * The assistant gesture (long-press Home) opened the app, until the chat has
     * taken it: a new chat with voice input started. Same rules as [pendingShare],
     * so a rotation doesn't open yet another chat.
     */
    private val pendingAssist = mutableStateOf<AssistOpen?>(null)

    /** A tap on a Kanban notification, until the nav host has opened the board. */
    private val pendingKanban = mutableStateOf<KanbanOpen?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val permissionsToRequest = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add("android.permission.POST_NOTIFICATIONS")
            }
            if (permissionsToRequest.isNotEmpty()) {
                requestPermissions(permissionsToRequest.toTypedArray(), 1001)
            }
        }

        requestBatteryOptimizationExemption()
        requestTermuxPermissionWhenSelected()

        pendingShare.value = if (savedInstanceState?.getBoolean(KEY_SHARE_TAKEN) == true) null else extractSharedText(intent)
        pendingAssist.value = if (
            savedInstanceState?.getBoolean(KEY_ASSIST_TAKEN, true) == false ||
            (savedInstanceState == null && isFreshAssist(intent))
        ) AssistOpen() else null
        if (savedInstanceState == null && isKanbanTap(intent)) pendingKanban.value = KanbanOpen()
        // Set when the user taps an agent-activity notification ("task done"):
        // opens the app straight into the session the result belongs to.
        val notificationSessionId = intent?.getStringExtra(
            com.hermes.android.service.AgentActivityNotifier.EXTRA_SESSION_ID
        )

        val themeModeState = ThemeModeState(this)
        val appLanguageState = AppLanguageState(this)

        setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                com.hermes.android.ui.component.LocalTableColumnWidths provides tableColumnWidths,
            ) {
                ProvideAppLanguage(appLanguageState.language) {
                    Hermes2Theme(
                        themeMode = themeModeState.mode,
                        colorTheme = themeModeState.colorTheme,
                        warmMode = themeModeState.warmMode,
                        appFont = themeModeState.appFont,
                        fontScalePct = themeModeState.fontScalePct,
                    ) {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = MaterialTheme.colorScheme.background,
                        ) {
                            HermesNavHost(
                                startInSetup = !setupState.isComplete,
                                sharedText = pendingShare.value,
                                onSharedTextTaken = { pendingShare.value = null },
                                notificationSessionId = notificationSessionId,
                                notificationOpen = notificationOpen.value,
                                assistOpen = pendingAssist.value,
                                onAssistTaken = { pendingAssist.value = null },
                                kanbanOpen = pendingKanban.value,
                                onKanbanTaken = { pendingKanban.value = null },
                                themeModeState = themeModeState,
                                appLanguageState = appLanguageState,
                            )
                            // Once after an app update: that version's release notes.
                            com.hermes.android.ui.screen.WhatsNewDialog()
                            // On launch, every few days: a newer build to download and install.
                            // Not during first-run setup, which has enough on screen.
                            if (setupState.isComplete) {
                                com.hermes.android.ui.screen.UpdatePromptDialog()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * A notification tapped while the activity is alive lands here, not in
     * onCreate (the intent is CLEAR_TOP | SINGLE_TOP). Without this the tap only
     * brought back whatever chat was open, never the one the notification is about.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(com.hermes.android.service.AgentActivityNotifier.EXTRA_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { notificationOpen.value = NotificationOpen(it) }
        if (isFreshAssist(intent)) {
            pendingAssist.value = AssistOpen()
        }
        if (isKanbanTap(intent)) pendingKanban.value = KanbanOpen()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHARE_TAKEN, pendingShare.value == null)
        outState.putBoolean(KEY_ASSIST_TAKEN, pendingAssist.value == null)
    }

    override fun onStart() {
        super.onStart()
        // Foreground = the strongest reconnect signal there is. onStartCommand
        // re-runs the connect path; it's a cheap no-op when already connected,
        // and it cuts any pending backoff wait when we're offline. This is also
        // the launch-path fallback: HermesApplication starts the gateway during
        // process init, but declines to when the process came up in the
        // background, and onStart always follows onCreate.
        com.hermes.android.service.HermesGatewayService.start(this)
    }

    /**
     * Termux's RUN_COMMAND permission only matters to the Termux runtime; the built-in Linux
     * runtime never talks to Termux, so ask only while Termux is the selected runtime —
     * including when the user switches to it later.
     */
    private fun requestTermuxPermissionWhenSelected() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        lifecycleScope.launch {
            runtimeSelection.selected.collect { type ->
                if (type == com.hermes.android.runtime.RuntimeType.TERMUX &&
                    checkSelfPermission(TERMUX_RUN_COMMAND) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(TERMUX_RUN_COMMAND), 1002)
                }
            }
        }
    }

    /**
     * Ask, at most once per install, to be exempt from battery optimization.
     *
     * This used to run unconditionally in [onCreate], so a user who declined
     * got the same system dialog thrown in their face on every single app
     * launch, forever, with no way to make it stop short of granting it. That
     * is the kind of nagging that gets an app uninstalled — and it fired before
     * the first frame was even drawn, so a brand-new user's first experience of
     * Hermes was a permission dialog for an app they had not seen yet.
     *
     * Now: asked once, remembered, and never again. The exemption is a
     * nice-to-have for keeping the gateway socket alive in Doze, not a
     * requirement — the reconnect loop and the network callback already recover
     * from being killed.
     */
    @Suppress("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)) return

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return

        prefs.edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, true).apply()
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        // A device with no Settings activity for this action (some ROMs strip
        // it) must not take the whole app down on launch.
        runCatching { startActivity(intent) }
            .onFailure { timber.log.Timber.w(it, "[Main] battery optimization dialog unavailable") }
    }

    /** Reopened from Recents, the old assist intent comes again; that is no new invocation. */
    private fun isKanbanTap(intent: Intent?): Boolean =
        intent?.getBooleanExtra(com.hermes.android.service.HermesNotifications.EXTRA_OPEN_KANBAN, false) == true &&
            ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0)

    private fun isFreshAssist(intent: Intent?): Boolean =
        com.hermes.android.assistant.AssistantLaunch.isAssistIntent(intent) &&
            ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0

    private fun extractSharedText(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            return intent.getStringExtra(Intent.EXTRA_TEXT)
        }
        return null
    }

    private companion object {
        const val PREFS_NAME = "hermes_prefs"
        const val KEY_BATTERY_PROMPT_SHOWN = "battery_prompt_shown"
        const val KEY_SHARE_TAKEN = "share_taken"
        const val KEY_ASSIST_TAKEN = "assist_taken"
        const val TERMUX_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    }
}

/**
 * Navigation graph for the entire app.
 *
 * Routes:
 * - `setup` — first-run setup (runtime, provider, API key, model)
 * - `chat` — main chat screen
 * - `config` — settings & configuration
 * - `platforms` — platform credentials
 * - `analytics` — token and cost statistics, opened from Settings
 * - `webhooks` — webhook routes of the messaging gateway
 * - `plugins` — plugin management
 * - `sessions` — session list & switcher
 * - `skills` — skill management
 * - `cron` — cron job management
 * - `runtime` — runtime setup & status
 */
@Composable
private fun HermesNavHost(
    startInSetup: Boolean = false,
    sharedText: String? = null,
    onSharedTextTaken: () -> Unit = {},
    notificationSessionId: String? = null,
    notificationOpen: NotificationOpen? = null,
    assistOpen: AssistOpen? = null,
    onAssistTaken: () -> Unit = {},
    kanbanOpen: KanbanOpen? = null,
    onKanbanTaken: () -> Unit = {},
    themeModeState: ThemeModeState? = null,
    appLanguageState: AppLanguageState? = null,
) {
    val navController = rememberNavController()

    // Every back arrow is wrapped in dropUnlessResumed: after a pop, the leaving
    // screen stays on top for the page transition and still takes taps. A tap on the
    // chat's hamburger in that window hit Settings' back arrow (same corner) and
    // popped `chat` too, leaving an empty NavHost — a black screen.
    NavHost(
        navController = navController,
        startDestination = if (startInSetup) "setup" else "chat",
        // Navigation's default is a bare 700 ms crossfade, which reads as lag. A short
        // slide of an eighth of the width plus a fade, 300 ms, follows Material's
        // shared-axis page transition; Start/End follow the layout direction, so RTL
        // pages come in from the left.
        enterTransition = {
            slideIntoContainer(SlideDirection.Start, tween(PAGE_MS, easing = FastOutSlowInEasing)) { it / 8 } +
                fadeIn(tween(PAGE_MS))
        },
        exitTransition = {
            slideOutOfContainer(SlideDirection.Start, tween(PAGE_MS, easing = FastOutSlowInEasing)) { it / 8 } +
                fadeOut(tween(PAGE_MS / 2))
        },
        popEnterTransition = {
            slideIntoContainer(SlideDirection.End, tween(PAGE_MS, easing = FastOutSlowInEasing)) { it / 8 } +
                fadeIn(tween(PAGE_MS))
        },
        popExitTransition = {
            slideOutOfContainer(SlideDirection.End, tween(PAGE_MS, easing = FastOutSlowInEasing)) { it / 8 } +
                fadeOut(tween(PAGE_MS / 2))
        },
    ) {
        composable("setup") {
            com.hermes.android.ui.screen.SetupScreen(
                onFinished = {
                    if (!navController.popBackStack("config", inclusive = false)) {
                        navController.navigate("chat") { popUpTo("setup") { inclusive = true } }
                    }
                },
            )
        }

        composable(
            route = "chat?sharedText={sharedText}&resumeSessionId={resumeSessionId}",
            arguments = listOf(
                navArgument("sharedText") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("resumeSessionId") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { backStackEntry ->
            val shared = backStackEntry.arguments?.getString("sharedText") ?: sharedText
            // Route arg (in-app navigation) wins; the notification extra only
            // seeds the initial destination on a cold notification tap.
            val resumeId = backStackEntry.arguments?.getString("resumeSessionId")
                ?: notificationSessionId
            com.hermes.android.ui.screen.ChatScreen(
                onNavigateToSettings = { navController.navigate("config") },
                onNavigateToSessions = { navController.navigate("sessions") },
                onNavigateToRuntime = { navController.navigate("runtime") },
                onNavigateToCron = { navController.navigate("cron") },
                onNavigateToGroups = { navController.navigate("groups") },
                onNavigateToKanban = { navController.navigate("kanban") },
                onNavigateToMedia = { navController.navigate("media") },
                onNavigateToAvatarStudio = { navController.navigate("avatar-studio") },
                onNavigateToDesktop = { navController.navigate("linux/desktop") },
                sharedText = shared,
                onSharedTextTaken = onSharedTextTaken,
                resumeSessionId = resumeId,
                assistOpen = assistOpen,
                onAssistTaken = onAssistTaken,
                themeModeState = themeModeState,
            )
        }

        composable("media") {
            com.hermes.android.ui.screen.MediaScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("avatar-studio") {
            com.hermes.android.ui.avatar.AvatarStudioScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        // One Settings page on its own (Maintenance opens .env keys, config editor, connection log).
        composable(
            "config-page/{section}",
            arguments = listOf(navArgument("section") { type = NavType.StringType }),
        ) { entry ->
            com.hermes.android.ui.screen.ConfigScreen(
                initialPage = entry.arguments?.getString("section"),
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                themeModeState = themeModeState,
                appLanguageState = appLanguageState,
            )
        }

        composable("config") {
            com.hermes.android.ui.screen.ConfigScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onNavigateToPlatforms = { navController.navigate("platforms") },
                onNavigateToAnalytics = { navController.navigate("analytics") },
                onNavigateToPlugins = { navController.navigate("plugins") },
                onNavigateToSkills = { navController.navigate("skills") },
                onNavigateToMcp = { navController.navigate("mcp") },
                onNavigateToCron = { navController.navigate("cron") },
                onNavigateToRuntime = { navController.navigate("runtime") },
                onNavigateToLinux = { navController.navigate("linux") },
                onNavigateToStorage = { navController.navigate("storage") },
                onNavigateToProjects = { navController.navigate("projects") },
                onNavigateToSetup = { navController.navigate("setup") },
                onNavigateToLearning = { navController.navigate("learning") },
                onNavigateToAchievements = { navController.navigate("achievements") },
                onNavigateToVault = { navController.navigate("vault") },
                onNavigateToOps = { navController.navigate("ops") },
                onNavigateToForeignSessions = { navController.navigate("foreign-sessions") },
                onNavigateToNousPortal = { navController.navigate("nous-portal") },
                onNavigateToAvatarStudio = { navController.navigate("avatar-studio") },
                themeModeState = themeModeState,
                appLanguageState = appLanguageState,
            )
        }

        composable("projects") {
            com.hermes.android.ui.screen.ProjectsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSession = { sessionId ->
                    navController.navigate("chat?resumeSessionId=$sessionId") {
                        popUpTo("chat") { inclusive = true }
                    }
                },
                onNewSession = { sessionId ->
                    navController.navigate("chat?resumeSessionId=$sessionId") {
                        popUpTo("chat") { inclusive = true }
                    }
                },
            )
        }

        composable("platforms") {
            com.hermes.android.ui.screen.PlatformsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onNavigateToWebhooks = { navController.navigate("webhooks") },
            )
        }

        composable("analytics") {
            com.hermes.android.ui.screen.AnalyticsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("webhooks") {
            com.hermes.android.ui.screen.WebhooksScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("learning") {
            com.hermes.android.ui.screen.LearningScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("vault") {
            com.hermes.android.ui.screen.VaultScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("achievements") {
            com.hermes.android.ui.screen.AchievementsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("nous-portal") {
            com.hermes.android.ui.screen.NousPortalScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("foreign-sessions") {
            com.hermes.android.ui.screen.ForeignSessionsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSession = { sessionId ->
                    navController.navigate("chat?resumeSessionId=$sessionId") {
                        popUpTo("chat") { inclusive = true }
                    }
                },
            )
        }

        composable("ops") {
            com.hermes.android.ui.screen.OpsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSettingsPage = { navController.navigate("config-page/$it") },
            )
        }

        composable("mcp") {
            com.hermes.android.ui.screen.McpScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("plugins") {
            com.hermes.android.ui.screen.PluginsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("sessions") {
            com.hermes.android.ui.screen.SessionsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onResumeSession = { sessionId ->
                    navController.navigate("chat?resumeSessionId=$sessionId") {
                        popUpTo("chat") { inclusive = true }
                    }
                },
            )
        }

        composable("skills") {
            com.hermes.android.ui.screen.SkillsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("groups") {
            com.hermes.android.ui.screen.GroupsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenGroup = { roomId -> navController.navigate("group/$roomId") },
            )
        }

        composable(
            route = "group/{roomId}",
            arguments = listOf(navArgument("roomId") { type = NavType.StringType }),
        ) {
            com.hermes.android.ui.screen.GroupChatScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("kanban") {
            com.hermes.android.ui.screen.KanbanScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("cron") {
            com.hermes.android.ui.screen.CronScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("linux") {
            com.hermes.android.ui.screen.LinuxToolsScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenTerminal = { navController.navigate("linux/terminal") },
                onOpenDesktop = { navController.navigate("linux/desktop") },
            )
        }

        composable("storage") {
            com.hermes.android.ui.screen.StorageScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSpace = dropUnlessResumed { navController.navigate("storage/space") },
            )
        }

        composable("storage/space") {
            com.hermes.android.ui.screen.StorageSpaceScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("linux/desktop") {
            com.hermes.android.ui.screen.LinuxDesktopScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
                onOpenViewer = { navController.navigate("linux/desktop/viewer") },
            )
        }

        composable("linux/desktop/viewer") {
            com.hermes.android.ui.screen.LinuxDesktopViewerScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("linux/terminal") {
            val tools: com.hermes.android.ui.viewmodel.LinuxToolsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
            com.hermes.android.ui.screen.LinuxTerminalScreen(
                createLaunchSpec = tools::terminalLaunchSpec,
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }

        composable("runtime") {
            com.hermes.android.ui.screen.RuntimeSetupScreen(
                onNavigateBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
    }

    // A notification tapped while the app was already running: open the chat
    // it is about, rebuilt from the server like any other chat switch.
    LaunchedEffect(notificationOpen) {
        val open = notificationOpen ?: return@LaunchedEffect
        if (navController.currentDestination?.route == "setup") return@LaunchedEffect
        navController.navigate("chat?resumeSessionId=${Uri.encode(open.sessionId)}") {
            popUpTo("chat") { inclusive = true }
        }
    }

    // A Kanban notification tapped: open the board (not over the first-run setup).
    LaunchedEffect(kanbanOpen) {
        if (kanbanOpen == null) return@LaunchedEffect
        val route = navController.currentDestination?.route
        if (route != null && route != "setup" && route != "kanban") {
            navController.navigate("kanban") { launchSingleTop = true }
        }
        onKanbanTaken()
    }

    // The assistant gesture while another page is open: back to the chat, which
    // then opens the new chat and the voice input. Dropped during the first-run
    // setup: a voice prompt popping up once it is done would come out of nowhere.
    LaunchedEffect(assistOpen) {
        if (assistOpen == null) return@LaunchedEffect
        val route = navController.currentDestination?.route ?: return@LaunchedEffect
        if (route == "setup") {
            onAssistTaken()
            return@LaunchedEffect
        }
        if (route.startsWith("chat")) return@LaunchedEffect
        navController.navigate("chat") {
            popUpTo("chat") { inclusive = true }
        }
    }
}

/** One assistant invocation; a class, not data, so a second long-press still counts. */
private class AssistOpen

/** One Kanban notification tap; a class, not data, so a second tap still counts. */
private class KanbanOpen

/** One notification tap; a class, not data, so tapping the same chat again still counts. */
private class NotificationOpen(val sessionId: String)

/** Length of a page transition in [HermesNavHost]. */
private const val PAGE_MS = 300
