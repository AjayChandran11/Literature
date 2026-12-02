package com.cards.game.literature.repository

/** Codes the repository puts on its error flow instead of exception text; the UI turns them into words. */
object OnlineErrors {
    const val NO_INTERNET = "lit.error.no_internet"
    const val UNREACHABLE = "lit.error.unreachable"
    const val UNKNOWN = "lit.error.unknown"
    const val RECONNECT_FAILED = "lit.error.reconnect_failed"
    const val NOT_CONNECTED = "lit.error.not_connected"
    const val ROOM_CLOSED = "lit.error.room_closed"
}
