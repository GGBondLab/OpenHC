package io.github.gcbond.openhc.core.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 融合档在配置里和经典/镜像互斥，并一路带到握手、设备会话和无线 WiFi 阶段。 */
class FusionDesktopConfigTest {

    @Test
    fun desktopModeKeyRoundTripsAndUnknownFallsBackToClassic() {
        for (mode in DesktopMode.entries) assertEquals(mode, DesktopMode.fromKey(mode.key))
        assertEquals(DesktopMode.CLASSIC, DesktopMode.fromKey(null))
        assertEquals(DesktopMode.CLASSIC, DesktopMode.fromKey("unknown"))
        assertEquals(null to 2 to 3, DesktopMode.CLASSIC.desktopId to DesktopMode.FUSION.desktopId to DesktopMode.MIRROR.desktopId)
    }

    @Test
    fun wiredFusionEnablesHandshakeDeclarationAndDeviceManagementChannel() {
        val config = Synthetic.config(fusionDesktop = true)
        assertTrue(config.authConfig().fusionDesktop)
        assertFalse(config.authConfig().mirror)
        assertTrue(config.dmsdpConfig(Synthetic.PHONE_IP).fusionManagement)
        assertFailsWith<IllegalArgumentException> { Synthetic.config(mirror = true, fusionDesktop = true) }
    }

    @Test
    fun wirelessFusionMatchesBothBluetoothAndWifiPhases() {
        val config = WirelessSynthetic.config(fusionDesktop = true)
        assertTrue(config.authConfig(WirelessSynthetic.PIN).fusionDesktop)
        val phase = config.wifiPhaseConfig("127.0.0.1")
        assertTrue(phase.fusionDesktop)
        assertTrue(phase.dmsdpConfig("127.0.0.1").fusionManagement)
        assertEquals(true, phase.authConfig().fusionDesktop)
        assertFailsWith<IllegalArgumentException> {
            WirelessSynthetic.config(mirror = true, fusionDesktop = true)
        }
    }
}
