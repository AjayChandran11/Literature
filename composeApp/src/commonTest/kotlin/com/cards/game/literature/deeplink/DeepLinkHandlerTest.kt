package com.cards.game.literature.deeplink

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeepLinkHandlerTest {

    // ── Install-referrer parsing (join.html writes "room=<CODE>" on the Play URL) ──

    @Test
    fun referrer_plainRoom() {
        assertEquals("ABC123", DeepLinkHandler.extractRoomCodeFromReferrer("room=ABC123"))
    }

    @Test
    fun referrer_lowercaseIsUppercased() {
        assertEquals("ABC123", DeepLinkHandler.extractRoomCodeFromReferrer("room=abc123"))
    }

    @Test
    fun referrer_withUtmParams() {
        assertEquals(
            "XYZ789",
            DeepLinkHandler.extractRoomCodeFromReferrer("room=XYZ789&utm_source=whatsapp&utm_medium=social"),
        )
    }

    @Test
    fun referrer_organicHasNoRoom() {
        assertNull(DeepLinkHandler.extractRoomCodeFromReferrer("utm_source=google-play&utm_medium=organic"))
    }

    @Test
    fun referrer_emptyOrNull() {
        assertNull(DeepLinkHandler.extractRoomCodeFromReferrer(""))
        assertNull(DeepLinkHandler.extractRoomCodeFromReferrer(null))
    }

    @Test
    fun referrer_rejectsWrongLength() {
        assertNull(DeepLinkHandler.extractRoomCodeFromReferrer("room=ABC12"))   // 5 chars
        assertNull(DeepLinkHandler.extractRoomCodeFromReferrer("room=ABC1234")) // 7 chars
    }

    // ── Sanity: the underlying extractor still handles the deep-link forms ──

    @Test
    fun extract_customScheme() {
        assertEquals("ABC123", DeepLinkHandler.extractRoomCode("literature://join?room=ABC123"))
    }

    @Test
    fun extract_appLink() {
        assertEquals(
            "ABC123",
            DeepLinkHandler.extractRoomCode("https://ajaychandran11.github.io/Literature/join.html?room=ABC123"),
        )
    }

    @Test
    fun extract_bareCode() {
        assertEquals("ABC123", DeepLinkHandler.extractRoomCode("ABC123"))
    }

    // ── Puzzle share links (the web client opens today's puzzle from ?puzzle=N) ──

    @Test
    fun puzzle_fromShareLink() {
        assertEquals(126, DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?puzzle=126"))
    }

    @Test
    fun puzzle_survivesOtherParams() {
        assertEquals(7, DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?utm_source=whatsapp&puzzle=7#top"))
    }

    @Test
    fun puzzle_absentOrMalformed() {
        assertNull(DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/"))
        assertNull(DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?room=ABC123"))
        assertNull(DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?puzzle=today"))
        assertNull(DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?puzzle=0"))
        assertNull(DeepLinkHandler.extractPuzzleNumber(null))
    }

    @Test
    fun puzzle_doesNotReadAsARoomCode() {
        // The two parsers must not trip over each other's parameter.
        assertNull(DeepLinkHandler.extractRoomCode("https://literature-game.pages.dev/?puzzle=126"))
    }

    // ── Try-it links (the rules page's button opens the web client with ?demo) ──

    @Test
    fun demo_bareFlag() {
        assertTrue(DeepLinkHandler.isDemoLink("https://literature-game.pages.dev/?demo"))
    }

    @Test
    fun demo_withValueAmongOtherParams() {
        assertTrue(DeepLinkHandler.isDemoLink("https://literature-game.pages.dev/?utm_source=rules&demo=1#top"))
    }

    @Test
    fun demo_absentOrLookalike() {
        assertFalse(DeepLinkHandler.isDemoLink("https://literature-game.pages.dev/"))
        assertFalse(DeepLinkHandler.isDemoLink("https://literature-game.pages.dev/?demonstration=1"))
        assertFalse(DeepLinkHandler.isDemoLink("https://literature-game.pages.dev/?puzzle=126"))
        assertFalse(DeepLinkHandler.isDemoLink(null))
    }

    @Test
    fun demo_doesNotReadAsARoomCodeOrAPuzzle() {
        assertNull(DeepLinkHandler.extractRoomCode("https://literature-game.pages.dev/?demo"))
        assertNull(DeepLinkHandler.extractPuzzleNumber("https://literature-game.pages.dev/?demo"))
    }
}
