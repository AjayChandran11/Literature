package com.cards.game.literature.ui.navigation

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import com.cards.game.literature.isWebPlatform
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import literature.composeapp.generated.resources.Res
import literature.composeapp.generated.resources.button_dismiss
import literature.composeapp.generated.resources.connection_retry
import literature.composeapp.generated.resources.resume_failed_message
import literature.composeapp.generated.resources.resume_failed_title
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.ktor.http.encodeURLPathPart
import androidx.savedstate.read
import com.cards.game.literature.bot.BotDifficulty
import com.cards.game.literature.deeplink.DeepLinkHandler
import com.cards.game.literature.deeplink.DemoMode
import com.cards.game.literature.preferences.SessionStore
import com.cards.game.literature.stats.PuzzleStore
import com.cards.game.literature.stats.currentEpochDay
import com.cards.game.literature.repository.OnlineGameRepository
import com.cards.game.literature.repository.GameRepository
import com.cards.game.literature.preferences.OnlineSessionBackup
import androidx.compose.runtime.saveable.rememberSaveable
import com.cards.game.literature.ui.game.GameBoardScreen
import com.cards.game.literature.ui.home.HomeScreen
import com.cards.game.literature.ui.home.SettingsScreen
import com.cards.game.literature.ui.lobby.LobbyScreen
import com.cards.game.literature.ui.lobby.WaitingRoomScreen
import com.cards.game.literature.preferences.OnboardingPrefs
import com.cards.game.literature.ui.onboarding.OnboardingScreen
import com.cards.game.literature.ui.dailypuzzle.DailyPuzzleScreen
import com.cards.game.literature.ui.result.ResultScreen
import com.cards.game.literature.ui.stats.StatsScreen
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.qualifier.named

object Routes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val GAME = "game/{playerName}/{playerCount}/{difficulty}"
    const val ONLINE_GAME = "online_game"
    // Carries the finished offline game's setup so "Play Again" can re-deal the same
    // configuration directly, without bouncing the player back through the Home dialog.
    const val RESULT = "result/{playerName}/{playerCount}/{difficulty}"
    const val RESULT_ONLINE = "result_online"
    const val LOBBY = "lobby/{playerName}?room={roomCode}"
    const val WAITING_ROOM = "waiting_room/{roomCode}"
    const val STATS = "stats"
    const val DAILY_PUZZLE = "daily_puzzle"
    const val SETTINGS = "settings"

    // The player name is free text and rides in the route path, which Navigation parses as a URI:
    // an unencoded "/", "?" or "#" breaks the match and navigate() throws. Encode here (Navigation
    // decodes path arguments on read), so every builder stays the single place names enter routes.
    fun game(playerName: String, playerCount: Int, difficulty: BotDifficulty = BotDifficulty.MEDIUM) =
        "game/${playerName.encodeURLPathPart()}/$playerCount/${difficulty.name}"
    fun result(playerName: String, playerCount: Int, difficulty: BotDifficulty) =
        "result/${playerName.encodeURLPathPart()}/$playerCount/${difficulty.name}"
    fun lobby(playerName: String) = "lobby/${playerName.encodeURLPathPart()}"
    // Deep-link invite: lands in the lobby with the room code prefilled to auto-join.
    fun lobby(playerName: String, roomCode: String) = "lobby/${playerName.encodeURLPathPart()}?room=$roomCode"
    fun waitingRoom(roomCode: String) = "waiting_room/$roomCode"
}

@Composable
fun AppNavigation() {
    val navController = rememberNavController()
    PlatformNavigationEffects(navController)
    // Decided once: re-reading the preference on every recomposition could swap the graph's root
    // under a live back stack the moment onboarding is marked complete.
    val startDestination = remember { if (OnboardingPrefs.isCompleted()) Routes.HOME else Routes.ONBOARDING }

    // Jump straight to a screen the app was launched into (e.g. the daily-puzzle reminder tap).
    val session = koinInject<SessionStore>()
    val pendingDestination by DeepLinkHandler.pendingDestination.collectAsState()
    LaunchedEffect(pendingDestination) {
        when (pendingDestination) {
            DeepLinkHandler.LaunchDestination.DEMO_GAME -> {
                // The try-it game behind the rules page's button (web only: main.kt is the one
                // submitter). The visitor has just read the rules, so the carousel would only
                // repeat them: mark it done and put Home behind the game, or Home from the
                // result screen would have nowhere to pop to.
                if (!OnboardingPrefs.isCompleted()) {
                    OnboardingPrefs.markCompleted()
                    navController.navigate(Routes.HOME) { popUpTo(Routes.ONBOARDING) { inclusive = true } }
                }
                val name = session.playerName.trim().ifBlank { DemoMode.DEFAULT_PLAYER_NAME }
                navController.navigate(Routes.game(name, DemoMode.PLAYER_COUNT, DemoMode.DIFFICULTY)) {
                    launchSingleTop = true
                }
                DeepLinkHandler.consumeDestination()
            }
            DeepLinkHandler.LaunchDestination.DAILY_PUZZLE -> {
                // Only if past onboarding — otherwise the puzzle would stack on the onboarding flow.
                // Except on the web, where a puzzle link is how a newcomer arrives: they came to
                // play this puzzle, and Back still lands them on the onboarding start.
                if (OnboardingPrefs.isCompleted() || isWebPlatform()) {
                    // The reminder already nudged the player and we're taking them to the puzzle,
                    // so mark the day's ready-hint as shown — no need to badge Home on the way back.
                    PuzzleStore.markReadyHintShown(currentEpochDay())
                    navController.navigate(Routes.DAILY_PUZZLE) { launchSingleTop = true }
                }
                DeepLinkHandler.consumeDestination()
            }
            null -> {}
        }
    }

    // Web tab-refresh rejoin: the platform entry point found a live session snapshot.
    // Reconnect with the saved identity and land back in the room; if the game is already
    // running, WaitingRoomViewModel forwards to the board as soon as gameState arrives.
    // Keyed on Unit, not pendingResume: consumeResume() nulls the flow, and a key change
    // would cancel this effect mid-wait — leaving the curtain up forever.
    val onlineRepository = koinInject<OnlineGameRepository>()
    // Losing the process mid-game restores the navigation stack onto a fresh repository — the
    // singletons live in the process, not the Activity. A saved seat means the server is still
    // holding it, so rejoin under the curtain instead of showing an empty board. Skipped on a
    // configuration change (the repository is still there) and on web, whose entry point
    // submits its own resume before the UI exists.
    LaunchedEffect(Unit) {
        if (onlineRepository.roomCode.isEmpty() &&
            DeepLinkHandler.pendingResume.value == null &&
            !DeepLinkHandler.resumeInFlight.value &&
            DeepLinkHandler.pendingRoomCode.value == null
        ) {
            OnlineSessionBackup.load()?.let { saved ->
                DeepLinkHandler.submitResume(
                    DeepLinkHandler.PendingResume(saved.roomCode, saved.playerId, saved.reconnectToken)
                )
            }
        }
    }

    // A resume that runs out of time is offered again rather than dropped in silence.
    var resumeRetry by remember { mutableStateOf<DeepLinkHandler.PendingResume?>(null) }
    var failedResume by remember { mutableStateOf<DeepLinkHandler.PendingResume?>(null) }
    var resumeAttempt by remember { mutableStateOf(0) }
    LaunchedEffect(resumeAttempt) {
        val resume = resumeRetry ?: DeepLinkHandler.pendingResume.filterNotNull().first()
        DeepLinkHandler.consumeResume()
        try {
            // Wake the server FIRST, still under the curtain. Render's free tier spins down and
            // a cold start takes longer than the whole 15-second budget below, so a resume after
            // any idle period failed on the clock rather than on the seat.
            onlineRepository.warmUp()
            onlineRepository.resumeSession(resume.roomCode, resume.playerId, resume.reconnectToken)
            // Wait (under the curtain, on Home) for the session to say where it is, then land
            // there in ONE hop — routing through the waiting room let it flash for the length
            // of its forward transition on every mid-game resume. A mid-game reconnect delivers
            // GameUpdate before anything else (GameRoom.handleReconnect), a lobby reconnect
            // RoomUpdate; an error or a fatal means the seat is gone — stay on Home.
            val route = withTimeoutOrNull(15_000) {
                merge<String?>(
                    onlineRepository.gameState.filterNotNull().map { Routes.ONLINE_GAME },
                    onlineRepository.roomState.filterNotNull().map { Routes.waitingRoom(resume.roomCode) },
                    onlineRepository.fatalError.filterNotNull().map { null },
                    onlineRepository.errors.map { null },
                ).first()
            }
            if (route != null) {
                val pattern = if (route == Routes.ONLINE_GAME) Routes.ONLINE_GAME else Routes.WAITING_ROOM
                navController.navigate(route) {
                    launchSingleTop = true
                    if (pattern == Routes.ONLINE_GAME) popUpTo(Routes.HOME)
                }
                // Lift only after the destination has fully entered: visibleEntries shrinks
                // back to a single entry once the transition settles.
                withTimeoutOrNull(2_000) {
                    navController.visibleEntries.first { it.singleOrNull()?.destination?.route == pattern }
                }
            } else {
                // Abandoned resume (timeout or rejection): kill the background auto-reconnect
                // too, or it can silently re-seat the player while nothing observes the
                // session from Home — teammates would see them "reconnected" but stalled.
                onlineRepository.disconnect()
                failedResume = resume
                // A restored stack can be sitting on the online board with nothing behind it.
                navController.popBackStack(Routes.HOME, inclusive = false)
            }
        } finally {
            DeepLinkHandler.finishResume()
        }
    }

    // One consistent motion language for the whole app (previously all defaults):
    // forward = slide in from the trailing edge with a fade, back = the reverse.
    // A quarter-width offset keeps it subtle — screens glide, they don't fly.
    failedResume?.let { pending ->
        AlertDialog(
            onDismissRequest = { failedResume = null },
            title = { Text(stringResource(Res.string.resume_failed_title)) },
            text = { Text(stringResource(Res.string.resume_failed_message, pending.roomCode)) },
            confirmButton = {
                TextButton(onClick = {
                    failedResume = null
                    resumeRetry = pending
                    DeepLinkHandler.submitResume(pending)
                    resumeAttempt++
                }) { Text(stringResource(Res.string.connection_retry)) }
            },
            dismissButton = {
                TextButton(onClick = { failedResume = null }) {
                    Text(stringResource(Res.string.button_dismiss))
                }
            }
        )
    }

    NavHost(
        navController = navController,
        startDestination = startDestination,
        enterTransition = {
            slideInHorizontally(tween(300)) { it / 4 } + fadeIn(tween(300))
        },
        exitTransition = {
            slideOutHorizontally(tween(300)) { -it / 4 } + fadeOut(tween(300))
        },
        popEnterTransition = {
            slideInHorizontally(tween(300)) { -it / 4 } + fadeIn(tween(300))
        },
        popExitTransition = {
            slideOutHorizontally(tween(300)) { it / 4 } + fadeOut(tween(300))
        }
    ) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(
                onFinish = {
                    OnboardingPrefs.markCompleted()
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.ONBOARDING) { inclusive = true }
                    }
                }
            )
        }
        composable(Routes.HOME) {
            HomeScreen(
                onStartGame = { playerName, playerCount, difficulty ->
                    navController.navigate(Routes.game(playerName, playerCount, difficulty)) { launchSingleTop = true }
                },
                onPlayOnline = { playerName ->
                    navController.navigate(Routes.lobby(playerName)) { launchSingleTop = true }
                },
                onJoinRoom = { playerName, roomCode ->
                    navController.navigate(Routes.lobby(playerName, roomCode)) { launchSingleTop = true }
                },
                onOpenStats = {
                    navController.navigate(Routes.STATS) { launchSingleTop = true }
                },
                onOpenDailyPuzzle = {
                    navController.navigate(Routes.DAILY_PUZZLE) { launchSingleTop = true }
                },
                onOpenSettings = {
                    navController.navigate(Routes.SETTINGS) { launchSingleTop = true }
                }
            )
        }
        composable(Routes.STATS) {
            StatsScreen(
                onBack = { navController.popBackStack(Routes.HOME, inclusive = false) }
            )
        }
        composable(Routes.DAILY_PUZZLE) {
            DailyPuzzleScreen(
                onBack = { navController.popBackStack(Routes.HOME, inclusive = false) }
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack(Routes.HOME, inclusive = false) }
            )
        }
        composable(
            Routes.GAME,
            // Entering a match gets its own moment: the board scales up out of the
            // setup dialog instead of sliding in like a regular page.
            enterTransition = {
                scaleIn(initialScale = 0.92f, animationSpec = tween(350)) + fadeIn(tween(350))
            },
            // Leaving forward is the finale handoff: the stinger's full-screen wash
            // must dissolve into the result screen — the default sideways slide
            // smears it and reads as a glitch. Quitting home still pops with the
            // default slide (popExitTransition is untouched).
            exitTransition = { fadeOut(tween(350)) }
        ) { backStackEntry ->
            val playerName = backStackEntry.arguments?.read { getStringOrNull("playerName") } ?: "Player"
            val playerCount = backStackEntry.arguments?.read { getStringOrNull("playerCount") }?.toIntOrNull() ?: 6
            val difficulty = backStackEntry.arguments?.read { getStringOrNull("difficulty") }
                ?.let { runCatching { BotDifficulty.valueOf(it) }.getOrNull() }
                ?: BotDifficulty.MEDIUM
            // Process death mid-match: the route is restored but the repository is not, and the
            // board below would quietly deal a brand new hand and present it as the game in
            // progress — a 4-2 lead replaced by a fresh deal, with no message. Compare the game
            // that was running against the one that is: a configuration change matches (or has
            // nothing recorded yet), a lost process cannot.
            val localRepo = koinInject<GameRepository>()
            var lastGameId by rememberSaveable { mutableStateOf("") }
            LaunchedEffect(Unit) {
                if (lastGameId.isNotEmpty() && localRepo.gameState.value?.gameId != lastGameId) {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            }
            LaunchedEffect(Unit) {
                localRepo.gameState.filterNotNull().collect { lastGameId = it.gameId }
            }
            GameBoardScreen(
                playerName = playerName,
                playerCount = playerCount,
                difficulty = difficulty,
                onGameEnd = {
                    navController.navigate(Routes.result(playerName, playerCount, difficulty)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onQuit = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            )
        }
        composable(
            Routes.LOBBY,
            arguments = listOf(
                navArgument("roomCode") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val playerName = backStackEntry.arguments?.read { getStringOrNull("playerName") } ?: "Player"
            val initialRoomCode = backStackEntry.arguments?.read { getStringOrNull("roomCode") }
            LobbyScreen(
                playerName = playerName,
                initialRoomCode = initialRoomCode,
                onNavigateToWaitingRoom = { roomCode ->
                    navController.navigate(Routes.waitingRoom(roomCode)) {
                        popUpTo(Routes.lobby(playerName)) { inclusive = true }
                    }
                },
                onBack = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            )
        }
        composable(Routes.WAITING_ROOM) { backStackEntry ->
            val roomCode = backStackEntry.arguments?.read { getStringOrNull("roomCode") } ?: ""
            WaitingRoomScreen(
                onGameStart = {
                    navController.navigate(Routes.ONLINE_GAME) {
                        popUpTo(Routes.HOME)
                    }
                },
                onLeave = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            )
        }
        composable(
            Routes.ONLINE_GAME,
            // Same "deal into the game" entrance as the offline board, and the same
            // finale-handoff dissolve on the way out (see Routes.GAME).
            enterTransition = {
                scaleIn(initialScale = 0.92f, animationSpec = tween(350)) + fadeIn(tween(350))
            },
            exitTransition = { fadeOut(tween(350)) }
        ) {
            val onlineRepo = koinInject<OnlineGameRepository>()
            OnlineGameScreen(
                onlineRepository = onlineRepo,
                onGameEnd = {
                    navController.navigate(Routes.RESULT_ONLINE) {
                        popUpTo(Routes.HOME)
                    }
                },
                onQuit = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            )
        }
        composable(
            Routes.RESULT,
            // Arrives from under the stinger wash — fade in place, no slide.
            enterTransition = { fadeIn(tween(350)) }
        ) { backStackEntry ->
            val playerName = backStackEntry.arguments?.read { getStringOrNull("playerName") } ?: "Player"
            val playerCount = backStackEntry.arguments?.read { getStringOrNull("playerCount") }?.toIntOrNull() ?: 6
            val difficulty = backStackEntry.arguments?.read { getStringOrNull("difficulty") }
                ?.let { runCatching { BotDifficulty.valueOf(it) }.getOrNull() }
                ?: BotDifficulty.MEDIUM
            ResultScreen(
                onPlayAgain = {
                    // Re-deal a fresh game with the same setup — the player is at peak
                    // "one more" intent, so skip the round-trip through the Home dialog.
                    navController.navigate(Routes.game(playerName, playerCount, difficulty)) {
                        popUpTo(Routes.HOME)
                    }
                },
                onGoHome = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                }
            )
        }
        composable(
            Routes.RESULT_ONLINE,
            // Arrives from under the stinger wash — fade in place, no slide.
            enterTransition = { fadeIn(tween(350)) }
        ) {
            ResultScreen(
                viewModel = koinViewModel(qualifier = named("online")),
                onPlayAgain = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                },
                onGoHome = {
                    navController.popBackStack(Routes.HOME, inclusive = false)
                },
                onRematchNavigate = { roomCode ->
                    navController.navigate(Routes.waitingRoom(roomCode)) {
                        popUpTo(Routes.HOME)
                    }
                }
            )
        }
    }
}
