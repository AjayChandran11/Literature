package com.cards.game.literature.repository

import co.touchlab.kermit.Logger
import com.cards.game.literature.bot.BotDifficulty
import com.cards.game.literature.model.*
import com.cards.game.literature.rethrowIfPlatformFatal
import com.cards.game.literature.network.NetworkMonitor
import com.cards.game.literature.notifications.PushTokens
import com.cards.game.literature.notifications.requestPushToken
import com.cards.game.literature.preferences.GamePrefs
import com.cards.game.literature.preferences.OnlineSessionBackup
import com.cards.game.literature.protocol.*
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.random.Random


sealed class PlayerConnectionEvent {
    data class Disconnected(val playerId: String, val playerName: String) : PlayerConnectionEvent()
    data class Reconnected(val playerId: String, val playerName: String) : PlayerConnectionEvent()
    data class ReplacedByBot(val playerId: String, val playerName: String) : PlayerConnectionEvent()
    data class HostChanged(val newHostName: String) : PlayerConnectionEvent()
}

data class ReconnectInfo(val playerName: String, val deadlineMs: Long)

class OnlineGameRepository(
    private val serverUrl: String,
    private val client: HttpClient
) : GameRepository {

    private val log = Logger.withTag("OnlineGameRepo")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val _gameState = MutableStateFlow<GameState?>(null)
    override val gameState: StateFlow<GameState?> = _gameState.asStateFlow()

    private val _gameEvents = MutableSharedFlow<GameEvent>(replay = 0, extraBufferCapacity = 64)
    override val gameEvents: Flow<GameEvent> = _gameEvents.asSharedFlow()

    // Full per-match event log, accumulated CLIENT-side. The wire view carries only
    // the last ~20 events (PlayerGameView.recentEvents), which is all the synthetic
    // GameState — and therefore the result screen — would otherwise ever see. The
    // events streamed over the whole match are the complete story (minus anything
    // missed while disconnected longer than the replay window). Copy-on-write list:
    // appended from the socket loop, snapshot-read by ResultViewModel at construction;
    // reset whenever a view for a NEW gameId arrives (rematch, next room).
    private var _eventLog: List<GameEvent> = emptyList()
    private var eventLogGameId: String? = null
    val eventLog: List<GameEvent> get() = _eventLog

    private val _roomState = MutableStateFlow<RoomState?>(null)
    val roomState: StateFlow<RoomState?> = _roomState.asStateFlow()

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val errors: Flow<String> = _errors.asSharedFlow()

    // Set when the online session ends in a way reconnecting can't fix: the client is rejected
    // (protocol too old) or the room no longer exists (server restarted and lost it). The UI
    // observes this to leave the game with an explanation instead of freezing on a stale board.
    private val _fatalError = MutableStateFlow<FatalSessionError?>(null)
    val fatalError: StateFlow<FatalSessionError?> = _fatalError.asStateFlow()

    private val _playerEvents = MutableSharedFlow<PlayerConnectionEvent>(extraBufferCapacity = 16)
    val playerEvents: Flow<PlayerConnectionEvent> = _playerEvents.asSharedFlow()

    private val _reconnectCountdowns = MutableStateFlow<Map<String, ReconnectInfo>>(emptyMap())
    val reconnectCountdowns: StateFlow<Map<String, ReconnectInfo>> = _reconnectCountdowns.asStateFlow()

    private val _reactions = MutableSharedFlow<ServerMessage.ReactionReceived>(
        replay = 0, extraBufferCapacity = 32
    )
    val reactions: Flow<ServerMessage.ReactionReceived> = _reactions.asSharedFlow()

    // Fired when the host resets the room for a rematch — the result screen
    // navigates everyone back to the waiting room.
    private val _rematchStarted = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val rematchStarted: Flow<Unit> = _rematchStarted.asSharedFlow()

    private var webSocketSession: WebSocketSession? = null
    private var connectionJob: Job? = null
    // Bumped by every connectAndSend(); a job whose generation is stale has been superseded and
    // must not touch shared connection state on its way out (see the finally in connectAndSend).
    private var connectionGeneration = 0L
    // The name we joined under, so a lost seat can be re-claimed without asking again.
    /** internal, not private: the tests arrange this the way a real join would have. */
    internal var myPlayerName = ""
    // One automatic re-join per session, so a doomed one can never loop.
    private var rejoinAttempted = false
    private var autoReconnectJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var shouldAutoReconnect = false
    private var lastSeenEventTimestamp: Long = 0L

    // Events spliced into the log from a FINISHED view before their GameEventOccurred
    // broadcasts arrived (the server sends views before events) — the copies are dropped
    // on arrival by matching this queue's head. See the game-end splice in applyGameView.
    private val pendingSplicedEvents = ArrayDeque<GameEvent>()
    private val needsEventReplay = MutableStateFlow(false)

    // Survives across connection failures so backoff genuinely grows; reset
    // only on a confirmed connection or after giving up. NOT reset in
    // disconnect() — connectAndSend() calls disconnect() on every retry.
    private var reconnectAttempts = 0

    private companion object {
        const val MAX_RECONNECT_ATTEMPTS = 10
        const val INITIAL_RECONNECT_DELAY_MS = 1_000L
        const val MAX_RECONNECT_DELAY_MS = 16_000L
        // How long a deliberate leave waits for the graceful close handshake before forcing it.
        const val GRACEFUL_CLOSE_MS = 1_500L
        /** Under Render's 15-minute idle timer, with margin for a slow or retried request. */
        const val KEEPALIVE_INTERVAL_MS = 10 * 60 * 1000L
    }

    var myPlayerId: String = ""
        private set
    var roomCode: String = ""
        internal set
    // Proof of identity for reconnects, issued by the server in RoomCreated.
    private var reconnectToken: String = ""

    // The game a web tab-refresh resumed into — its match intro already played pre-refresh,
    // so the board must not replay it. Set on the first game view after resumeSession().
    var resumedGameId: String? = null
        private set
    private var markNextGameAsResumed = false

    init {
        scope.launch {
            NetworkMonitor.isNetworkAvailable.collect { available ->
                if (!available) {
                    // Network lost — proactively close the WebSocket so we enter
                    // RECONNECTING immediately instead of waiting for TCP timeout
                    if (_connectionState.value == ConnectionState.CONNECTED
                        && roomCode.isNotEmpty() && myPlayerId.isNotEmpty()
                    ) {
                        try { webSocketSession?.close() } catch (_: Throwable) {}
                    }
                } else {
                    // Network restored — reconnect immediately. Gated on shouldAutoReconnect so a
                    // session we deliberately ended (left, or a terminal fatal error like the room
                    // being gone) is NOT silently re-established on the next connectivity change.
                    if (shouldAutoReconnect
                        && _connectionState.value != ConnectionState.CONNECTED
                        && _connectionState.value != ConnectionState.CONNECTING
                        && roomCode.isNotEmpty() && myPlayerId.isNotEmpty()
                    ) {
                        autoReconnectJob?.cancel()
                        needsEventReplay.value = true
                        connectAndSend(ClientMessage.Reconnect(roomCode, myPlayerId, reconnectToken))
                    }
                }
            }
        }
    }

    /** The server's HTTP address, for the plain GETs that sit beside the socket. */
    private val httpUrl: String = when {
        serverUrl.startsWith("wss://") -> "https://" + serverUrl.removePrefix("wss://")
        serverUrl.startsWith("ws://") -> "http://" + serverUrl.removePrefix("ws://")
        else -> serverUrl
    }

    suspend fun warmUp() {
        try {
            log.i { "Warming up server: $httpUrl/health" }
            client.get("$httpUrl/health") {
                timeout {
                    connectTimeoutMillis = 65_000
                    socketTimeoutMillis = 65_000
                    requestTimeoutMillis = 65_000
                }
            }
            log.i { "Server warm-up successful" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) { // not Exception: Kotlin/Wasm wraps JS errors in JsException : Throwable
            rethrowIfPlatformFatal(e) // NOT `catch (Error)`: ktor wasm wraps fetch failures in kotlin.Error
            log.w { "Server warm-up finished (${e.message})" }
        }
    }

    suspend fun createRoom(playerName: String, playerCount: Int, isPublic: Boolean = false) {
        abandonPreviousSession()
        myPlayerName = playerName
        log.i { "Creating room: player=$playerName, count=$playerCount" }
        _fatalError.value = null
        connectAndSend(ClientMessage.CreateRoom(playerName, playerCount, isPublic))
    }

    suspend fun joinRoom(code: String, playerName: String) {
        abandonPreviousSession()
        myPlayerName = playerName
        roomCode = code.uppercase()
        log.i { "Joining room: code=$roomCode, player=$playerName" }
        _fatalError.value = null
        connectAndSend(ClientMessage.JoinRoom(roomCode, playerName))
    }

    /** Resumes a session restored from [OnlineSessionBackup] (web tab refresh). */
    suspend fun resumeSession(code: String, playerId: String, token: String) {
        roomCode = code
        myPlayerId = playerId
        reconnectToken = token
        _fatalError.value = null
        needsEventReplay.value = true
        markNextGameAsResumed = true
        log.i { "Resuming session: code=$roomCode, playerId=$myPlayerId" }
        connectAndSend(ClientMessage.Reconnect(roomCode, myPlayerId, token))
    }

    suspend fun startGame(fillWithBots: Boolean = true, botDifficulty: String = "MEDIUM") {
        sendMessage(ClientMessage.StartGame(fillWithBots, botDifficulty))
    }

    suspend fun switchTeam() {
        sendMessage(ClientMessage.SwitchTeam)
    }

    suspend fun sendReaction(reaction: ReactionType) {
        sendMessage(ClientMessage.SendReaction(reaction))
    }

    /**
     * Quick Play: the server seats us at a public table that has not dealt yet, or opens one
     * that deals itself shortly. Never a running game.
     */
    suspend fun quickPlay(playerName: String) {
        abandonPreviousSession()
        myPlayerName = playerName
        log.i { "Quick Play: player=$playerName" }
        _fatalError.value = null
        connectAndSend(ClientMessage.QuickPlay(playerName))
    }

    /**
     * A fresh Create / Join / Quick Play while an earlier session is still around (the player's
     * leave never reached the server, or is still in flight) says goodbye to that table first.
     * Otherwise the old seat is held for five minutes (and a public table keeps a ghost host for
     * Quick Play to find), and the lobby waits for a room state that is already set and never
     * navigates. Nothing to do when the previous session was cleanly left.
     */
    private suspend fun abandonPreviousSession() {
        if (webSocketSession == null && roomCode.isEmpty() && _roomState.value == null && _gameState.value == null) return
        log.i { "Leaving ${roomCode.ifEmpty { "the previous session" }} before starting a new one" }
        if (_gameState.value != null) leaveGame() else leaveRoom()
    }

    suspend fun requestRematch() {
        sendMessage(ClientMessage.Rematch)
    }

    override suspend fun createGame(playerName: String, playerCount: Int, difficulty: BotDifficulty): GameState {
        // Not used for online mode
        throw UnsupportedOperationException("Use createRoom/joinRoom for online play")
    }

    override suspend fun submitAsk(askerId: String, targetId: String, card: Card) {
        sendMessage(ClientMessage.AskCards(targetId, listOf(card)))
    }

    override suspend fun submitMultiAsk(askerId: String, targetId: String, cards: List<Card>) {
        sendMessage(ClientMessage.AskCards(targetId, cards))
    }

    override suspend fun submitClaim(declaration: ClaimDeclaration) {
        sendMessage(ClientMessage.ClaimDeck(declaration))
    }

    override suspend fun submitPassTarget(selectedPlayerId: String) {
        sendMessage(ClientMessage.SelectPassTarget(selectedPlayerId))
    }

    suspend fun leaveRoom() {
        sendAndClose(ClientMessage.LeaveRoom)
        reset()
    }

    suspend fun leaveGame() {
        sendAndClose(ClientMessage.LeaveGame)
        reset()
    }

    /**
     * Fire-and-forget leave for use from a ViewModel's onCleared (where the caller's scope
     * is being cancelled): tells the server, disconnects, and clears identity via reset() so
     * the NetworkMonitor auto-reconnect can't re-attach to the abandoned room after a blip.
     * Runs on the repository's app-lifetime scope.
     */
    fun leaveRoomAndReset() {
        scope.launch { leaveRoom() }
    }

    /**
     * The same, for leaving a game in progress. Every caller of [leaveGame] was launching it on
     * a scope that the navigation on the very next line tears down — a ViewModel's own scope, or
     * a composition's. On a healthy socket the frame is usually away before that happens, which
     * is why it looked fine; on a stalled one the send is cancelled mid-flight and the server
     * sees a bare drop instead of a deliberate leave, costing the table a two-minute wait and a
     * bot replacement. The repository's scope outlives the screen, so the goodbye lands.
     */
    fun leaveGameAndReset() {
        scope.launch { leaveGame() }
    }

    /**
     * Deliberate leave: send the final message, then close the socket GRACEFULLY and let the
     * connection wind down on its own. send() only queues the frame in the engine (OkHttp keeps
     * its own writer queue), and disconnect() cancels the job — which tears the TCP socket down
     * at once and discards whatever is still queued. The server then saw a bare drop instead of
     * the leave: a 2-minute grace on the result screen with the host stuck on the departed
     * player, and Leave Game degrading to a 2-minute bot replacement. A Close frame goes through
     * the same queue, so the message is on the wire before the close.
     */
    private suspend fun sendAndClose(message: ClientMessage) {
        shouldAutoReconnect = false // the finally must not schedule a reconnect for a leaver
        autoReconnectJob?.cancel()
        autoReconnectJob = null
        val session = webSocketSession
        if (session != null) {
            // Bounded as a whole, send included: a send that never returns on a wedged socket
            // left the leaver's whole session in place, and the next Quick Play re-took the seat.
            val acknowledged = withTimeoutOrNull(GRACEFUL_CLOSE_MS) {
                try {
                    session.send(Frame.Text(json.encodeToString(message)))
                    session.close(CloseReason(CloseReason.Codes.NORMAL, "left"))
                    connectionJob?.join()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) { // Throwable, not Exception — see warmUp
                    rethrowIfPlatformFatal(e)
                    log.w(e) { "Leave message failed" }
                    false
                }
            }
            if (acknowledged != true) log.w { "Leave not acknowledged within ${GRACEFUL_CLOSE_MS}ms; dropping the socket" }
        }
        disconnect() // idempotent cleanup of whatever is left
    }

    private fun reset() {
        OnlineSessionBackup.clear()
        _gameState.value = null
        _roomState.value = null
        _reconnectCountdowns.value = emptyMap()
        _fatalError.value = null
        lastSeenEventTimestamp = 0L
        pendingSplicedEvents.clear()
        needsEventReplay.value = false
        myPlayerId = ""
        myPlayerName = ""
        rejoinAttempted = false
        roomCode = ""
        reconnectToken = ""
        reconnectAttempts = 0
        resumedGameId = null
        markNextGameAsResumed = false
    }

    suspend fun reconnect(code: String, playerId: String) {
        roomCode = code
        myPlayerId = playerId
        needsEventReplay.value = true
        connectAndSend(ClientMessage.Reconnect(code, playerId, reconnectToken))
    }

    fun triggerReconnect() {
        // A handshake is already in flight — let it finish rather than restart it.
        if (_connectionState.value == ConnectionState.CONNECTING) return
        if (roomCode.isNotEmpty() && myPlayerId.isNotEmpty()) {
            needsEventReplay.value = true
            scope.launch {
                connectAndSend(ClientMessage.Reconnect(roomCode, myPlayerId, reconnectToken))
            }
        }
    }

    private suspend fun connectAndSend(firstMessage: ClientMessage) {
        // Pre-connection internet check
        if (!NetworkMonitor.isNetworkAvailable.value) {
            log.w { "No internet connection — aborting connect" }
            _errors.emit(OnlineErrors.NO_INTERNET)
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }

        disconnect()
        shouldAutoReconnect = true
        _connectionState.value = ConnectionState.CONNECTING
        log.i { "Connecting to $serverUrl" }

        val generation = ++connectionGeneration
        connectionJob = scope.launch {
            try {
                client.webSocket(urlString = "$serverUrl/game?v=${Protocol.VERSION}") {
                    webSocketSession = this
                    _connectionState.value = ConnectionState.CONNECTED
                    // NOTE: reconnectAttempts is reset on room ADMISSION (the first decoded message,
                    // in handleServerMessage) — NOT here. A protocol-rejection or rate-limit close
                    // lands right after this handshake succeeds, so resetting on connect kept the
                    // backoff pinned near zero and the give-up cap never tripped: the ~1Hz storm.
                    log.i { "WebSocket connected" }
                    keepServerAwake()

                    // Send the initial message
                    val text = json.encodeToString(firstMessage)
                    send(Frame.Text(text))
                    registerPushToken()

                    // Listen for messages
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            handleServerMessage(frame.readText())
                        }
                    }

                    // Incoming closed → the server hung up. A CANNOT_ACCEPT (1003) close is the
                    // version gate: this build is too old and would be rejected on every retry,
                    // so make it terminal instead of auto-reconnecting into a storm.
                    if (closeReason.await()?.code == CloseReason.Codes.CANNOT_ACCEPT.code) {
                        shouldAutoReconnect = false
                        _fatalError.value = FatalSessionError.UPDATE_REQUIRED
                        OnlineSessionBackup.clear()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // Throwable, not Exception — see warmUp
                rethrowIfPlatformFatal(e)
                log.e(e) { "Connection error" }
                // Surface to the user only on the INITIAL connect (lobby create/join),
                // i.e. before the server has admitted us to a room. Once a session is
                // established (roomCode + myPlayerId set), a failure here is a transient
                // drop handled by auto-reconnect + the "Reconnecting…" banner; spamming
                // raw socket errors then is just noise. Terminal give-up is still reported
                // via "Failed to reconnect after N attempts" in scheduleReconnect().
                if (myPlayerId.isEmpty() || roomCode.isEmpty()) {
                    _errors.emit(if (NetworkMonitor.isNetworkAvailable.value) OnlineErrors.UNREACHABLE else OnlineErrors.NO_INTERNET)
                }
            } finally {
                // Only the CURRENT connection owns this bookkeeping. disconnect() cancels the old
                // job asynchronously, so its finally used to run after the newer connectAndSend()
                // had already set shouldAutoReconnect back to true: it nulled the live session and
                // scheduled a reconnect that killed its successor — a ~1 Hz connect/kill loop.
                if (generation == connectionGeneration) {
                    webSocketSession = null
                    if (shouldAutoReconnect && roomCode.isNotEmpty() && myPlayerId.isNotEmpty()) {
                        _connectionState.value = ConnectionState.RECONNECTING
                        scheduleReconnect()
                    } else {
                        _connectionState.value = ConnectionState.DISCONNECTED
                    }
                }
            }
        }
    }

    /**
     * Render's free instance sleeps after fifteen minutes without an HTTP request and takes
     * every room with it; an open WebSocket does not count as activity. While this client is
     * connected it asks for /health every [KEEPALIVE_INTERVAL_MS], so the server stays up exactly
     * as long as someone is at a table and sleeps when nobody is. Launched inside the socket
     * session's scope, so it ends with the connection and never outlives it.
     */
    private fun CoroutineScope.keepServerAwake() = launch {
        while (true) {
            delay(KEEPALIVE_INTERVAL_MS)
            try {
                client.get("$httpUrl/health") {
                    timeout { requestTimeoutMillis = 30_000; connectTimeoutMillis = 30_000; socketTimeoutMillis = 30_000 }
                }
                log.d { "Keepalive ping sent" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // Throwable, not Exception — see warmUp
                rethrowIfPlatformFatal(e)
                log.w { "Keepalive ping failed (${e.message})" }
            }
        }
    }

    /**
     * Hands the server this phone's push token for the seat on this socket, and again whenever
     * Firebase rotates it, so the server can still reach the player once Android has killed the
     * connection (minutes after the app leaves the screen). Sent behind the seat request on the
     * same socket, so it always finds the seat already taken; a refused seat simply has nothing
     * to attach it to. Platforms without a push service never report a token, so nothing goes out
     * there, and a player who has turned notifications off hands over nothing either.
     */
    private fun CoroutineScope.registerPushToken() = launch {
        if (!runCatching { GamePrefs.isNotificationsEnabled() }.getOrDefault(true)) return@launch
        requestPushToken()
        PushTokens.token.filterNotNull().collect { token ->
            sendMessage(ClientMessage.RegisterPush(token))
        }
    }

    /**
     * Schedules a single reconnect attempt with exponential backoff + jitter.
     * Called from the connection's finally block on every failure, so the
     * attempt counter must live at repository level — a local variable here
     * would reset to the initial delay on each failure (the old bug that
     * caused 1 reconnect/second storms and rate-limit lockouts).
     */
    private fun scheduleReconnect() {
        autoReconnectJob?.cancel()
        autoReconnectJob = scope.launch {
            if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
                _connectionState.value = ConnectionState.DISCONNECTED
                log.e { "Failed to reconnect after $MAX_RECONNECT_ATTEMPTS attempts" }
                _errors.emit(OnlineErrors.RECONNECT_FAILED)
                reconnectAttempts = 0
                return@launch
            }

            // 1s, 2s, 4s, 8s, then 16s — jittered to 50–100% so players on a
            // shared network don't reconnect in lockstep after a WiFi blip.
            val base = (INITIAL_RECONNECT_DELAY_MS shl reconnectAttempts.coerceAtMost(4))
                .coerceAtMost(MAX_RECONNECT_DELAY_MS)
            val jittered = (base * (0.5 + Random.nextDouble() * 0.5)).toLong()
            delay(jittered)

            if (!shouldAutoReconnect) return@launch
            if (!NetworkMonitor.isNetworkAvailable.value) {
                // Offline: don't burn an attempt — the NetworkMonitor collector
                // in init reconnects immediately when the network returns.
                return@launch
            }

            reconnectAttempts++
            needsEventReplay.value = true
            connectAndSend(ClientMessage.Reconnect(roomCode, myPlayerId, reconnectToken))
        }
    }

    private suspend fun sendMessage(message: ClientMessage) {
        val session = webSocketSession ?: run {
            _errors.emit(OnlineErrors.NOT_CONNECTED)
            return
        }
        try {
            val text = json.encodeToString(message)
            session.send(Frame.Text(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) { // Throwable, not Exception — see warmUp
            rethrowIfPlatformFatal(e)
            log.w(e) { "Send failed" }
            _errors.emit(OnlineErrors.UNKNOWN)
        }
    }

    /**
     * Server errors that END this online session, or that we can quietly repair, as opposed to
     * ones a screen should simply show. Returns true once the error has been dealt with.
     */
    private suspend fun handleSessionError(text: String): Boolean {
        val seated = myPlayerId.isNotEmpty()

        // The room is gone — typically the server restarted and dropped its in-memory rooms. The
        // socket stays open, so without this the player is stranded on a frozen board under a
        // green "Reconnected" banner. Gate on the SEAT, not the room code: joinRoom() fills
        // roomCode before admission, so a wrong invite code is an ordinary lobby error.
        if (seated && text.contains("Room not found", ignoreCase = true)) {
            _fatalError.value = FatalSessionError.ROOM_GONE
            OnlineSessionBackup.clear()
            disconnect()
            return true
        }

        // Our seat is gone ("Player not found in room" — we were away past the waiting-room
        // window) or our token no longer matches ("Session invalid"). Either way the stored
        // session can never resume, so drop it.
        val seatGone = text.contains("Player not found", ignoreCase = true) ||
            text.contains("Session invalid", ignoreCase = true)
        if (seatGone) {
            OnlineSessionBackup.clear()
            // We still know the room and the name we used, and the room itself is still there,
            // so try ONE ordinary re-join: the server hands back a same-name seat that is still
            // held, and otherwise seats us as a new player. Only before a game starts — a
            // running game seats nobody new. Beats sitting on a stale waiting room under a
            // green banner, which is what players actually saw.
            // runCatching: the persisted name lives in browser storage on web, and reading it
            // throws outright when the visitor has site data blocked.
            val name = myPlayerName.ifEmpty { runCatching { GamePrefs.getPlayerName() }.getOrDefault("") }
            if (!rejoinAttempted && _gameState.value == null && roomCode.isNotEmpty() && name.isNotEmpty()) {
                rejoinAttempted = true
                myPlayerId = ""
                val code = roomCode
                log.i { "Seat lost in $code — re-joining as '$name'" }
                scope.launch { connectAndSend(ClientMessage.JoinRoom(code, name)) }
                return true
            }
            _fatalError.value = FatalSessionError.SEAT_LOST
            disconnect()
            return true
        }

        // The re-join above didn't land either (the room filled up, or the game started while we
        // were away): no seat and no way back, so say so instead of flashing a toast.
        if (rejoinAttempted && !seated) {
            _fatalError.value = FatalSessionError.SEAT_LOST
            disconnect()
            return true
        }

        if (!seated) roomCode = "" // failed lobby join: don't keep the bad code
        return false
    }

    /**
     * Every server frame lands here. `internal` rather than private so the test source set can
     * drive real frames through it: this is where a bad message classification strands a player
     * on a dead board, and it had no tests at all.
     */
    internal suspend fun handleServerMessage(text: String) {
        val message = try {
            json.decodeFromString<ServerMessage>(text)
        } catch (e: Exception) {
            // Logged, not shown: a frame this build cannot read is a developer problem, and the
            // snackbar it used to raise only alarmed the player mid-game.
            log.e(e) { "Failed to decode server message: $text" }
            return
        }

        // Receiving a decoded server message proves the socket was admitted into the room flow
        // (a rejected client is closed at the handshake and never gets this far). This is the
        // correct place to reset the reconnect backoff — see the note at the handshake above.
        reconnectAttempts = 0
        OnlineSessionBackup.touch()

        when (message) {
            is ServerMessage.RoomCreated -> {
                roomCode = message.roomCode
                myPlayerId = message.playerId
                reconnectToken = message.reconnectToken
                rejoinAttempted = false // admitted: a future seat loss may try once more
                OnlineSessionBackup.save(roomCode, myPlayerId, reconnectToken)
                log.i { "Room created: code=$roomCode, playerId=$myPlayerId" }
                if (message.protocolVersion > Protocol.VERSION) {
                    log.w { "Server protocol ${message.protocolVersion} is newer than client ${Protocol.VERSION} — app update recommended" }
                }
            }
            is ServerMessage.RoomUpdate -> {
                // A resume that lands in the LOBBY has no intro to suppress: disarm the flag,
                // or the next freshly started game would silently skip its match ceremony.
                // (A mid-game resume delivers GameUpdate before any RoomUpdate, so the flag
                // is already consumed by applyGameView when a game is actually running.)
                if (markNextGameAsResumed && _gameState.value == null) {
                    markNextGameAsResumed = false
                }
                _roomState.value = message.room
            }
            is ServerMessage.GameStarted -> {
                log.i { "Game started in room $roomCode" }
                applyGameView(message.view)
            }
            is ServerMessage.GameUpdate -> {
                applyGameView(message.view)
            }
            is ServerMessage.GameEventOccurred -> {
                // Broadcast copy of an event already spliced from the FINISHED view —
                // it's in the log and the strip in the right order; drop the duplicate.
                // Value match anywhere in the queue (NOT head order): the splice may also
                // sweep never-broadcast events (game start, early-end GameEnded) that no
                // broadcast copy will ever consume.
                if (pendingSplicedEvents.remove(message.event)) {
                    return
                }
                _eventLog = _eventLog + message.event
                _gameEvents.emit(message.event)
                lastSeenEventTimestamp = message.event.timestamp

                // Also emit player connection events for UI notifications
                when (val event = message.event) {
                    is GameEvent.PlayerDisconnected -> {
                        _playerEvents.emit(
                            PlayerConnectionEvent.Disconnected(event.playerId, event.playerName)
                        )
                        // Show reconnect countdown immediately (estimate 2-min deadline)
                        val deadline = event.timestamp + 2 * 60_000L
                        _reconnectCountdowns.update { current ->
                            current + (event.playerId to ReconnectInfo(event.playerName, deadline))
                        }
                    }
                    is GameEvent.PlayerReconnected -> {
                        _playerEvents.emit(
                            PlayerConnectionEvent.Reconnected(event.playerId, event.playerName)
                        )
                        // Clear countdown immediately
                        _reconnectCountdowns.update { current ->
                            current - event.playerId
                        }
                    }
                    is GameEvent.PlayerJoined -> {
                        // A newcomer took the seat; whoever it was held for is not coming back
                        // to it, so stop counting down for them. The strip and log say who came.
                        _reconnectCountdowns.update { current -> current - event.playerId }
                    }
                    is GameEvent.PlayerReplacedByBot -> {
                        _playerEvents.emit(
                            PlayerConnectionEvent.ReplacedByBot(event.playerId, event.playerName)
                        )
                        // Clear countdown — player was replaced
                        _reconnectCountdowns.update { current ->
                            current - event.playerId
                        }
                    }
                    else -> {}
                }
            }
            is ServerMessage.Error -> {
                log.w { "Server error: ${message.message}" }
                if (!handleSessionError(message.message)) {
                    // A decode failure is server-side dev text, not something a player can act on.
                    val technical = message.message.startsWith("Invalid message format")
                    _errors.emit(if (technical) OnlineErrors.UNKNOWN else message.message)
                }
            }
            is ServerMessage.RoomClosed -> {
                log.i { "Room $roomCode closed" }
                _errors.emit(OnlineErrors.ROOM_CLOSED)
                disconnect()
            }
            is ServerMessage.HostTransferred -> {
                _playerEvents.emit(
                    PlayerConnectionEvent.HostChanged(message.newHostName)
                )
            }
            is ServerMessage.ReactionReceived -> {
                _reactions.emit(message)
            }
            is ServerMessage.RematchStarted -> {
                log.i { "Rematch started for room ${message.room.roomCode}" }
                // Clear game state BEFORE updating the room: the waiting room
                // auto-navigates to the game when gameState is non-null, so a
                // stale FINISHED state would bounce players straight back out.
                _gameState.value = null
                pendingSplicedEvents.clear()
                _reconnectCountdowns.value = emptyMap()
                lastSeenEventTimestamp = 0L
                needsEventReplay.value = false
                _roomState.value = message.room
                _rematchStarted.tryEmit(Unit)
            }
        }
    }

    private suspend fun applyGameView(view: PlayerGameView) {
        if (markNextGameAsResumed) {
            resumedGameId = view.gameId
            markNextGameAsResumed = false
        }
        // Convert PlayerGameView into a synthetic GameState
        // The view has our hand but only card counts for others
        val players = view.players.map { info ->
            if (info.id == view.myPlayerId) {
                Player(
                    id = info.id,
                    name = info.name,
                    teamId = info.teamId,
                    hand = view.myHand,
                    isBot = info.isBot
                )
            } else {
                // Create placeholder hand with correct count (cards hidden)
                Player(
                    id = info.id,
                    name = info.name,
                    teamId = info.teamId,
                    hand = (1..info.cardCount).map {
                        Card(Suit.SPADES, CardValue.ACE) // placeholder
                    },
                    isBot = info.isBot
                )
            }
        }

        val currentPlayerIndex = players.indexOfFirst { it.id == view.currentPlayerId }
            .coerceAtLeast(0)

        val syntheticState = GameState(
            // Server-issued per-match id (unique across rematches in the same room); fall
            // back to the room code only if talking to an older server that omits it.
            gameId = view.gameId.ifBlank { "online_${roomCode}" },
            players = players,
            teams = view.teams,
            currentPlayerIndex = currentPlayerIndex,
            phase = view.phase,
            halfSuitStatuses = view.halfSuitStatuses,
            events = view.recentEvents,
            playerCount = players.size,
            // Carry the server's Option C suspension through so the ViewModel/UI
            // can show the picker (or, for everyone else, a "choosing…" state).
            pendingPass = view.pendingPass,
            pendingPassDeadlineMs = view.pendingPassDeadlineMs,
            turnDeadlineMs = view.turnDeadlineMs
        )

        _gameState.value = syntheticState

        // A view for a new match starts a fresh accumulated log. The first GameUpdate
        // of a match arrives before its turn events, so nothing is lost to the reset.
        if (syntheticState.gameId != eventLogGameId) {
            eventLogGameId = syntheticState.gameId
            _eventLog = emptyList()
        }

        // On reconnect, replay events we missed while disconnected into _gameEvents
        // so the ViewModel's gameLog catches up. Only do this once after reconnecting,
        // not on every GameUpdate (which would duplicate events already arriving via
        // GameEventOccurred). compareAndSet atomically reads and clears the flag,
        // preventing a concurrent reconnect from being lost.
        if (needsEventReplay.compareAndSet(expect = true, update = false)) {
            val missedEvents = view.recentEvents.filter { it.timestamp > lastSeenEventTimestamp }
            _eventLog = _eventLog + missedEvents
            for (event in missedEvents) {
                _gameEvents.emit(event)
            }
            if (view.recentEvents.isNotEmpty()) {
                lastSeenEventTimestamp = view.recentEvents.maxOf { it.timestamp }
            }
        }

        // Game-end splice. The server broadcasts each move's VIEW before its EVENTS, so
        // the FINISHED view outruns the final DeckClaimed/TurnChanged/GameEnded frames —
        // and the engine's early-end path (a team runs out of cards -> bonus award, the
        // way most real games finish) never broadcasts its GameEnded at all. Splicing
        // only GameEnded here put "Game Over" BEFORE the final claim in the log and the
        // board strip. Instead, splice ALL not-yet-seen events from the view in engine
        // order, and remember them so the duplicate broadcast copies arriving right
        // behind this view are dropped (see GameEventOccurred).
        if (view.phase == GamePhase.FINISHED && _eventLog.none { it is GameEvent.GameEnded }) {
            val missed = view.recentEvents.filter { it.timestamp > lastSeenEventTimestamp }
            if (missed.isNotEmpty()) {
                _eventLog = _eventLog + missed
                for (event in missed) {
                    _gameEvents.emit(event)
                }
                lastSeenEventTimestamp = missed.maxOf { it.timestamp }
                pendingSplicedEvents.addAll(missed)
            }
        }

        // Update reconnect countdowns from player info
        val countdowns = mutableMapOf<String, ReconnectInfo>()
        for (info in view.players) {
            val deadline = info.reconnectDeadlineMs
            if (info.isPendingReconnect && deadline != null) {
                countdowns[info.id] = ReconnectInfo(info.name, deadline)
            }
        }
        _reconnectCountdowns.value = countdowns
    }

    fun disconnect() {
        shouldAutoReconnect = false
        autoReconnectJob?.cancel()
        autoReconnectJob = null
        connectionJob?.cancel()
        connectionJob = null
        webSocketSession = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    fun cleanup() {
        disconnect()
        _gameState.value = null
        // Do NOT cancel scope — it is application-lifetime (singleton). Cancelling it
        // permanently breaks connectAndSend for any subsequent online session.
    }
}

/** A terminal online-session condition the UI surfaces and then leaves on — reconnecting can't fix it. */
enum class FatalSessionError {
    /** The room is gone (e.g. the server restarted and lost its in-memory rooms). */
    ROOM_GONE,
    /** Our seat in the room is gone and re-joining didn't get one back. */
    SEAT_LOST,
    /** This client is too old for the server (protocol below MIN_SUPPORTED). */
    UPDATE_REQUIRED
}

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}
