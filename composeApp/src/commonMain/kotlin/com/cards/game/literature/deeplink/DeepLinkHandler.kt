package com.cards.game.literature.deeplink

import com.cards.game.literature.analytics.Analytics
import com.cards.game.literature.analytics.AnalyticsEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-lifetime holder for a room code that arrived via a deep link (App Link or
 * custom scheme). The platform entry point (e.g. Android MainActivity) parses the
 * incoming intent and calls [submit]; the UI (HomeScreen) observes [pendingRoomCode]
 * and surfaces an invite, then [consume]s it once acted upon.
 *
 * Kept as a singleton object — like [com.cards.game.literature.network.NetworkMonitor] —
 * so the platform layer can set it without a DI lookup.
 */
object DeepLinkHandler {
    // Room codes are 6 chars from the server's alphabet (A–Z minus I/O, 2–9). We accept
    // any 6-char alnum after uppercasing; the server validates the actual code on join.
    private val ROOM_CODE_REGEX = Regex("^[A-Z0-9]{6}$")

    private val _pendingRoomCode = MutableStateFlow<String?>(null)
    val pendingRoomCode: StateFlow<String?> = _pendingRoomCode.asStateFlow()

    /** A screen the app should jump straight to when launched from an external entry point. */
    enum class LaunchDestination { DAILY_PUZZLE, DEMO_GAME }

    private val _pendingDestination = MutableStateFlow<LaunchDestination?>(null)
    val pendingDestination: StateFlow<LaunchDestination?> = _pendingDestination.asStateFlow()

    /**
     * Records that the app was launched with a request to land on a specific screen — e.g. the
     * daily-puzzle reminder notification. The navigation layer observes [pendingDestination] and
     * routes there once composed, then [consumeDestination]s it.
     */
    fun submitDestination(destination: LaunchDestination?) {
        if (destination == null) return
        _pendingDestination.value = destination
    }

    /** Clears the pending destination once the UI has routed the user to it. */
    fun consumeDestination() {
        _pendingDestination.value = null
    }

    /**
     * Records an incoming invite. Accepts either a raw 6-char code or a full deep-link
     * URI string (https App Link or `literature://` scheme); extracts and validates the
     * code, ignoring anything malformed. [source] names the entry point for analytics
     * (see [AnalyticsEvent.InviteOpened]).
     */
    fun submit(raw: String?, source: String) {
        val code = extractRoomCode(raw) ?: return
        Analytics.log(AnalyticsEvent.InviteOpened(source))
        _pendingRoomCode.value = code
    }

    /** Clears the pending invite once the UI has routed the user to it. */
    fun consume() {
        _pendingRoomCode.value = null
    }

    /** A live session snapshot found at startup (web tab refresh) — resume instead of rejoining. */
    class PendingResume(val roomCode: String, val playerId: String, val reconnectToken: String)

    private val _pendingResume = MutableStateFlow<PendingResume?>(null)
    val pendingResume: StateFlow<PendingResume?> = _pendingResume.asStateFlow()

    /** True from resume submission until the session state lands — the UI holds a curtain
     *  over the boot-time navigation hops while this is set (see App). */
    private val _resumeInFlight = MutableStateFlow(false)
    val resumeInFlight: StateFlow<Boolean> = _resumeInFlight.asStateFlow()

    fun submitResume(resume: PendingResume) {
        _pendingResume.value = resume
        _resumeInFlight.value = true
    }

    fun consumeResume() {
        _pendingResume.value = null
    }

    fun finishResume() {
        _resumeInFlight.value = false
    }

    /**
     * Pulls a room code out of a raw string. Handles:
     *  - a bare code: `ABC123`
     *  - https App Link: `https://host/Literature/join.html?room=ABC123`
     *  - custom scheme:  `literature://join?room=ABC123` or `literature://join/ABC123`
     * Returns the uppercased code if it matches [ROOM_CODE_REGEX], else null.
     */
    fun extractRoomCode(raw: String?): String? {
        val input = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null

        // 1) `room=` query parameter, wherever it appears.
        val fromQuery = Regex("[?&]room=([^&#]+)", RegexOption.IGNORE_CASE)
            .find(input)
            ?.groupValues
            ?.get(1)
        // 2) Fallback: the last path segment (strips a trailing extension like .html).
        val lastSegment = input
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')
            .substringAfterLast('/')
            .substringBefore('.')

        val candidate = (fromQuery ?: lastSegment).trim().uppercase()
        return if (ROOM_CODE_REGEX.matches(candidate)) candidate else null
    }

    /**
     * The puzzle number from a share link (`https://literature-game.pages.dev/?puzzle=126`), or
     * null when the URL carries none. The number is informational: the puzzle that opens is
     * today's, since every player gets the same one; it feeds analytics and a future archive.
     */
    fun extractPuzzleNumber(raw: String?): Int? {
        val input = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Regex("[?&]puzzle=(\\d{1,6})(?:[&#]|$)", RegexOption.IGNORE_CASE)
            .find(input)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * Whether the URL asks for the try-it game (`https://literature-game.pages.dev/?demo`): the
     * rules page's "Try it in your browser" button. The flag may carry a value (`?demo=1`) and sit
     * among other parameters; a longer word that merely starts with it does not count.
     */
    fun isDemoLink(raw: String?): Boolean {
        val input = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return Regex("[?&]demo(?:=[^&#]*)?(?:[&#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(input)
    }

    /**
     * Pulls a room code out of a Play Install Referrer string (e.g. `room=ABC123` or
     * `room=ABC123&utm_source=...`). The referrer is a bare query string with no leading
     * `?`, so we prepend one and reuse [extractRoomCode]'s query parsing. Returns null for
     * organic installs (no `room=`) or a malformed code.
     */
    fun extractRoomCodeFromReferrer(referrer: String?): String? =
        extractRoomCode(referrer?.let { "?$it" })
}
