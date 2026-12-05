package com.cards.game.literature.ui.common

import androidx.compose.runtime.Composable
import com.cards.game.literature.repository.OnlineErrors
import literature.composeapp.generated.resources.Res
import literature.composeapp.generated.resources.error_generic
import literature.composeapp.generated.resources.error_no_internet
import literature.composeapp.generated.resources.error_not_connected
import literature.composeapp.generated.resources.error_reconnect_failed
import literature.composeapp.generated.resources.error_room_gone
import literature.composeapp.generated.resources.error_server_unreachable
import org.jetbrains.compose.resources.stringResource

/** Words for the repository's error codes; anything else (the server's own messages) passes through. */
class ErrorMessages(
    private val noInternet: String,
    private val unreachable: String,
    private val generic: String,
    private val reconnectFailed: String,
    private val notConnected: String,
    private val roomClosed: String,
) {
    fun of(raw: String): String = when (raw) {
        OnlineErrors.NO_INTERNET -> noInternet
        OnlineErrors.UNREACHABLE -> unreachable
        OnlineErrors.UNKNOWN -> generic
        OnlineErrors.RECONNECT_FAILED -> reconnectFailed
        OnlineErrors.NOT_CONNECTED -> notConnected
        OnlineErrors.ROOM_CLOSED -> roomClosed
        else -> raw
    }
}

@Composable
fun errorMessages(): ErrorMessages = ErrorMessages(
    noInternet = stringResource(Res.string.error_no_internet),
    unreachable = stringResource(Res.string.error_server_unreachable),
    generic = stringResource(Res.string.error_generic),
    reconnectFailed = stringResource(Res.string.error_reconnect_failed),
    notConnected = stringResource(Res.string.error_not_connected),
    roomClosed = stringResource(Res.string.error_room_gone),
)
