package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.MicEvent
import io.github.gcbond.openhc.core.dmsdp.audio.MicStreamListener
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VirtualModemFlowTest {
    private val phone = Phone()
    private val micEvents = mutableListOf<MicEvent>()
    private val listener = object : MicStreamListener {
        override fun onMicEvent(event: MicEvent) {
            micEvents.add(event)
        }
    }
    private var session = connect()

    private fun connect(udp: Boolean = false): DmsdpSession {
        val config = DmsdpConfig(
            host = Synthetic.host(), deviceId = Synthetic.SELF_ID, bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP, phoneIp = Synthetic.PHONE_IP,
            speaker = DmsdpConfig.Speaker(), mic = DmsdpConfig.Mic(), virtualModem = DmsdpConfig.VirtualModem(),
        )
        val receiver = DmsdpSession(config, Synthetic.KEY, SequenceRandom(), micListener = listener)
        receiver.feed(DmsdpChannel.SESSION, hex(CrossVectors.SESSION_NEG_REQUEST))
        receiver.controlListenerReady(40001)
        receiver.onConnected(DmsdpChannel.CONTROL, 100_000L)
        val select = if (udp) "UdpKA: 1\r\nUdpKAport: 52000\r\n" else ""
        receiver.feed(DmsdpChannel.CONTROL, phone.plainFrame(CRYPTO_SELECT + select + "\r\n"), 100_000L)
        return receiver
    }

    private fun request(
        method: String,
        extra: String,
        body: String = "",
        type: Int = 9,
        id: Int = -42,
        service: String = "virmodemmic1",
    ): List<DmsdpOutput> {
        val headers = "$method * DMSDP/1.0\r\nCSeq: 7\r\nServiceID: $service\r\n" +
            "ServiceType: $type\r\nDataSessionID: $id\r\nSimple: 1\r\n$extra"
        return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(headers + "Content-Length: " + body.length + "\r\n\r\n" + body))
    }

    private fun startCall(id: Int = -42) {
        request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n", id = id)
        session.virtualModemMicReady(42000)
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=42002--1\r\n", id = id)
        assertTrue(session.virtualModemUplinkActive)
    }

    private fun callState(value: Int, module: Long = 1) =
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(module, 504, """{"callState":$value}""".toByteArray()))

    private fun assertStopped(outputs: List<DmsdpOutput>) {
        assertTrue(DmsdpAction.CloseVirtualModemMic in outputs)
        assertFalse(session.virtualModemUplinkActive)
        assertTrue(session.sendMicAudio(ByteArray(100), 0, 100, 110_001L).isEmpty())
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun confirmedCallEndsOnIdleEvenWithoutTeardown() {
        startCall()
        callState(2)
        session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 505, """{"voiceState":0}""".toByteArray()))
        assertTrue(session.virtualModemUplinkActive)
        assertStopped(callState(0, module = 4))
        callState(0)
        request("TEARDOWN", "")
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
        callState(2)
        startCall()
        callState(0)
        assertFalse(session.virtualModemUplinkActive)
        assertEquals(2, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun oldIdleDoesNotStopANewUnconfirmedUplink() {
        startCall()
        callState(0)
        assertTrue(session.virtualModemUplinkActive)
        callState(2)
        startCall(-43)
        callState(1)
        callState(0)
        assertTrue(session.virtualModemUplinkActive)
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun controlLossStopsUplinkWithoutWaitingForCallState() {
        startCall()
        assertStopped(session.onClosed(DmsdpChannel.CONTROL, 100_010L))
        session.close()
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
    }

    @Test
    fun keepAliveTimeoutStopsUplinkAndRefusesLateStart() {
        for (udp in listOf(false, true)) {
            session = connect(udp)
            micEvents.clear()
            startCall()
            val ticks = if (udp) 162 else 10
            val timeout = (1..ticks).flatMap { session.onTick(100_000L + it * 1_000L) }
            assertTrue(timeout.any { it is DmsdpEvent.KeepAliveTimeout })
            assertStopped(timeout)
            val retry = request("SET_PARAMETER", "", "msdp_trigger_method: OPTIONS\r\n")
            assertFalse(DmsdpAction.OpenVirtualModemMic in retry)
            assertEquals(1, micEvents.filterIsInstance<MicEvent.Started>().size)
        }
    }

    private fun startVoice() {
        val params = "ParaAudio: SampleRate=16000;Format=16;ChannelNum=1;Codec=1\r\n"
        request("SET_PARAMETER", params, "msdp_trigger_method: OPTIONS\r\n", 2, 43, "mic1")
        request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=50000--1\r\n", type = 2, id = 43, service = "mic1")
        session.micListenerReady(41000)
        session.onConnected(DmsdpChannel.MIC, 100_001L)
    }

    @Test
    fun restoreOnlyStillConnectedVoiceStreamAfterHangup() {
        startCall()
        callState(2)
        startVoice()
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Started>().size)
        callState(0)
        assertEquals(listOf("-42", "43"), micEvents.filterIsInstance<MicEvent.Started>().map { it.parameters.dataSessionId })
        startCall(-43)
        session.onClosed(DmsdpChannel.MIC, 100_010L)
        assertEquals(1, micEvents.filterIsInstance<MicEvent.Stopped>().size)
        assertTrue(session.virtualModemUplinkActive)
        callState(2)
        callState(0)
        assertTrue(micEvents.last { it is MicEvent.Started || it is MicEvent.Stopped } is MicEvent.Stopped)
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
    fun explicitInvalidTeardownCannotTargetTheCurrentCall() {
        startCall()
        fun teardown(headers: String): List<DmsdpOutput> {
            val message = "TEARDOWN * DMSDP/1.0\r\nCSeq: 8\r\nServiceID: virmodemmic1\r\n" +
                headers + "Content-Length: 0\r\n\r\n"
            return session.feed(DmsdpChannel.CONTROL, phone.encryptedText(message))
        }
        for (headers in listOf("DataSessionID: invalid\r\n", "DataSessionID: -99\r\n", "ServiceType: 10\r\n")) {
            assertFalse(DmsdpAction.CloseVirtualModemMic in teardown(headers))
            assertTrue(session.virtualModemUplinkActive)
        }
        assertStopped(teardown(""))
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
