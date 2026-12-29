package com.sendspin.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Client-side metadata merge: object-null clears all; field-null clears;
 * field-absent keeps previous.
 */
class MetadataMergeTest {

    private val prev = SendspinClient.MetadataState(
        title = "OldTitle",
        artist = "OldArtist",
        album = "OldAlbum",
        artworkUrl = "http://old",
        progressMs = 10,
        durationMs = 100,
        isPlaying = true,
    )

    @Test fun `CLEAR_ALL resets MetadataState`() {
        val next = SendspinClient.mergeMetadata(prev, SendspinProtocol.MetadataInfo.CLEAR_ALL)
        assertEquals(SendspinClient.MetadataState(), next)
    }

    @Test fun `Cleared writes null, Absent keeps, Set writes`() {
        val incoming = SendspinProtocol.MetadataInfo(
            title = SendspinProtocol.MetaField.Cleared,
            artist = SendspinProtocol.MetaField.Absent,
            album = SendspinProtocol.MetaField.Set("NewAlbum"),
            artworkUrl = SendspinProtocol.MetaField.Cleared,
        )
        val next = SendspinClient.mergeMetadata(prev, incoming)
        assertNull(next.title)
        assertEquals("OldArtist", next.artist)
        assertEquals("NewAlbum", next.album)
        assertNull(next.artworkUrl)
        assertEquals(10L, next.progressMs)
        assertEquals(100L, next.durationMs)
    }

    @Test fun `parser field-null then merge clears only that field`() {
        val json = """{"type":"server/state","payload":{"metadata":{"title":null,"artist":"Kept"}}}"""
        val md = (SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState).metadata!!
        val next = SendspinClient.mergeMetadata(prev, md)
        assertNull(next.title)
        assertEquals("Kept", next.artist)
        assertEquals("OldAlbum", next.album)
        assertEquals("http://old", next.artworkUrl)
    }

    @Test fun `parser object-null then merge resets all`() {
        val json = """{"type":"server/state","payload":{"metadata":null}}"""
        val md = (SendspinProtocol.parse(json) as SendspinProtocol.Message.ServerState).metadata!!
        assertTrue(md.clearAll)
        val next = SendspinClient.mergeMetadata(prev, md)
        assertEquals(SendspinClient.MetadataState(), next)
    }
}
