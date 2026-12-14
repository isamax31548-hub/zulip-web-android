package com.zulip.webview.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZulipWebUrlCodecTest {
    @Test
    fun encodeHashComponentMatchesZulipWebSpec() {
        assertEquals("general", ZulipWebUrlCodec.encodeHashComponent("general"))
        assertEquals("release.201.2E0.21", ZulipWebUrlCodec.encodeHashComponent("release 1.0!"))
        assertEquals("a.2Bb.28c.29.2A.27", ZulipWebUrlCodec.encodeHashComponent("a+b(c)*'"))
        assertEquals(
            ".D0.9E.D0.B1.D1.81.D1.83.D0.B6.D0.B4.D0.B5.D0.BD.D0.B8.D0.B5.20v2.2E1",
            ZulipWebUrlCodec.encodeHashComponent("Обсуждение v2.1"),
        )
    }

    @Test
    fun buildNarrowHashFormatsStreamAndDm() {
        val streamMsg = ZulipMessage(
            id = 420,
            senderId = 7,
            senderFullName = "Alice",
            avatarUrl = null,
            timestampSeconds = 1700000000L,
            type = "stream",
            contentHtml = "<p>Hi</p>",
            streamId = 15,
            streamName = "dev",
            topic = "bug fix",
            recipientIds = emptyList(),
            flags = emptySet(),
        )
        assertEquals(
            "#narrow/stream/15/topic/bug.20fix/near/420",
            ZulipWebUrlCodec.buildNarrowHash(streamMsg, selfUserId = 10),
        )

        val dmOneToOne = ZulipMessage(
            id = 421,
            senderId = 20,
            senderFullName = "Bob",
            avatarUrl = null,
            timestampSeconds = 1700000000L,
            type = "private",
            contentHtml = "<p>DM</p>",
            streamId = null,
            streamName = null,
            topic = null,
            recipientIds = listOf(20, 10),
            flags = emptySet(),
        )
        assertEquals(
            "#narrow/dm/10,20-dm/near/421",
            ZulipWebUrlCodec.buildNarrowHash(dmOneToOne, selfUserId = 10),
        )

        val dmGroup = dmOneToOne.copy(id = 422, recipientIds = listOf(30, 5, 10))
        assertEquals(
            "#narrow/dm/5,10,30-group/near/422",
            ZulipWebUrlCodec.buildNarrowHash(dmGroup, selfUserId = 10),
        )
    }

    @Test
    fun normalizeServerUrlHandlesSchemesAndTrailingSlash() {
        assertEquals("https://chat.example.com", ZulipWebUrlCodec.normalizeServerUrl("chat.example.com/"))
        assertEquals("https://chat.example.com:8443", ZulipWebUrlCodec.normalizeServerUrl("https://chat.example.com:8443/#narrow"))
        assertEquals("http://localhost:9991", ZulipWebUrlCodec.normalizeServerUrl("http://localhost:9991/"))
        assertNull(ZulipWebUrlCodec.normalizeServerUrl("   "))
        assertNull(ZulipWebUrlCodec.normalizeServerUrl("ftp://chat.example.com"))
    }
}
