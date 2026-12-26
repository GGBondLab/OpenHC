package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VirtualModemFlowTest {
    private val phone = Phone()
    private val session = encryptedSession(Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())).first

    private fun request(method: String, extra: String, body: String = "", type: Int = 9): List<DmsdpOutput> {
        val headers = "$method * DMSDP/1.0\r\nCSeq: 7\r\nServiceID: virmodemmic1\r\n" +
            "ServiceType: $type\r\nDataSessionID: -42\r\nSimple: 1\r\n$extra"
        return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + "Content-Length: " + body.length + "\r\n\r\n" + body))
    }

    @Test
    fun newSpeakerRequestPrecedesFirstDatagramAndClosesTheSameStream() {
        val events = mutableListOf<AudioEvent>()
        val listener = object : AudioStreamListener {
            override fun onAudioEvent(event: AudioEvent) {
                events.add(event)
            }
        }
        val config = Synthetic.config(virtualModem = DmsdpConfig.VirtualModem())
        val receiver = encryptedSession(config, audio = listener).first
        fun trigger(method: String): List<DmsdpOutput> {
            val body = "msdp_trigger_method: $method\r\n"
            val headers = "SET_PARAMETER * DMSDP/1.0\r\nCSeq: 8\r\nServiceID: virmodemspeaker1\r\n" +
                "ServiceType: 10\r\nDataSessionID: -44\r\nSimple: 1\r\nContent-Length: " + body.length + "\r\n\r\n"
            return receiver.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + body))
        }
        assertTrue(DmsdpAction.OpenVirtualModemSpeakers in trigger("OPTIONS"))
        val stream = events.filterIsInstance<AudioEvent.Requested>().single().stream
        assertTrue(stream.virtualModem)
        receiver.virtualModemSpeakersReady(42004)
        receiver.onConnected(DmsdpChannel.VIRMODEM_SPEAKER, 100010L)
        trigger("TEARDOWN")
        assertSame(stream, events.filterIsInstance<AudioEvent.PeerClosed>().single().stream)
    }

    @Test
    fun capabilityRequiresEnabledModem() {
        fun query(target: DmsdpSession): Boolean {
            val message = """{"service":"virtualModem","subService":"capability","command":1}"""
            val data = phone.encryptedRecord(1, 523, message.toByteArray())
            return target.feed(DmsdpChannel.CONTROL, data).any { it is DmsdpEvent.VirtualModemCapabilityAnswered }
        }
        assertFalse(query(encryptedSession().first))
        assertTrue(query(session))
    }

    @Test
    fun onlySendAfterValidSetupAndStopOnTeardown() {
        val options = "msdp_trigger_method: OPTIONS\r\n"
        assertFalse(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options, 10))
        assertTrue(DmsdpAction.OpenVirtualModemMic in request("SET_PARAMETER", "", options))
        session.virtualModemMicReady(42000)
        fun setup(port: Int) = request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=$port--1\r\n")
        request("SETUP", "Transport: RTP/AVP/TCP;unicast;client_port=42002--1\r\n")
        assertFalse(session.virtualModemUplinkActive)
        setup(0)
        assertFalse(session.virtualModemUplinkActive)
        setup(42002)
        assertTrue(session.virtualModemUplinkActive)
        val packet = session.sendMicAudio(ByteArray(100), 0, 100, 100010L)
            .filterIsInstance<DmsdpAction.SendVirtualModemMic>().first()
        assertEquals(42002, packet.port)
        request("SET_PARAMETER", "", "msdp_trigger_method: TEARDOWN\r\n")
        assertFalse(session.virtualModemUplinkActive)
    }
}
