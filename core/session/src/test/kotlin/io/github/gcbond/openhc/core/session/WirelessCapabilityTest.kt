package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.dmsdp.DmsdpConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WirelessCapabilityTest {
    private fun wireless(mask: Int, mic: MicSettings?) = WirelessReceiverConfig(
        Synthetic.IDENTITY, Synthetic.BLUETOOTH, DisplaySettings(1280, 720, 30, 160, 1.0),
        Synthetic.config().trustStore, audio = AudioSettings(), mic = mic,
        phoneData = DmsdpConfig.PhoneData(mask), dayNight = "night",
    )

    @Test
    fun wifiKeepsSelectedCapabilities() {
        val both = wireless(5, MicSettings())
        assertEquals("night", both.authDeviceInfo()["DAY_NIGHT_MODE"])
        val config = both.wifiPhaseConfig(Synthetic.LOCAL_IP).dmsdpConfig(Synthetic.PHONE_IP)
        assertNotNull(config.mic)
        assertNotNull(config.virtualModem)
        assertEquals(5, config.phoneData?.subscribeMask)
        val media = wireless(1, null)
        assertEquals("night", media.authDeviceInfo()["DAY_NIGHT_MODE"])
        assertEquals("night", media.wifiPhaseConfig(Synthetic.LOCAL_IP).dayNight)
        val limited = media.wifiPhaseConfig(Synthetic.LOCAL_IP).dmsdpConfig(Synthetic.PHONE_IP)
        assertNull(limited.mic)
        assertNull(limited.virtualModem)
    }
}
