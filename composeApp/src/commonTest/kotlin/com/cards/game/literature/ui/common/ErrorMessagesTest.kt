package com.cards.game.literature.ui.common

import com.cards.game.literature.repository.OnlineErrors
import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorMessagesTest {
    private val messages = ErrorMessages(
        noInternet = "no internet",
        unreachable = "unreachable",
        generic = "generic",
        reconnectFailed = "reconnect failed",
        notConnected = "not connected",
        roomClosed = "room closed",
    )

    @Test
    fun everyCodeHasWords() {
        assertEquals("no internet", messages.of(OnlineErrors.NO_INTERNET))
        assertEquals("unreachable", messages.of(OnlineErrors.UNREACHABLE))
        assertEquals("generic", messages.of(OnlineErrors.UNKNOWN))
        assertEquals("reconnect failed", messages.of(OnlineErrors.RECONNECT_FAILED))
        assertEquals("not connected", messages.of(OnlineErrors.NOT_CONNECTED))
        assertEquals("room closed", messages.of(OnlineErrors.ROOM_CLOSED))
    }

    @Test
    fun theServersOwnMessagesPassThrough() {
        assertEquals("Room is full", messages.of("Room is full"))
        assertEquals("Room not found", messages.of("Room not found"))
    }
}
