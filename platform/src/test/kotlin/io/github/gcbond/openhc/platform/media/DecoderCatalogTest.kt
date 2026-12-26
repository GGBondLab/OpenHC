package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.platform.media.DecoderCatalog.Candidate
import io.github.gcbond.openhc.platform.media.DecoderCatalog.Size
import kotlin.test.Test
import kotlin.test.assertEquals

class DecoderCatalogTest {
    @Test
    fun portraitHardwareTrialComesAfterNativeHardwareButBeforeSoftware() {
        val trial = DecoderCatalog.size(1200, 2560, true) { w, h -> w <= 3840 && h <= 2160 }
        assertEquals(Size.PORTRAIT_TRIAL, trial)
        val software = Candidate("software", false, Size.SUPPORTED, false)
        val native = Candidate("hardware", true, Size.SUPPORTED, false)
        val portrait = Candidate("portrait", true, trial, false)
        val unsupported = Candidate("small", true, Size.UNSUPPORTED, false)
        assertEquals(
            listOf(native, portrait, software, unsupported),
            listOf(software, unsupported, portrait, native).sortedWith(DecoderCatalog.order),
        )
    }

    @Test
    fun noTrialForOversizeLandscapeOrSoftware() {
        val supports = { w: Int, h: Int -> w <= 3840 && h <= 2160 }
        assertEquals(Size.SUPPORTED, DecoderCatalog.size(1080, 1920, true, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(1200, 4096, true, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(1200, 2560, false, supports))
        assertEquals(Size.UNSUPPORTED, DecoderCatalog.size(2560, 1200, true) { w, h -> w < h })
    }
}
