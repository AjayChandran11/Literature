package com.cards.game.literature.analytics

/**
 * Type-safe catalogue of the product-analytics events we report. Modelling each event as a
 * subclass (rather than raw name + bundle calls scattered across call sites) keeps every event
 * name and parameter key defined in exactly one place, so the Firebase console stays consistent
 * and a typo can't silently fork one event into two.
 *
 * Naming follows Firebase's rules: snake_case, <= 40 chars, starts with a letter, and avoids the
 * reserved names / prefixes (firebase_, google_, ga_). Param string values should stay <= 100 chars.
 */
sealed class AnalyticsEvent(
    val name: String,
    val params: Map<String, Any> = emptyMap(),
) {
    /** A match began. [mode] is one of "online", "offline_bots". Online it is logged by EVERY
     *  client on the server's GameStarted message (so it counts games, not host taps) and
     *  [isHost] splits hosts from guests; offline it fires on the deal. */
    class GameStarted(
        mode: String,
        playerCount: Int,
        hasBots: Boolean,
        isHost: Boolean? = null,
    ) : AnalyticsEvent(
        name = "game_started",
        params = buildMap {
            put("mode", mode)
            put("player_count", playerCount)
            put("has_bots", hasBots)
            if (isHost != null) put("is_host", isHost)
        },
    )

    /** A match ended. [mode] mirrors [GameStarted]. [result] is "win", "loss" or "draw"; the older
     *  [won] flag stays for continuity but folded a draw into a loss. */
    class GameFinished(
        mode: String,
        won: Boolean,
        result: String,
        playerCount: Int,
        durationSecs: Long?,
    ) : AnalyticsEvent(
        name = "game_finished",
        params = buildMap {
            put("mode", mode)
            put("won", won)
            put("result", result)
            put("player_count", playerCount)
            if (durationSecs != null) put("duration_secs", durationSecs)
        },
    )

    /** Player quit a match before it ended, from the leave dialog. [mode] mirrors [GameStarted].
     *  Pairs with [GameStarted] minus [GameFinished] to tell abandoned games from dropped ones. */
    class GameLeft(mode: String) : AnalyticsEvent(
        name = "game_left",
        params = mapOf("mode" to mode),
    )

    /** Player tapped Rematch (online host) or Play Again (offline) on the result screen — the
     *  intent to go again, logged before the new game's own [GameStarted]. [mode] mirrors it. */
    class RematchRequested(mode: String) : AnalyticsEvent(
        name = "rematch_requested",
        params = mapOf("mode" to mode),
    )

    /** We asked Play for the in-app review sheet. Play never says whether it showed, so this is
     *  the eligibility count, not the prompt count. [trigger] is "game" or "puzzle". */
    class ReviewRequested(trigger: String) : AnalyticsEvent(
        name = "review_requested",
        params = mapOf("trigger" to trigger),
    )

    /** Player left the intro carousel. [completed] = reached the end; false = tapped Skip.
     *  Top of the first-time funnel — pairs with [TutorialCompleted] and [GameStarted]. */
    class OnboardingFinished(completed: Boolean) : AnalyticsEvent(
        name = "onboarding_finished",
        params = mapOf("completed" to completed),
    )

    /** The first-game coached tutorial ran to completion. */
    data object TutorialCompleted : AnalyticsEvent(name = "tutorial_completed")

    /** The first-game tutorial was skipped at [step] (lower-case TutorialStep name), so the drop-off
     *  point is visible; it used to log as completed. */
    class TutorialSkipped(step: String) : AnalyticsEvent(
        name = "tutorial_skipped",
        params = mapOf("step" to step),
    )

    /** Player shared the end-of-game result card (a growth surface distinct from a room invite). */
    data object ResultShared : AnalyticsEvent(name = "result_shared")

    /** Player shared today's puzzle result (spoiler-free, carries the web puzzle link). [channel]
     *  is "whatsapp", "system" (the OS share sheet) or "copy", mirroring [InviteShared]. */
    class DailyPuzzleShared(solved: Boolean, channel: String) : AnalyticsEvent(
        name = "daily_puzzle_shared",
        params = mapOf("solved" to solved, "channel" to channel),
    )

    /** The web client was opened from a puzzle share link (`?puzzle=N`): the receiving end of
     *  [DailyPuzzleShared], so the share can be measured as a loop rather than a tap. */
    class PuzzleLinkOpened(puzzleNumber: Int) : AnalyticsEvent(
        name = "daily_puzzle_link_opened",
        params = mapOf("puzzle_number" to puzzleNumber),
    )

    /** The web client was opened from the rules page's "Try it in your browser" button (`?demo`):
     *  the top of the try-it funnel, which ends in [GetAppClicked]. */
    data object DemoOpened : AnalyticsEvent(name = "demo_opened")

    /** Player tapped a "Get the app" call to action. [surface] is where: "demo_strip" (the strip
     *  over a try-it game) or "demo_result" (the result screen of one). The rules page logs the
     *  same event with surface "rules_page" straight through gtag, so one event follows a web
     *  visitor all the way to Play. */
    class GetAppClicked(surface: String) : AnalyticsEvent(
        name = "get_app_clicked",
        params = mapOf("surface" to surface),
    )

    /** Player opened the Daily Puzzle screen. */
    data object DailyPuzzleOpened : AnalyticsEvent(name = "daily_puzzle_opened")

    /** Player solved today's puzzle. [kind] mirrors PuzzleKind (e.g. "claim", "locate", "wasted_ask"). */
    class DailyPuzzleSolved(
        kind: String,
        stars: Int,
        firstTry: Boolean,
        streak: Int,
    ) : AnalyticsEvent(
        name = "daily_puzzle_solved",
        params = buildMap {
            put("kind", kind)
            put("stars", stars)
            put("first_try", firstTry)
            put("streak", streak)
        },
    )

    /** Player opened the online lobby — the step above [RoomCreated] in the room funnel. Also
     *  fires on a deep-link arrival, so subtract [InviteOpened] to count players who chose
     *  online themselves. */
    data object LobbyOpened : AnalyticsEvent(name = "lobby_opened")

    /** Player asked to create an online room. Fires on the attempt, not on admission — the drop
     *  to [GameStarted] with mode "online" covers both creates that never landed (a cold server)
     *  and rooms that landed but never filled. */
    class RoomCreated(playerCount: Int, isPublic: Boolean = false) : AnalyticsEvent(
        name = "room_created",
        params = mapOf("player_count" to playerCount, "public" to isPublic),
    )

    /** Player tapped Quick Play and was admitted. [outcome] is "joined" (an existing public table
     *  still waiting to deal) or "created" (none was open, so a new one was opened for them). */
    class QuickPlay(outcome: String) : AnalyticsEvent(
        name = "quick_play",
        params = mapOf("outcome" to outcome),
    )

    /** A guest was admitted to a room — the invite funnel's conversion step, which had no event
     *  before (invite_opened fires on URL parse, long before anyone reaches a room). [source] is
     *  "invite" (deep link / referrer auto-join) or "code" (typed by hand). */
    class RoomJoined(source: String, playerCount: Int, inProgress: Boolean = false) : AnalyticsEvent(
        name = "room_joined",
        params = mapOf("source" to source, "player_count" to playerCount, "in_progress" to inProgress),
    )

    /** Player shared a room-invite link — top of the Phase 2 invite funnel. [surface] e.g.
     *  "waiting_room"; [channel] is "whatsapp" (direct) or "system" (the OS share sheet), so we
     *  can measure the WhatsApp-first lift. */
    class InviteShared(surface: String, channel: String = "system") : AnalyticsEvent(
        name = "invite_shared",
        params = mapOf("surface" to surface, "channel" to channel),
    )

    /** Player shared the app's store link from Settings. Not an [InviteShared]: there is no room
     *  to join, so it can never close the invite loop and must not be counted in it. */
    data object AppShared : AnalyticsEvent(name = "app_shared")

    /** App opened via a room-invite link. [source] is how it arrived: "app_link" (verified https),
     *  "custom_scheme" (literature://), "web" (?room= on the browser build) or "referrer" (Play
     *  install referrer — also logs [InstallReferrerJoin], so filter one or the other). */
    class InviteOpened(source: String) : AnalyticsEvent(
        name = "invite_opened",
        params = mapOf("source" to source),
    )

    /** A fresh install that came through an invite link auto-surfaced its room on first
     *  launch, read from the Play Install Referrer (join.html → Play → install → open). */
    data object InstallReferrerJoin : AnalyticsEvent(name = "install_referrer_join")

    /** An achievement was unlocked (gameplay or puzzle). */
    class AchievementUnlocked(id: String) : AnalyticsEvent(
        name = "achievement_unlocked",
        params = mapOf("achievement_id" to id),
    )
}
