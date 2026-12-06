package com.cards.game.literature.server

import com.cards.game.literature.bot.BotAction
import com.cards.game.literature.bot.BotDifficulty
import com.cards.game.literature.bot.BotPlayer
import com.cards.game.literature.logic.GameEngine
import com.cards.game.literature.logic.PlayerSetupInfo
import com.cards.game.literature.model.*
import com.cards.game.literature.protocol.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class GameRoom(
    val roomCode: String,
    val targetPlayerCount: Int,
    /** Quick Play may seat strangers here while the room is still waiting to deal. */
    val isPublic: Boolean = false,
    /** Reaches a seat whose socket is gone; [PushSender.None] when the server holds no FCM key. */
    private val pushSender: PushSender = PushSender.None,
) {
    private val log = LoggerFactory.getLogger("GameRoom")
    private val engine = GameEngine()
    private var botPlayer = BotPlayer()
    // How a bot's move is decided. Defaults to the real strategy; overridable so
    // tests can drive deterministic (and instant, or deliberately paused) bot
    // decisions. Called outside the mutex — see executeBotTurns.
    internal var decideBotMove: suspend (GameState, String) -> BotAction =
        { state, botId -> botPlayer.decideMove(state, botId) }
    private val players = ConcurrentHashMap<String, PlayerSession>()
    private val playerTeams = ConcurrentHashMap<String, String>()
    private val mutex = Mutex()
    private var gameState: GameState? = null
    private var hostPlayerId: String? = null
    private var botScope: CoroutineScope? = null
    private var playerIdCounter = 0

    /**
     * Guards seat allocation. Every socket runs on its own event-loop thread and the join path
     * took no lock at all, so two people tapping Join in the same moment — the normal case when
     * a room code lands in a group chat — both read the same [playerIdCounter], both built the
     * same id, and the second write silently replaced the first in [players]. The loser kept an
     * id whose session belonged to someone else: wrong name, wrong reconnect token, and a
     * human count too low for the room to ever fill. The capacity check had the same shape one
     * level up, which let a 6-player room seat a 7th.
     *
     * Everything in the critical section is non-suspending, so a plain monitor is the right
     * tool here; the room's [mutex] guards game state and is held across suspension points.
     */
    private val seatLock = Any()

    private var turnTimeoutJob: Job? = null
    // Epoch-ms deadline for the current player's turn, stamped at every move and sent out with
    // the views. The clock restarts on every move — including a successful ask that keeps the
    // turn — so a client can't derive it, and one that tried drifted into showing a stuck "0s".
    private var turnDeadlineMs: Long? = null
    // Option C: while a correct claim is suspended for the claimer to pick who
    // plays next, this timer auto-resolves to the default target on expiry, and
    // the deadline rides out to clients so they can show a countdown.
    private var passSelectionJob: Job? = null
    private var passSelectionDeadline: Long? = null
    // Guards against more than one executeBotTurns() loop running at once. Set
    // atomically before a loop is launched (see checkNextTurn) and cleared when
    // it exits. See executeBotTurns for why concurrent loops are unsafe.
    private val botTurnActive = AtomicBoolean(false)
    private val disconnectJobs = ConcurrentHashMap<String, Job>()
    private val pendingReclaims = ConcurrentHashMap<String, Boolean>()
    // Tracks the player who gave the current player their turn (via a failed ask)
    private var lastAskerId: String? = null
    // Per-player reaction rate limiting
    private val lastReactionTime = ConcurrentHashMap<String, Long>()
    /** Pre-game housekeeping (the Quick Play countdown); [botScope] only exists once a game runs. */
    private val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var autoStartJob: Job? = null
    /** Whose turn the last move reported, so "your turn" is pushed once per turn, not once per move. */
    private var pushedTurnHolderId: String? = null
    /** When this table will deal itself (epoch ms); null when no countdown runs. */
    var autoStartAtMs: Long? = null
        private set
    /** Set when the clock gave up because nobody was here; the first one back re-arms it with this delay. */
    private var autoStartResumeDelayMs: Long? = null

    var phase: RoomPhase = RoomPhase.WAITING
        private set
    // var: reset on rematch so the 30-min stale-waiting-room cleanup doesn't
    // measure from the room's original creation
    var createdAt: Long = System.currentTimeMillis()
        private set
    /** Creation order, for ranking ties: [createdAt] is only millisecond-precise. */
    val createdSeq: Long = creationCounter.getAndIncrement()
    var finishedAt: Long = 0L
        private set

    // How long the claimer has to pick a pass target before the server auto-picks
    // the default. A var (not const) so tests can shrink it; production uses the
    // companion default.
    internal var passSelectionTimeoutMs: Long = PASS_SELECTION_TIMEOUT_MS
    // Same for the per-turn clock — tests shrink it to prove the timer survives rejected moves.
    internal var turnTimeoutMs: Long = TURN_TIMEOUT_MS
    // And for the reconnect grace window (result-screen host handover test).
    internal var reconnectWindowMs: Long = RECONNECT_WINDOW_MS
    // Waiting-room grace window; shrunk by tests that exercise seat removal.
    internal var waitingWindowMs: Long = WAITING_RECONNECT_WINDOW_MS
    // How long a seat must have been absent before it can be given up.
    internal var evictableAfterMs: Long = EVICTABLE_AFTER_MS
    internal var takeoverAfterMs: Long = TAKEOVER_AFTER_MS

    companion object {
        private const val TURN_TIMEOUT_MS = 60_000L
        private const val PASS_SELECTION_TIMEOUT_MS = 30_000L
        private const val RECONNECT_WINDOW_MS = 2 * 60_000L
        // Grace window for a WAITING-room disconnect. Assembling a group means leaving the
        // app to paste the code into WhatsApp and waiting for replies, and Android kills a
        // backgrounded socket in seconds — at the old 2 minutes, seats were being removed out
        // from under people who were still very much coming (a real 6-player room issued SEVEN
        // seats in 13 minutes and never started). Held seats no longer block anyone either:
        // a full room evicts the longest-absent seat for someone who is here (see evictLongestAbsentSeat).
        private const val WAITING_RECONNECT_WINDOW_MS = 5 * 60_000L
        private const val REACTION_RATE_LIMIT_MS = 2_000L
        private const val ABANDON_GRACE_MS = 60_000L
        // A seat is only given up to an arriving player once its owner has been away this long.
        // Without it, two players on a flaky network in a full room could take turns evicting
        // each other; a momentary drop now keeps your seat outright.
        private const val EVICTABLE_AFTER_MS = 60_000L
        /** A held seat at a running table may be given to a newcomer after this long away. */
        private const val TAKEOVER_AFTER_MS = 10 * 60_000L
        /** An FCM token is a couple of hundred characters; this is only a sanity ceiling. */
        private const val PUSH_TOKEN_MAX = 4096
        // How many consecutive rejected bot moves to tolerate before giving up the
        // turn. A bot with cards always has a legal move, so this should never be
        // hit; it's a backstop so a wedged decision can never spin forever.
        private const val MAX_BOT_MOVE_FAILURES = 3
        private val secureRandom = java.security.SecureRandom()
        private val creationCounter = java.util.concurrent.atomic.AtomicLong()

        /** 128-bit random hex token — proof of identity for reconnects. */
        private fun generateReconnectToken(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    fun addPlayer(name: String, isHost: Boolean = false): String = synchronized(seatLock) {
        val playerId = "player_${playerIdCounter++}"
        val session = PlayerSession(
            playerId = playerId,
            playerName = name,
            session = null,
            reconnectToken = generateReconnectToken()
        )
        players[playerId] = session
        playerTeams[playerId] = if (playerTeams.size % 2 == 0) "team_1" else "team_2"
        // Become host when explicitly created as host, OR when the room currently has
        // no valid host — e.g. an orphaned room whose previous host was removed after a
        // disconnect grace timeout, that someone now re-joins via the old code. Without
        // this, the joiner would be stuck behind a stale hostPlayerId ("waiting for host").
        val currentHost = hostPlayerId
        if (isHost || currentHost == null || !players.containsKey(currentHost)) {
            hostPlayerId = playerId
        }
        return@synchronized playerId
    }

    /** What happened when someone asked for a seat. */
    sealed class SeatResult {
        /** [reclaimed] is true when they got their own held seat back rather than a new one. */
        data class Seated(val playerId: String, val reclaimed: Boolean) : SeatResult()
        data object RoomFull : SeatResult()
        data object NotWaiting : SeatResult()
        /** A running table with no seat a newcomer may take (every bot seat is on hold). */
        data object NoSeat : SeatResult()
    }

    /**
     * A seat at a RUNNING table for someone arriving by code or invite link. Only a seat a bot
     * has played from the deal, or one whose human has been gone past [takeoverAfterMs], is
     * given away: a seat on hold is its owner's. Prefers the team with fewer people present.
     * Seat bookkeeping only; [completeSeatInGame] does the game-state part under the mutex.
     */
    fun claimSeatInGame(name: String, now: Long = System.currentTimeMillis()): SeatResult = synchronized(seatLock) {
        if (phase != RoomPhase.IN_PROGRESS) return@synchronized SeatResult.NotWaiting
        val state = gameState ?: return@synchronized SeatResult.NotWaiting
        val candidates = state.players.filter { seat ->
            seat.isBot && (players[seat.id]?.let { held ->
                !held.isConnected && now - held.lastSeen >= takeoverAfterMs
            } ?: true)
        }
        if (candidates.isEmpty()) return@synchronized SeatResult.NoSeat
        val presentByTeam = players.values.filter { it.isConnected }
            .groupingBy { playerTeams[it.playerId] ?: "team_1" }.eachCount()
        val seat = candidates.minByOrNull { presentByTeam[it.teamId] ?: 0 }!!
        if (players.remove(seat.id) != null) {
            // The previous owner was gone past the hold; their Reconnect now gets "Player not
            // found in room", which the app shows as "your seat was taken".
            disconnectJobs.remove(seat.id)?.cancel()
            pendingReclaims.remove(seat.id)
        }
        players[seat.id] = PlayerSession(
            playerId = seat.id,
            playerName = name,
            session = null,
            reconnectToken = generateReconnectToken()
        )
        playerTeams[seat.id] = seat.teamId
        SeatResult.Seated(seat.id, reclaimed = false)
    }

    /**
     * Second half of a takeover, once the socket is wired: the seat takes the newcomer's name
     * and becomes human, the newcomer gets the board, and the table hears who arrived. If the
     * seat is on turn right now the bot loop may be mid-decision for it, so the turn boundary
     * hands it over instead (the same path a reconnecting player takes).
     */
    suspend fun completeSeatInGame(seatId: String) {
        val session = players[seatId] ?: return
        var replacedName = ""
        mutex.withLock {
            val state = gameState ?: return
            val seat = state.getPlayer(seatId) ?: return
            replacedName = seat.name
            val onTurn = state.currentPlayer.id == seatId
            gameState = state.copy(players = state.players.map {
                if (it.id == seatId) it.copy(name = session.playerName, isBot = onTurn) else it
            })
            if (onTurn) pendingReclaims[seatId] = true
            log.info("[{}] {} took over a seat at the running table", roomCode, seatId)
            val view = gameState!!.toPlayerView(seatId, getConnectionStatus(), getDisconnectDeadlines(), passSelectionDeadline, turnDeadlineMs)
            session.send(ServerMessage.GameUpdate(view))
        }
        broadcastEvents(listOf(GameEvent.PlayerJoined(seatId, session.playerName, replacedName)))
        broadcastGameViews()
        broadcastRoomUpdate()
        notifyArrival(seatId)
    }

    /**
     * Quick Play: deal in [delayMs] unless someone starts the game first, so the next Quick
     * Player still has a table to find. Declines if everyone has left by then; a table nobody is
     * at is not offered to anyone (see RoomManager.openPublicTables), so no one inherits it.
     */
    fun scheduleAutoStart(delayMs: Long) {
        autoStartJob?.cancel()
        autoStartAtMs = System.currentTimeMillis() + delayMs
        autoStartResumeDelayMs = null
        autoStartJob = roomScope.launch {
            delay(delayMs)
            autoStartJob = null
            if (phase != RoomPhase.WAITING || closed) {
                autoStartAtMs = null
                return@launch
            }
            if (players.values.none { it.isConnected }) {
                autoStartAtMs = null
                autoStartResumeDelayMs = delayMs // handleReconnect starts it again for whoever comes back
                log.info("[{}] Auto-start skipped: nobody left at the table", roomCode)
                return@launch
            }
            if (startGame(fillWithBots = true) || phase != RoomPhase.WAITING) return@launch
            // With bots to fill the gaps only uneven teams can refuse a deal (three people on one
            // side of a four-seat table), and the host's own Start fails the same way. Say so and
            // keep the clock running: a public table must never sit with no countdown.
            log.info("[{}] Auto-start declined; trying again in {} ms", roomCode, delayMs)
            scheduleAutoStart(delayMs)
            players.values.filter { it.isConnected }.forEach {
                it.send(ServerMessage.Error("Both teams must have the same number of players"))
            }
            broadcastRoomUpdate()
        }
    }

    /**
     * The whole join decision — still waiting? own seat to reclaim? room full? evict? new seat? —
     * as ONE atomic step. Split across the handler as separate calls it was a check-then-act
     * race: see [seatLock].
     *
     * [reclaimByName] is for arrivals by room code, where the code is the secret and a held seat
     * under the same name is its owner coming back. Quick Play passes false: on a public table a
     * stranger who happens to share the name would otherwise be handed the seat AND its reconnect
     * token, and the owner's own Reconnect then bound a second socket to the same seat.
     */
    fun trySeat(name: String, reclaimByName: Boolean = true): SeatResult = synchronized(seatLock) {
        if (phase != RoomPhase.WAITING) return@synchronized SeatResult.NotWaiting

        if (reclaimByName) findSeatToReclaim(name)?.let { held ->
            reclaimSeat(held)
            return@synchronized SeatResult.Seated(held, reclaimed = true)
        }

        if (getHumanPlayerCount() >= targetPlayerCount && !evictLongestAbsentSeat()) {
            return@synchronized SeatResult.RoomFull
        }

        SeatResult.Seated(addPlayer(name), reclaimed = false)
    }

    fun switchTeam(playerId: String) {
        val current = playerTeams[playerId] ?: return
        playerTeams[playerId] = if (current == "team_1") "team_2" else "team_1"
    }

    fun getPlayerSession(playerId: String): PlayerSession? = players[playerId]

    /** Test visibility: lets server tests drive a real game to completion. */
    internal val currentPlayerId: String? get() = gameState?.currentPlayer?.id

    /** Test visibility: the in-flight Option C pass selection, if any. */
    internal val pendingPassForTest: PendingPass? get() = gameState?.pendingPass

    /**
     * Test visibility: seats queued to be handed back from a bot at their next turn. Copied by
     * iteration, not toSet(): the bot thread may empty the map between toSet()'s size check and
     * its first(), which threw NoSuchElementException once on CI.
     */
    internal val pendingReclaimIdsForTest: Set<String> get() = HashSet(pendingReclaims.keys)

    /** Test hook: arm the current player's turn clock as checkNextTurn() would. */
    internal fun startTurnTimerForTest() = startTurnTimer()

    /** Test visibility: the deadline currently being sent to clients. */
    internal val turnDeadlineForTest: Long? get() = turnDeadlineMs

    /** Test visibility: whether [playerId]'s seat is currently played by a bot. */
    internal fun isBotSeatForTest(playerId: String): Boolean? = gameState?.getPlayer(playerId)?.isBot

    /** A room accepts a JoinRoom only while waiting, and only if a seat is free or can be
     *  freed. Joining a running game used to be accepted and seated the newcomer on a board
     *  with no hand and no turn. */
    fun isJoinable(): Boolean = phase == RoomPhase.WAITING &&
        (getHumanPlayerCount() < targetPlayerCount || evictableSeats().isNotEmpty())

    /** Disconnected seats in this waiting room, longest-absent first. */
    private fun absentSeats(): List<PlayerSession> =
        players.values.filter { !it.isConnected }.sortedBy { it.lastSeen }

    /** Absent seats that may be given up for an arriving player (see EVICTABLE_AFTER_MS). */
    private fun evictableSeats(now: Long = System.currentTimeMillis()): List<PlayerSession> =
        absentSeats().filter { now - it.lastSeen >= evictableAfterMs }

    /**
     * The seat this returning player should get back, if it is still here: a disconnected seat
     * under the same name, most recently seen first. Rejoining used to always mint a NEW seat,
     * so a player who stepped away came back as a stranger on a possibly different team while
     * their old seat sat there looking occupied.
     *
     * Only ever consulted in the WAITING phase (JoinRoom is refused after that), where a seat
     * holds no cards — so handing it back to whoever knows the room code and the name gives
     * away nothing that joining as a new player wouldn't.
     */
    fun findSeatToReclaim(name: String): String? {
        if (phase != RoomPhase.WAITING) return null
        val wanted = name.trim()
        return absentSeats()
            .filter { it.playerName.trim().equals(wanted, ignoreCase = true) }
            .maxByOrNull { it.lastSeen }
            ?.playerId
    }

    /** Hands a held seat back to its owner: cancels its pending removal and keeps its team. */
    fun reclaimSeat(playerId: String) {
        val session = players[playerId] ?: return
        disconnectJobs.remove(playerId)?.cancel()
        session.disconnectDeadline = null
        session.isConnected = true
        session.lastSeen = System.currentTimeMillis()
        log.info("[{}] {} reclaimed their seat", roomCode, playerId)
    }

    /**
     * Frees a seat for someone who is actually here by dropping the longest-absent player.
     * Only used when the room is otherwise full: holding seats for five minutes must never
     * leave a friend who is trying to join staring at "Room is full".
     */
    fun evictLongestAbsentSeat(): Boolean {
        val victim = evictableSeats().firstOrNull() ?: return false
        disconnectJobs.remove(victim.playerId)?.cancel()
        removePlayer(victim.playerId)
        log.info("[{}] Freed '{}' ({})'s held seat for an arriving player",
            roomCode, victim.playerName, victim.playerId)
        return true
    }

    /** Test hook: install a running game with [state] so claim/turn/Option C
     *  orchestration can be exercised without relying on a random deal. Players
     *  must already have been added via [addPlayer]. */
    internal fun installRunningGameForTest(state: GameState) {
        gameState = state
        phase = RoomPhase.IN_PROGRESS
        if (botScope == null) botScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        state.teams.forEach { team -> team.playerIds.forEach { playerTeams[it] = team.id } }
    }

    fun getHumanPlayerCount(): Int = players.size

    /** Seats with someone actually on the other end right now (held seats excluded). */
    fun connectedPlayerCount(): Int = players.values.count { it.isConnected }

    fun isHost(playerId: String): Boolean = playerId == hostPlayerId

    fun allDisconnected(): Boolean = players.values.all { !it.isConnected }

    /**
     * True when the room can be safely cleaned up because nobody is connected
     * AND no disconnected player is still within their reconnect window.
     * Without the deadline check, a simultaneous disconnect (e.g. shared WiFi
     * blip) would delete the room while players were promised 2 minutes to
     * return, sending them to "Room not found".
     */
    fun isAbandoned(now: Long = System.currentTimeMillis()): Boolean {
        if (players.values.any { it.isConnected }) return false
        // Keep the room alive until the latest reconnect deadline (plus a small
        // grace buffer so a reconnect racing the cleanup tick doesn't lose).
        val latestDeadline = players.values.mapNotNull { it.disconnectDeadline }.maxOrNull()
        if (latestDeadline != null && now < latestDeadline + ABANDON_GRACE_MS) return false
        return true
    }

    fun getConnectionStatus(): Map<String, Boolean> {
        return players.mapValues { (_, session) -> session.isConnected }
    }

    private fun getDisconnectDeadlines(): Map<String, Long?> {
        return players.mapValues { (_, session) -> session.disconnectDeadline }
            .filterValues { it != null }
    }

    fun toRoomState(): RoomState {
        val roomPlayers = players.values.map { session ->
            val teamId = playerTeams[session.playerId] ?: "team_1"
            RoomPlayerInfo(
                id = session.playerId,
                name = session.playerName,
                teamId = teamId,
                isBot = false,
                isConnected = session.isConnected,
                isHost = session.playerId == hostPlayerId
            )
        }
        return RoomState(
            roomCode = roomCode,
            phase = phase,
            players = roomPlayers,
            hostPlayerId = hostPlayerId ?: "",
            targetPlayerCount = targetPlayerCount,
            isPublic = isPublic,
            autoStartInMs = autoStartAtMs?.let { (it - System.currentTimeMillis()).coerceAtLeast(0L) },
        )
    }

    suspend fun startGame(fillWithBots: Boolean, botDifficultyName: String = "MEDIUM"): Boolean {
        val difficulty = runCatching { BotDifficulty.valueOf(botDifficultyName) }.getOrDefault(BotDifficulty.MEDIUM)

        // Seat snapshot, team check and the flip to IN_PROGRESS are one step under seatLock,
        // the lock trySeat checks the phase under. Between them as plain statements, a join
        // (a code, or a Quick Play racing the countdown) was seated in the room but not in the
        // game: a name on the roster with no hand and no turn.
        val humanPlayers = synchronized(seatLock) {
            if (phase != RoomPhase.WAITING) return false

            val humans = players.values.toList()
            val setupPlayers = mutableListOf<PlayerSetupInfo>()

            // Use stored team assignments chosen in the waiting room. A seat whose owner is
            // disconnected right now (kept through a Rematch grace window, or mid-drop) starts as
            // a bot under their name so nobody waits on them; handleReconnect queues the seat to
            // be handed back at their next turn, exactly like a mid-game bot replacement.
            humans.forEachIndexed { index, session ->
                val teamId = playerTeams[session.playerId] ?: if (index % 2 == 0) "team_1" else "team_2"
                setupPlayers.add(
                    PlayerSetupInfo(
                        id = session.playerId,
                        name = session.playerName,
                        teamId = teamId,
                        isBot = !session.isConnected
                    )
                )
            }

            // Fill remaining slots with bots, always adding to the smaller team to balance
            if (fillWithBots) {
                val botNames = listOf("Alice", "Bob", "Charlie", "Diana", "Eve", "Frank", "Grace")
                var botIndex = 0
                while (setupPlayers.size < targetPlayerCount) {
                    val t1Count = setupPlayers.count { it.teamId == "team_1" }
                    val t2Count = setupPlayers.count { it.teamId == "team_2" }
                    val teamId = if (t1Count <= t2Count) "team_1" else "team_2"
                    setupPlayers.add(
                        PlayerSetupInfo(
                            id = "bot_$botIndex",
                            name = botNames.getOrElse(botIndex) { "Bot ${botIndex + 1}" },
                            teamId = teamId,
                            isBot = true
                        )
                    )
                    botIndex++
                }
            } else if (humans.size < targetPlayerCount) {
                return false // Not enough players
            }

            // Literature needs two equal teams. The waiting room already blocks an uneven start on
            // the client; this keeps a stale or custom client from starting 3v1 (or 4v0, which the
            // engine ends on the first move because an empty team counts as "all out of cards").
            val t1 = setupPlayers.count { it.teamId == "team_1" }
            val t2 = setupPlayers.count { it.teamId == "team_2" }
            if (t1 != t2) {
                log.info("[{}] Refusing to start with unequal teams ({} v {})", roomCode, t1, t2)
                return false
            }

            // Only a deal that is going ahead stops the clock: a refused start used to cancel the
            // Quick Play countdown too, leaving the table waiting on nothing.
            autoStartJob?.cancel()
            autoStartJob = null
            autoStartAtMs = null
            autoStartResumeDelayMs = null
            botPlayer = BotPlayer(difficulty = difficulty)

            val gameId = "game_${roomCode}_${System.currentTimeMillis()}"
            gameState = engine.createMultiplayerGame(gameId, setupPlayers)
            phase = RoomPhase.IN_PROGRESS
            humans
        }

        botScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        botTurnActive.set(false) // fresh scope → no loop can be running yet
        pushedTurnHolderId = null
        val seatedHumans = humanPlayers.count { it.isConnected }
        log.info("[{}] Game started with {} players ({} human, {} bots)",
            roomCode, targetPlayerCount, seatedHumans, targetPlayerCount - seatedHumans)
        // Their waiting-room removal no longer applies; the seat is a bot until they return.
        val absent = humanPlayers.filter { !it.isConnected }
        absent.forEach { disconnectJobs.remove(it.playerId)?.cancel() }

        // Send game started to all connected players
        broadcastAfterMove()
        // Say so in the game log: otherwise a human name plays at bot pace from move one and
        // nobody at the table knows why. Same event a mid-game replacement broadcasts.
        broadcastEvents(absent.map { GameEvent.PlayerReplacedByBot(it.playerId, it.playerName) })
        // Anyone who sat down and then switched away — the host pasting the code into WhatsApp,
        // a Quick Player waiting out the minute — hears that the deal happened; their seat plays
        // as a bot until they tap back in.
        absent.forEach { pushIfAway(it, PushType.GAME_STARTED) }

        // Start turn management
        checkNextTurn()

        return true
    }

    suspend fun processAsk(playerId: String, targetId: String, cards: List<Card>) {
        var progressed = false
        try {
            mutex.withLock {
                var state = gameState ?: return
                if (state.phase != GamePhase.IN_PROGRESS) return
                if (state.pendingPass != null) return // no moves while a pass is being chosen
                if (state.currentPlayer.id != playerId) {
                    // A late tap racing the server's own skip, or a stale client. Tell the
                    // sender — and leave the ACTIVE player's clock alone.
                    players[playerId]?.send(ServerMessage.Error("It's not your turn"))
                    return
                }
                // An ask for nothing is not a move: the loop below would iterate zero times and
                // the player would be left waiting on a message that silently did nothing. Say so
                // instead. (It costs no turn time either way — the deadline is stamped, so the
                // re-arm in the finally returns to the same instant rather than a fresh minute.)
                if (cards.isEmpty()) {
                    players[playerId]?.send(ServerMessage.Error("Ask at least one card"))
                    return
                }
                // Only now is this the current player's own move, so their clock stops.
                // Cancelling before the guards killed the timer for every off-turn or
                // rejected message, and nothing re-armed it: the table sat frozen.
                turnTimeoutJob?.cancel()
                progressed = true

                val batchId = System.currentTimeMillis().toString()
                for (card in cards) {
                    if (state.phase != GamePhase.IN_PROGRESS) break
                    if (state.currentPlayer.id != playerId) break

                    val result = engine.processAsk(state, playerId, targetId, card, batchId)
                    state = result.newState
                    gameState = state

                    broadcastAfterMove()
                    broadcastEvents(result.events)
                }
                // A successful ask can end the game by emptying the other team.
                markFinishedIfNeeded(state)

                // If the turn moved to a different player (failed ask), the asker
                // becomes the "previous player" for timeout fallback
                if (state.currentPlayer.id != playerId) {
                    lastAskerId = playerId
                }
            }
        } finally {
            // Re-arm the turn (or start the bot loop) even when the engine rejected a card
            // and threw — otherwise the cancelled clock never comes back.
            if (progressed) checkNextTurn()
        }
    }

    suspend fun processClaim(playerId: String, declaration: ClaimDeclaration) {
        var suspendedForSelection = false
        var progressed = false
        try {
            mutex.withLock {
                val state = gameState ?: return
                if (state.phase != GamePhase.IN_PROGRESS) return
                if (state.pendingPass != null) return // a selection is already in flight
                if (state.currentPlayer.id != playerId) {
                    players[playerId]?.send(ServerMessage.Error("It's not your turn"))
                    return
                }
                turnTimeoutJob?.cancel() // see processAsk: only after the guards
                progressed = true

                // Option C: offer the pick only to a claimer whose client can render
                // it and reply with SelectPassTarget (protocol v3+). Bots claim via
                // executeBotTurns (flag off) and legacy clients fall through to the
                // deterministic auto-pass, both unchanged.
                val claimerSupportsOptionC = (players[playerId]?.protocolVersion ?: 1) >= 3
                val result = engine.processClaim(state, declaration, pauseForPassSelection = claimerSupportsOptionC)
                gameState = result.newState
                markFinishedIfNeeded(result.newState)

                // After a claim, there's no meaningful "previous asker" context
                lastAskerId = null

                if (result.newState.pendingPass != null) {
                    suspendedForSelection = true
                    startPassSelectionTimer() // sets the deadline read by broadcastGameViews
                }

                broadcastAfterMove()
                broadcastEvents(result.events)
            }
        } finally {
            // When suspended, the pass-selection timer drives progress — the turn
            // isn't handed out until the claimer picks (or the timer fires).
            if (progressed && !suspendedForSelection) checkNextTurn()
        }
    }

    /**
     * Flips the room to FINISHED the moment the engine ends the game — from ANY move path.
     * The ask path never did this, so a game that ended by emptying the other team left the
     * room IN_PROGRESS: Rematch was refused ("Cannot rematch right now"), result-screen leavers
     * got 2-minute bot replacements, and the finish was never logged.
     */
    private fun markFinishedIfNeeded(state: GameState) {
        if (state.phase != GamePhase.FINISHED || phase == RoomPhase.FINISHED) return
        phase = RoomPhase.FINISHED
        finishedAt = System.currentTimeMillis()
        turnTimeoutJob?.cancel()
        lastAskerId = null
        val t1 = state.teams.firstOrNull()
        val t2 = state.teams.getOrNull(1)
        log.info("[{}] Game finished — {} {} : {} {}",
            roomCode,
            t1?.name ?: "Team1", t1?.score ?: 0,
            t2?.score ?: 0, t2?.name ?: "Team2")

        // Whoever is away hears how it ended; anyone connected is looking at it. A draw has no
        // side to tell it from, so the result screen says that one.
        val winnerId = when {
            (t1?.score ?: 0) > (t2?.score ?: 0) -> t1?.id
            (t2?.score ?: 0) > (t1?.score ?: 0) -> t2?.id
            else -> null
        }
        if (winnerId != null) players.values.forEach { seat ->
            val result = if (state.getPlayer(seat.playerId)?.teamId == winnerId) PushMessage.RESULT_WON else PushMessage.RESULT_LOST
            pushIfAway(seat, PushType.GAME_OVER, mapOf(PushMessage.KEY_RESULT to result))
        }
    }

    /** Entry for ClientMessage.SelectPassTarget: only the claimer may choose,
     *  and only while a pass is actually pending. */
    suspend fun selectPassTarget(playerId: String, selectedPlayerId: String) {
        val pending = gameState?.pendingPass ?: return
        if (playerId != pending.claimerId) return
        resolvePassSelection(selectedPlayerId)
    }

    private fun startPassSelectionTimer() {
        passSelectionJob?.cancel()
        passSelectionDeadline = System.currentTimeMillis() + passSelectionTimeoutMs
        passSelectionJob = botScope?.launch {
            delay(passSelectionTimeoutMs)
            val pending = gameState?.pendingPass ?: return@launch
            resolvePassSelection(pending.defaultTarget)
        }
    }

    /**
     * Finalises an Option C suspension by handing the turn to [requested] — the
     * claimer's pick, or the default on timeout/disconnect. Idempotent (a no-op
     * once resolved), and an invalid/stale pick falls back to the deterministic
     * default so the game can never wedge on a bad selection.
     */
    private suspend fun resolvePassSelection(requested: String) {
        mutex.withLock {
            val state = gameState ?: return
            val pending = state.pendingPass ?: return // already resolved
            passSelectionJob?.cancel()
            passSelectionJob = null
            passSelectionDeadline = null

            val target = requested.takeIf {
                it in pending.eligibleTeammateIds && state.getPlayer(it)?.isActive == true
            } ?: pending.defaultTarget

            val result = engine.applyPassSelection(state, target)
            gameState = result.newState
            markFinishedIfNeeded(result.newState)
            broadcastAfterMove()
            broadcastEvents(result.events)
        }
        checkNextTurn()
    }

    suspend fun handleDisconnect(playerId: String, disconnectedSession: WebSocketSession? = null) {
        val playerSession = players[playerId] ?: return

        // If the player already reconnected on a different WebSocket, ignore this
        // stale disconnect — it's the old connection's finally block firing late.
        if (disconnectedSession != null && playerSession.session != null
            && playerSession.session !== disconnectedSession
        ) {
            log.info("[{}] Ignoring stale disconnect for '{}' ({}) — already reconnected on new session",
                roomCode, playerSession.playerName, playerId)
            return
        }

        log.info("[{}] Player {} disconnected", roomCode, playerId)
        playerSession.isConnected = false
        playerSession.session = null
        playerSession.lastSeen = System.currentTimeMillis()
        // A seat queued to be handed back from its bot must not be reclaimed for a player who
        // has dropped again: the reclaim would flip it to a disconnected human with no
        // replacement job left, burning the full turn clock every round for the rest of the game.
        pendingReclaims.remove(playerId)

        if (phase == RoomPhase.IN_PROGRESS) {
            // Deadline and bot-replacement timer FIRST, before anything that can suspend.
            // This runs from the connection's finally, and a connection that was cancelled
            // (rather than closed cleanly) dies at its next suspension point — so a broadcast
            // placed above this line meant the timer was simply never armed, and the seat was
            // left as a human nobody would ever replace. Don't skip the turn immediately
            // though: the running turn timer keeps going, and skipTurn handles the timeout.
            armInProgressReplacement(playerSession)

            // Dropped on their own turn: it began while the socket still looked alive, so no push
            // went out for it. Say so now; the clock gives them the rest of the minute.
            gameState?.let { s ->
                if (s.phase == GamePhase.IN_PROGRESS && s.pendingPass == null &&
                    s.currentPlayer.id == playerId && !s.currentPlayer.isBot && othersStillPlaying(playerId)
                ) pushIfAway(playerSession, PushType.YOUR_TURN)
            }

            broadcastEvents(listOf(
                GameEvent.PlayerDisconnected(playerId, playerSession.playerName)
            ))
            broadcastGameViews()

            // If the table was waiting on this player to pick a pass target,
            // resolve it now with the default so nobody is stuck behind a gone
            // claimer (the empty-handed claimer's own bot replacement above is
            // then harmless).
            gameState?.pendingPass?.let { pending ->
                if (pending.claimerId == playerId) resolvePassSelection(pending.defaultTarget)
            }
        } else if (phase == RoomPhase.WAITING) {
            // Hold the seat for a grace window instead of removing immediately, so a
            // brief background (e.g. the host leaving to share the invite) doesn't tear
            // the room down. The deadline keeps isAbandoned()/cleanup from sweeping the
            // room meanwhile, and others see the player as disconnected (greyed), not gone.
            // The host is NOT transferred yet — only if the window elapses without a
            // reconnect (finalizeWaitingDisconnect). A reconnect cancels this via
            // handleReconnect(), which clears the deadline and the pending job.
            // Deadline and release timer FIRST — see the note in the IN_PROGRESS branch: a
            // broadcast ahead of this line is a suspension point, and on a cancelled connection
            // the seat would then be held for ever.
            playerSession.disconnectDeadline = System.currentTimeMillis() + waitingWindowMs
            // botScope is null until the game starts, so fall back to a transient scope.
            val scope = botScope ?: CoroutineScope(Dispatchers.Default)
            disconnectJobs[playerId] = scope.launch {
                delay(waitingWindowMs)
                finalizeWaitingDisconnect(playerId)
            }

            broadcastRoomUpdate()
        } else if (phase == RoomPhase.FINISHED) {
            // Result screen: hold the seat for the reconnect window (no bot needed). Without a
            // deadline the player counted as gone at once — a host Rematch dropped anyone who
            // had switched to WhatsApp for a minute, and the abandoned-room sweep deleted the
            // room within 60 s of everyone glancing away. resetForRematch honours the deadline.
            playerSession.disconnectDeadline = System.currentTimeMillis() + reconnectWindowMs
            // A host who doesn't come back would otherwise block Rematch for everyone forever
            // ("Only the host can start a rematch"); hand host on once the window has passed.
            if (playerId == hostPlayerId) {
                disconnectJobs[playerId] = CoroutineScope(Dispatchers.Default).launch {
                    delay(reconnectWindowMs)
                    val s = players[playerId]
                    if (s != null && !s.isConnected && phase == RoomPhase.FINISHED) transferHostIfNeeded(playerId)
                }
            }
        }
    }

    /**
     * Gives a disconnected seat in a running game its reconnect window and schedules the bot
     * replacement that fires if the owner is still away when it closes. Replaces any earlier
     * pending job for that seat (e.g. a waiting-room removal that no longer applies).
     */
    private fun armInProgressReplacement(session: PlayerSession) {
        val playerId = session.playerId
        session.disconnectDeadline = System.currentTimeMillis() + reconnectWindowMs
        disconnectJobs.remove(playerId)?.cancel()
        val job = botScope?.launch {
            delay(reconnectWindowMs)
            val current = players[playerId]
            if (current != null && !current.isConnected) replaceWithBot(playerId)
        }
        if (job != null) disconnectJobs[playerId] = job
    }

    /**
     * Fires when a WAITING-room disconnect grace window elapses with no reconnect:
     * remove the player, transfer the host if they were it, and update everyone.
     * If the room is now empty it's left for the normal sweep (isAbandoned/cleanup).
     * No-op if the player reconnected or the game already started in the meantime.
     */
    internal suspend fun finalizeWaitingDisconnect(playerId: String) {
        val session = players[playerId] ?: return
        if (session.isConnected) return        // reconnected within the window
        if (phase != RoomPhase.WAITING) return // game started in the meantime
        disconnectJobs.remove(playerId)

        val wasHost = playerId == hostPlayerId
        log.info("[{}] '{}' ({}) did not come back within the grace window — seat released",
            roomCode, session.playerName, playerId)
        removePlayer(playerId)                 // also reassigns host if others remain
        if (players.isEmpty()) return          // empty room → swept by isAbandoned/cleanup

        if (wasHost) {
            val newHost = hostPlayerId?.let { players[it] }
            if (newHost != null) {
                players.values.filter { it.isConnected }.forEach { s ->
                    s.send(ServerMessage.HostTransferred(newHost.playerId, newHost.playerName))
                }
            }
        }
        broadcastRoomUpdate()
    }

    /**
     * Host-initiated rematch: returns a FINISHED room to WAITING with the
     * same connected players and team assignments. Disconnected players are
     * dropped (their seats free up); bots are implicitly dropped because the
     * next startGame() refills them.
     */
    suspend fun resetForRematch(): Boolean {
        var keptSeats: List<PlayerSession> = emptyList()
        mutex.withLock {
            if (phase != RoomPhase.FINISHED) return false

            turnTimeoutJob?.cancel()
            passSelectionJob?.cancel()
            passSelectionJob = null
            passSelectionDeadline = null
            disconnectJobs.values.forEach { it.cancel() }
            disconnectJobs.clear()
            pendingReclaims.clear()
            lastAskerId = null
            botScope?.cancel()
            botScope = null
            gameState = null
            finishedAt = 0L

            // Free the seats of players who are gone for good. Someone who dropped on the result
            // screen within the reconnect window keeps their seat: handleReconnect re-sends
            // RematchStarted to them, and their remaining grace carries on as a waiting-room
            // deadline so an eventual no-show is still removed (finalizeWaitingDisconnect).
            val now = System.currentTimeMillis()
            val (kept, gone) = players.values.filter { !it.isConnected }
                .partition { s -> s.disconnectDeadline?.let { now < it } == true }
            gone.map { it.playerId }.forEach { removePlayer(it) }
            keptSeats = kept

            phase = RoomPhase.WAITING
            createdAt = now
            pushedTurnHolderId = null
            kept.forEach { s ->
                s.missedRematch = true
                val remaining = (s.disconnectDeadline ?: now) - now
                disconnectJobs[s.playerId] = CoroutineScope(Dispatchers.Default).launch {
                    delay(remaining)
                    finalizeWaitingDisconnect(s.playerId)
                }
            }
        }
        log.info("[{}] Rematch — room reset to waiting with {} player(s)", roomCode, players.size)
        // A seat kept through the rematch belongs to someone who switched away on the result
        // screen; tell them the table is going again before their hold runs out.
        keptSeats.forEach { pushIfAway(it, PushType.REMATCH) }

        // v2+ clients get the navigation signal; old clients can't decode
        // unknown message types, so they only get the RoomUpdate below.
        val state = toRoomState()
        players.values.filter { it.isConnected && it.protocolVersion >= 2 }.forEach { session ->
            session.send(ServerMessage.RematchStarted(state))
        }
        broadcastRoomUpdate()
        return true
    }

    suspend fun handleIntentionalLeave(playerId: String) {
        val playerSession = players[playerId] ?: return
        playerSession.intentionalLeave = true

        // Mark the leaver gone HERE: the LeaveGame handler nulls its IDs
        // before closing the socket, so the connection's finally-block
        // bookkeeping (handleDisconnect) is skipped. Without this the player
        // stayed "connected" on a dead socket forever — blocking isAbandoned
        // room cleanup and making every broadcast throw on the dead session
        // (which froze bot turns for the remaining players).
        playerSession.isConnected = false
        playerSession.session = null
        playerSession.lastSeen = System.currentTimeMillis()

        // Cancel any pending reconnect timeout
        disconnectJobs.remove(playerId)?.cancel()
        pendingReclaims.remove(playerId)

        if (phase == RoomPhase.IN_PROGRESS) {
            // Resolve any pass the leaver was choosing BEFORE replacing them:
            // replaceWithBot alone would leave the game suspended forever, since
            // checkNextTurn is a no-op while a pass is pending.
            gameState?.pendingPass?.let { pending ->
                if (pending.claimerId == playerId) resolvePassSelection(pending.defaultTarget)
            }
            // Immediate bot replacement, no grace period
            replaceWithBot(playerId)
        }
        transferHostIfNeeded(playerId)
    }

    /**
     * Hands host to a connected human when the host quits or is bot-replaced mid-game.
     * Otherwise `hostPlayerId` keeps pointing at the departed player and nobody can Rematch
     * afterwards ("Only the host can start a rematch") — the group has to recreate the room.
     */
    private suspend fun transferHostIfNeeded(departingId: String) {
        if (departingId != hostPlayerId) return
        val newHost = players.values.firstOrNull { it.isConnected && it.playerId != departingId } ?: return
        hostPlayerId = newHost.playerId
        log.info("[{}] Host transferred from {} to {}", roomCode, departingId, newHost.playerId)
        players.values.filter { it.isConnected }.forEach { s ->
            s.send(ServerMessage.HostTransferred(newHost.playerId, newHost.playerName))
        }
        broadcastRoomUpdate()
    }

    private suspend fun replaceWithBot(playerId: String) {
        mutex.withLock {
            val state = gameState ?: return
            // The grace window is over either way — clear the deadline even when the seat is
            // already a bot (a reconnect-then-drop), or it lingers and misleads isAbandoned().
            players[playerId]?.disconnectDeadline = null
            val player = state.getPlayer(playerId) ?: return
            if (player.isBot) return // Already a bot
            log.info("[{}] Replacing {} with bot", roomCode, playerId)

            // Mark player as bot in game state
            val updatedPlayers = state.players.map {
                if (it.id == playerId) it.copy(isBot = true) else it
            }
            gameState = state.copy(players = updatedPlayers)

            // Broadcast replacement event
            broadcastEvents(listOf(
                GameEvent.PlayerReplacedByBot(playerId, player.name)
            ))
            broadcastGameViews()
        }
        transferHostIfNeeded(playerId)
        // Trigger bot turn if it's now this (now-bot) player's turn
        checkNextTurn()
    }

    suspend fun handleReconnect(playerId: String): Boolean {
        val session = players[playerId] ?: return false
        log.info("[{}] Player {} reconnected", roomCode, playerId)
        session.isConnected = true
        session.lastSeen = System.currentTimeMillis()
        session.intentionalLeave = false

        // Cancel pending disconnect timeout
        disconnectJobs.remove(playerId)?.cancel()
        session.disconnectDeadline = null

        // A seat kept through a Rematch missed the one-shot RematchStarted, and its client is
        // still on the result screen — which only moves on for that signal. Re-send it FIRST,
        // whatever the phase (the WAITING branch below sends it anyway): the client goes to the
        // waiting room, and if the next game has already begun, straight on to the board.
        val resendRematch = session.missedRematch && session.protocolVersion >= 2
        session.missedRematch = false

        // Check if player was already replaced by bot. A FINISHED room sends the view as well:
        // a player whose socket died during the last moves otherwise reconnected to only a
        // RoomUpdate and sat on a frozen in-progress board under a green "Reconnected" banner.
        val state = gameState
        if (state != null && (phase == RoomPhase.IN_PROGRESS || phase == RoomPhase.FINISHED)) {
            if (resendRematch) session.send(ServerMessage.RematchStarted(toRoomState()))
            val gamePlayer = state.getPlayer(playerId)
            if (gamePlayer != null && gamePlayer.isBot) {
                // Player was replaced by bot — queue for reclaim at next turn boundary
                pendingReclaims[playerId] = true
            }

            // Send current game state to the reconnected player FIRST, before
            // broadcasting the reconnect event. This ensures the client's event
            // replay (which filters by lastSeenEventTimestamp) processes the
            // GameUpdate before any new events update that timestamp.
            val view = state.toPlayerView(playerId, getConnectionStatus(), getDisconnectDeadlines(), passSelectionDeadline, turnDeadlineMs)
            session.send(ServerMessage.GameUpdate(view))

            // Now broadcast reconnect event to all players
            broadcastEvents(listOf(
                GameEvent.PlayerReconnected(playerId, session.playerName)
            ))

            // Broadcast updated views to all
            broadcastGameViews()
        } else {
            // The clock gave up while nobody was here (see scheduleAutoStart). The first one back
            // gets it going again, so a Quick Play host who stepped out during the countdown does
            // not come back to a table that will never deal.
            if (phase == RoomPhase.WAITING && !closed) autoStartResumeDelayMs?.let { scheduleAutoStart(it) }
            val roomState = toRoomState()
            session.send(ServerMessage.RoomUpdate(roomState))
            // If the room was reset for a rematch while this player was disconnected, they
            // missed the one-shot RematchStarted broadcast. Re-send it on reconnect (v2+ only
            // — older clients can't decode it) so a player stranded on the result screen
            // navigates back to the waiting room. Harmless for a normal waiting-room
            // reconnect: a client that isn't on the result screen simply ignores it.
            if (phase == RoomPhase.WAITING && session.protocolVersion >= 2) {
                session.send(ServerMessage.RematchStarted(roomState))
            }
        }
        return true
    }

    private suspend fun reclaimFromBot(playerId: String) {
        mutex.withLock {
            val state = gameState ?: return
            val player = state.getPlayer(playerId) ?: return
            if (!player.isBot) return

            pendingReclaims.remove(playerId)

            val updatedPlayers = state.players.map {
                if (it.id == playerId) it.copy(isBot = false) else it
            }
            gameState = state.copy(players = updatedPlayers)
            broadcastAfterMove() // the seat is human again: their clock starts now
        }
    }

    private suspend fun skipTurn(playerId: String) {
        mutex.withLock {
            val state = gameState ?: return
            if (state.phase != GamePhase.IN_PROGRESS) return
            if (state.pendingPass != null) return // never skip while awaiting a pass pick
            if (state.currentPlayer.id != playerId) return

            val timedOutPlayer = state.currentPlayer
            val newEvents = mutableListOf<GameEvent>()

            newEvents.add(GameEvent.TurnTimedOut(playerId, timedOutPlayer.name))

            // Determine who gets the turn:
            // 1. The player who last asked this player (gave them the turn)
            // 2. Otherwise, a random active opponent
            // Only an OPPONENT can have given this player the turn; a stale lastAskerId from an
            // earlier exchange could otherwise hand the turn to the timed-out player's teammate.
            val nextPlayerId = lastAskerId?.let { askerId ->
                val asker = state.getPlayer(askerId)
                val isOpponent = state.getOpponents(playerId).any { it.id == askerId }
                if (asker != null && asker.isActive && isOpponent) askerId else null
            } ?: run {
                // Pick a random active opponent
                val opponents = state.getOpponents(playerId).filter { it.isActive }
                opponents.randomOrNull()?.id
            } ?: run {
                // Fallback: any other active player
                val nextIdx = engine.findNextActivePlayer(state.players, state.currentPlayerIndex)
                state.players[nextIdx].id
            }

            val nextPlayerIndex = state.players.indexOfFirst { it.id == nextPlayerId }
                .coerceAtLeast(0)
            val nextPlayer = state.players[nextPlayerIndex]

            newEvents.add(GameEvent.TurnChanged(nextPlayer.id, nextPlayer.name))

            lastAskerId = null

            gameState = state.copy(
                currentPlayerIndex = nextPlayerIndex,
                events = state.events + newEvents
            )

            broadcastAfterMove()
            broadcastEvents(newEvents)
        }
        checkNextTurn()
    }

    private fun startTurnTimer() {
        turnTimeoutJob?.cancel()
        val state = gameState ?: return
        if (state.phase != GamePhase.IN_PROGRESS) { turnDeadlineMs = null; return }
        if (state.pendingPass != null) { turnDeadlineMs = null; return } // the pass timer owns the clock
        val currentId = state.currentPlayer.id
        if (state.currentPlayer.isBot) { turnDeadlineMs = null; return }

        // Honour the stamp the move already broadcast, so the countdown a player sees and the
        // clock the server enforces are the same one.
        val deadline = turnDeadlineMs ?: (System.currentTimeMillis() + turnTimeoutMs).also { turnDeadlineMs = it }
        turnTimeoutJob = botScope?.launch {
            delay((deadline - System.currentTimeMillis()).coerceAtLeast(0))
            skipTurn(currentId)
        }
    }

    private fun checkNextTurn() {
        val state = gameState ?: return
        if (state.phase != GamePhase.IN_PROGRESS) return
        if (state.pendingPass != null) return // suspended for an Option C selection
        val current = state.currentPlayer

        // Check if there's a pending reclaim for the current player — but only hand the seat
        // back to someone who is actually here; a stale reclaim is dropped and the bot plays on.
        if (current.isBot && pendingReclaims.containsKey(current.id)) {
            if (players[current.id]?.isConnected == true) {
                botScope?.launch {
                    reclaimFromBot(current.id)
                    startTurnTimer()
                }
                return
            }
            pendingReclaims.remove(current.id)
        }

        if (current.isBot) {
            turnTimeoutJob?.cancel()
            turnDeadlineMs = null // no clock runs on a bot's turn
            // Single-flight: only ever run ONE bot-turn loop at a time. Any
            // checkNextTurn() that fires while a loop is mid-decision — notably
            // replaceWithBot() from the disconnect timer — would otherwise launch
            // a second loop; both decide off the same snapshot and the loser then
            // applies a now-illegal move (asking a card it was just given, or
            // claiming a half-suit the other loop just claimed), which the engine
            // rejects with IllegalArgumentException. The already-running loop picks
            // up any newly-bot player on its next iteration, so dropping the extra
            // launch loses nothing.
            val scope = botScope
            if (scope != null && botTurnActive.compareAndSet(false, true)) {
                scope.launch {
                    try {
                        executeBotTurns()
                    } finally {
                        botTurnActive.set(false)
                    }
                }
            }
        } else {
            startTurnTimer()
        }
    }

    fun removePlayer(playerId: String) {
        players.remove(playerId)
        playerTeams.remove(playerId)
        if (playerId == hostPlayerId && players.isNotEmpty()) {
            hostPlayerId = players.keys.first()
        }
    }

    suspend fun broadcastRoomUpdate() {
        val roomState = toRoomState()
        players.values.filter { it.isConnected }.forEach { session ->
            session.send(ServerMessage.RoomUpdate(roomState))
        }
    }

    /**
     * Broadcast after a move: re-stamps the turn clock first, because the server restarts its
     * turn timer for whoever is on turn now. Every move path uses this; the plain
     * [broadcastGameViews] is for everything else (a disconnect, a reconnect, a bot swap),
     * where the running clock must be reported as-is rather than reset.
     */
    private suspend fun broadcastAfterMove() {
        stampTurnDeadline()
        broadcastGameViews()
        pushTurnIfAway()
    }

    /** Matches what [startTurnTimer] will arm: a deadline only while a human is on the clock. */
    private fun stampTurnDeadline() {
        val state = gameState
        turnDeadlineMs = if (state != null && state.phase == GamePhase.IN_PROGRESS &&
            state.pendingPass == null && !state.currentPlayer.isBot
        ) System.currentTimeMillis() + turnTimeoutMs else null
    }

    private suspend fun broadcastGameViews() {
        val state = gameState ?: return
        val connectionStatus = getConnectionStatus()
        val deadlines = getDisconnectDeadlines()
        val passDeadline = passSelectionDeadline
        players.values.filter { it.isConnected }.forEach { session ->
            val view = state.toPlayerView(session.playerId, connectionStatus, deadlines, passDeadline, turnDeadlineMs)
            session.send(ServerMessage.GameUpdate(view))
        }
    }

    private suspend fun broadcastEvents(events: List<GameEvent>) {
        players.values.filter { it.isConnected }.forEach { session ->
            events.forEach { event ->
                session.send(ServerMessage.GameEventOccurred(event.forProtocol(session.protocolVersion)))
            }
        }
    }

    /** A client cannot decode an event type it never knew; say the nearest thing it can show. */
    private fun GameEvent.forProtocol(version: Int): GameEvent = when {
        this is GameEvent.PlayerJoined && version < 4 -> GameEvent.PlayerReconnected(playerId, playerName, timestamp)
        else -> this
    }

    /** Protocol v5: keep the phone's push token with its seat. Memory only; it goes with the seat. */
    fun registerPushToken(playerId: String, token: String) {
        val session = players[playerId] ?: return
        val clean = token.trim()
        // Anything that is not a few hundred URL-safe characters is not a token.
        if (clean.isEmpty() || clean.length > PUSH_TOKEN_MAX || !clean.all { it.isLetterOrDigit() || it in "-_:." }) return
        if (session.pushToken == null) log.info("[{}] {} can be reached by push", roomCode, playerId)
        session.pushToken = clean
    }

    /**
     * Tells every seat whose owner has switched away that [newPlayerId] sat down. The host who
     * went to WhatsApp to share the code is exactly who needs to hear it.
     */
    fun notifyArrival(newPlayerId: String) {
        val name = players[newPlayerId]?.playerName ?: return
        players.values.filter { it.playerId != newPlayerId }.forEach {
            pushIfAway(it, PushType.PLAYER_JOINED, mapOf(PushMessage.KEY_PLAYER_NAME to name))
        }
    }

    /** Once per turn, when the turn lands on a human who is not here to see it. */
    private fun pushTurnIfAway() {
        val state = gameState ?: return
        val current = state.currentPlayer
        if (current.id == pushedTurnHolderId) return // the same turn, kept by a successful ask
        pushedTurnHolderId = current.id
        if (state.phase != GamePhase.IN_PROGRESS || state.pendingPass != null || current.isBot) return
        if (!othersStillPlaying(current.id)) return
        pushIfAway(players[current.id], PushType.YOUR_TURN)
    }

    /**
     * Whether anyone else is in this game, here or merely away. A turn push asks someone to come
     * back to people who are waiting on them; at a table of bots nobody is, so it stays quiet.
     */
    private fun othersStillPlaying(playerId: String): Boolean =
        players.values.any { it.playerId != playerId && !it.intentionalLeave }

    /**
     * A push to one seat, but only when its socket is gone: anyone connected is looking at the
     * table, and the app raises its own cue if they have merely switched away for a moment.
     * Someone who left on purpose is told nothing more.
     */
    private fun pushIfAway(session: PlayerSession?, type: PushType, extra: Map<String, String> = emptyMap()) {
        if (session == null || session.isConnected || session.intentionalLeave) return
        val token = session.pushToken ?: return
        val data = mapOf(PushMessage.KEY_TYPE to type.wire, PushMessage.KEY_ROOM_CODE to roomCode) + extra
        pushSender.send(token, type, data) { if (session.pushToken == token) session.pushToken = null }
    }

    /**
     * Drives consecutive bot turns until the current player is human or the game
     * ends. MUST run single-flight (see the guard in [checkNextTurn]): the move is
     * decided outside the lock — including a multi-second "thinking" delay — and
     * only applied inside it, so two concurrent loops would race and one would
     * apply a move that became illegal in the meantime.
     */
    private suspend fun executeBotTurns() {
        var consecutiveFailures = 0
        while (true) {
            val state = gameState ?: return
            if (state.phase != GamePhase.IN_PROGRESS) return
            val current = state.currentPlayer
            if (!current.isBot) {
                startTurnTimer()
                return
            }

            // Check for pending reclaim (see checkNextTurn: only for a connected player)
            if (pendingReclaims.containsKey(current.id)) {
                if (players[current.id]?.isConnected == true) {
                    reclaimFromBot(current.id)
                    startTurnTimer()
                    return
                }
                pendingReclaims.remove(current.id)
            }

            // Backstop: a bot holding cards always has a legal move and the
            // single-flight guard keeps state stable across the decision, so a
            // rejected move is not expected. If it somehow keeps recurring, give
            // up the turn rather than spin — never wedge, never crash.
            if (consecutiveFailures >= MAX_BOT_MOVE_FAILURES) {
                log.error("[{}] Bot '{}' ({}) made {} illegal moves in a row — skipping its turn",
                    roomCode, current.name, current.id, consecutiveFailures)
                skipTurn(current.id) // advances the turn; its checkNextTurn() is a
                                     // no-op while we still hold botTurnActive, and
                                     // this loop picks up the next player below.
                if (gameState?.currentPlayer?.id == current.id) return // couldn't pass — bail
                consecutiveFailures = 0
                continue
            }

            // The decision runs outside the lock and can throw for reasons other than an
            // illegal move (the pre-1.1.11 stalemate bug was a NoSuchElementException). Any
            // escape here would kill this coroutine and freeze the table on the bot's turn,
            // so every failure counts toward the skip-turn backstop instead.
            val action = try {
                decideBotMove(state, current.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log.error("[{}] Bot '{}' ({}) failed to decide a move: {}",
                    roomCode, current.name, current.id, e.toString())
                consecutiveFailures++
                continue
            }
            val applied = mutex.withLock {
                val freshState = gameState ?: return
                if (freshState.phase != GamePhase.IN_PROGRESS) return
                // Turn moved on under us (e.g. the player was reclaimed): the
                // decision is stale — loop and re-evaluate rather than apply it.
                if (freshState.currentPlayer.id != current.id) return@withLock true

                val result = try {
                    when (action) {
                        is BotAction.Ask ->
                            engine.processAsk(freshState, current.id, action.targetId, action.card)
                        is BotAction.Claim ->
                            engine.processClaim(freshState, action.declaration)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Belt-and-braces against the crash this method used to throw:
                    // a decision that raced the state is discarded, never escaping
                    // to kill the coroutine and freeze the game on the bot's turn.
                    log.warn("[{}] Discarded illegal bot move by '{}' ({}): {}",
                        roomCode, current.name, current.id, e.toString())
                    return@withLock false
                }

                gameState = result.newState
                markFinishedIfNeeded(result.newState)
                // Keep the timeout fallback honest for bot moves too: a failed bot ask hands
                // the turn to the target, so the bot is who gave it to them.
                when (action) {
                    is BotAction.Ask ->
                        if (result.newState.currentPlayer.id != current.id) lastAskerId = current.id
                    is BotAction.Claim -> lastAskerId = null
                }

                broadcastAfterMove()
                broadcastEvents(result.events)
                true
            }

            if (applied) consecutiveFailures = 0 else consecutiveFailures++
        }
    }

    suspend fun processReaction(playerId: String, reaction: ReactionType) {
        val session = players[playerId] ?: return
        val now = System.currentTimeMillis()
        val last = lastReactionTime[playerId] ?: 0L
        if (now - last < REACTION_RATE_LIMIT_MS) return
        lastReactionTime[playerId] = now

        val message = ServerMessage.ReactionReceived(
            senderId = playerId,
            senderName = session.playerName,
            reaction = reaction
        )
        players.values.filter { it.isConnected }.forEach { s ->
            s.send(message)
        }
    }

    /**
     * True once the room has been taken out of the registry. Every handler checks it: a socket
     * that was mid-conversation still holds a reference to this object, and without the flag it
     * kept playing into a room that no longer existed — every later reconnect and every invite
     * answered "Room not found", with nothing at the time to explain why.
     */
    @Volatile
    private var closed = false
    val isClosed: Boolean get() = closed

    /**
     * Shut the room down for good: tell whoever is still attached, close their sockets, then
     * release the timers. [ServerMessage.RoomClosed] has been in the protocol and handled by the
     * client since the beginning, and until now nothing ever sent it.
     */
    suspend fun closeAndNotify() {
        if (closed) return
        closed = true
        players.values.filter { it.isConnected }.forEach { player ->
            runCatching { player.send(ServerMessage.RoomClosed) }
        }
        players.values.forEach { player ->
            runCatching {
                player.session?.close(
                    CloseReason(CloseReason.Codes.NORMAL, "Room closed")
                )
            }
        }
        cleanup()
    }

    fun cleanup() {
        autoStartJob?.cancel()
        autoStartAtMs = null
        roomScope.cancel()
        turnTimeoutJob?.cancel()
        passSelectionJob?.cancel()
        passSelectionDeadline = null
        disconnectJobs.values.forEach { it.cancel() }
        disconnectJobs.clear()
        pendingReclaims.clear()
        lastReactionTime.clear()
        botScope?.cancel()
        botScope = null
    }
}
