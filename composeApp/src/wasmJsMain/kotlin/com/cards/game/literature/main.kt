package com.cards.game.literature

import androidx.compose.ui.ExperimentalComposeUiApi
import kotlin.js.ExperimentalWasmJsInterop
import androidx.compose.ui.window.ComposeViewport
import com.cards.game.literature.analytics.Analytics
import com.cards.game.literature.analytics.AnalyticsEvent
import com.cards.game.literature.deeplink.DeepLinkHandler
import com.cards.game.literature.deeplink.DemoMode
import com.cards.game.literature.di.appModule
import com.cards.game.literature.network.NetworkMonitor
import androidx.compose.runtime.LaunchedEffect
import com.cards.game.literature.notifications.AppLifecycleObserver
import com.cards.game.literature.notifications.NotificationCoordinator
import com.cards.game.literature.preferences.OnlineSessionBackup
import kotlinx.browser.document
import kotlinx.browser.window
import org.koin.compose.KoinApplication
import org.koin.compose.koinInject

@OptIn(ExperimentalComposeUiApi::class, ExperimentalWasmJsInterop::class)
fun main() {
    AppLifecycleObserver.init()
    NetworkMonitor.startMonitoring()
    // A live session snapshot (tab refresh) beats the ?room= invite still in the URL —
    // unless the URL names a DIFFERENT room: that's an explicit new invite (e.g. a link
    // opened into a tab that inherited sessionStorage) and must win over the old seat.
    val resume = OnlineSessionBackup.load()
    val urlRoom = DeepLinkHandler.extractRoomCode(window.location.href)
    val urlPuzzle = DeepLinkHandler.extractPuzzleNumber(window.location.href)
    val urlDemo = DeepLinkHandler.isDemoLink(window.location.href)
    if (urlPuzzle != null) {
        // A puzzle share link: the visitor came to play this puzzle, ahead of any saved session.
        Analytics.log(AnalyticsEvent.PuzzleLinkOpened(urlPuzzle))
        DeepLinkHandler.submitDestination(DeepLinkHandler.LaunchDestination.DAILY_PUZZLE)
        window.history.replaceState(null, "", window.location.pathname)
    } else if (urlDemo) {
        // The rules page's "Try it in your browser": a stranger sampling the game, ahead of any
        // saved session. DemoMode turns on the get-the-app asks; the destination deals the game.
        DemoMode.start()
        Analytics.log(AnalyticsEvent.DemoOpened)
        DeepLinkHandler.submitDestination(DeepLinkHandler.LaunchDestination.DEMO_GAME)
        window.history.replaceState(null, "", window.location.pathname)
    } else if (resume != null && (urlRoom == null || urlRoom == resume.roomCode)) {
        DeepLinkHandler.submitResume(
            DeepLinkHandler.PendingResume(resume.roomCode, resume.playerId, resume.reconnectToken)
        )
    } else {
        // Invite links carry ?room=CODE — the common parser already understands this shape.
        DeepLinkHandler.submit(window.location.href, source = "web")
        // Consume it from the URL: a refresh would otherwise re-log invite_opened and resurface
        // an invite the player already acted on (and the code would keep riding GA4's page_location).
        if (urlRoom != null) window.history.replaceState(null, "", window.location.pathname)
    }
    ComposeViewport(document.body!!) {
        // Splash stays until the emoji fallback font is registered (see WebFonts.kt).
        WithEmojiFallback {
            WebPageColumn {
                KoinApplication(application = { modules(appModule) }) {
                    // Android starts this in its Application class; the web never started it
                    // at all, so the your-turn cue had nothing driving it. Inside the Koin
                    // scope because that is where the graph exists on this platform; start()
                    // is idempotent.
                    val notifications = koinInject<NotificationCoordinator>()
                    LaunchedEffect(Unit) { notifications.start() }
                    App()
                }
            }
        }
    }
}
