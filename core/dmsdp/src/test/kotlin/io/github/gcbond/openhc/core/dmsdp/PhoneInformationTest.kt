package io.github.gcbond.openhc.core.dmsdp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneInformationTest {
    private val info = PhoneInformation(5)
    private fun receive(type: Int, text: String) = info.update(type, text.toByteArray())

    @Test
    fun progressPreservesTrackButSongChangeDropsArtwork() {
        assertTrue(receive(515, """{"MediaData":{"Name":"Track","Artist":"Artist","TotalTime":65,"Status":2,"AlbumArtIcon":[-1,128]}}"""))
        assertTrue(receive(515, """{"ElapsedTime":69}"""))
        assertEquals(65L, info.media?.position)
        assertEquals(2, info.media?.status)
        assertContentEquals(byteArrayOf(-1, -128), info.media?.artwork)
        assertFalse("Track" in info.media.toString())
        assertTrue(receive(515, """{"MediaData":{"Name":"Next","Status":3}}"""))
        assertNull(info.media?.artwork)
        assertNull(info.media?.position)
        info.permissions(mapOf("MEDIA" to false))
        assertNull(info.media)
        assertFalse(receive(515, """{"MediaData":{"Name":"Next"}}"""))
        assertFalse(PhoneInformation(4).update(515, """{"MediaData":{}}""".toByteArray()))
    }

    @Test
    fun navigationHandlesDeltasAndFocusLoss() {
        val start = """{"type":"create","navData":{"Distance":"1.2公里","RoadName":"Next","ToDistance":2400,"NaviTurnMode":"03E7"}}"""
        assertTrue(receive(517, start))
        assertEquals(1200, info.navigation?.distance)
        assertNull(info.navigation?.turnCode)
        assertTrue(receive(517, """{"type":"update","navData":{"Distance":800,"RemainingTime":7}}"""))
        assertEquals(800, info.navigation?.distance)
        assertEquals(2400, info.navigation?.remainingMeters)
        assertEquals("Next", info.navigation?.road)
        assertTrue(receive(503, """{"navFocus":"HICAR_STOP"}"""))
        assertNull(info.navigation)
        assertFalse(receive(517, start))
        assertTrue(receive(503, """{"navFocus":"HICAR"}"""))
        assertTrue(receive(517, start))
        assertTrue(receive(517, """{"type":"remove"}"""))
        assertNull(info.navigation)
        assertFalse(receive(517, "{"))
        assertFalse(PhoneInformation(1).update(517, start.toByteArray()))
    }
}
