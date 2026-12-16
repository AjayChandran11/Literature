package com.cards.game.literature.deeplink

import com.cards.game.literature.bot.BotDifficulty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The try-it visit: the web client opened from the rules page's "Try it in your browser" button
 * (`?demo`, see [DeepLinkHandler.isDemoLink]). The visitor is a stranger sampling the game, not a
 * friend's invitee, so the UI may ask them to get the app: a strip above every screen and the
 * primary button on the result screen. Nothing is taken away; they can keep playing.
 *
 * Process-lifetime, like [DeepLinkHandler]; only the web entry point starts it, so on Android it
 * is never on.
 */
object DemoMode {
    /** The sample game: the Quick Play table size, against the gentlest bots. */
    const val PLAYER_COUNT = 4
    val DIFFICULTY = BotDifficulty.EASY

    /** A visitor has no saved name yet; the route's own fallback, so the board reads the same. */
    const val DEFAULT_PLAYER_NAME = "Player"

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _stripDismissed = MutableStateFlow(false)
    /** The visitor closed the get-the-app strip; it stays closed for the visit. */
    val stripDismissed: StateFlow<Boolean> = _stripDismissed.asStateFlow()

    fun start() {
        _active.value = true
    }

    fun dismissStrip() {
        _stripDismissed.value = true
    }
}
