package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.dmsdp.DmsdpAction
import io.github.gcbond.openhc.core.dmsdp.DmsdpChannel
import io.github.gcbond.openhc.core.dmsdp.DmsdpEvent
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 手机数据连接接进编排器：先在车机 IP 上绑端口、端口交给 dmsdp 层告诉手机之后才去连，连上的字节交给 dmsdp，
 * 数据推成 [SessionEvent.PhoneData]，这条连接出错或被关只影响数据通道，会话结束时一起关掉。
 */
class PhoneDataWiringTest {

    private class Driver {
        val layers = FakeLayers()
        val session = ReceiverSession(Synthetic.config(), AccessUnitSink { }, layers)
        val now = 1_000L
        val listens = HashMap<SessionChannel, SessionAction.Listen>()

        init {
            layers.nearby.onFeed = { text ->
                when (text) {
                    "auth?" -> listOf(NearbyOutput.HandshakeCompleted(true), Synthetic.authRequest())
                    "dmsdp?" -> listOf(Synthetic.dmsdpRequest())
                    else -> emptyList()
                }
            }
            val original = layers.dmsdp.onFeed
            layers.dmsdp.onFeed = { channel, text ->
                when {
                    channel == DmsdpChannel.CONTROL && text == "port" -> listOf(DmsdpAction.BindPhoneData)
                    channel == DmsdpChannel.PHONE_DATA && text == "frame" -> listOf(DmsdpEvent.PhoneData(515, "{}".bytes()))
                    else -> original(channel, text)
                }
            }
        }

        fun record(outputs: List<SessionOutput>): List<SessionOutput> {
            for (o in outputs) if (o is SessionAction.Listen) listens[o.channel] = o
            return outputs
        }

        fun listening(channel: SessionChannel, port: Int) = record(session.onListening(listens.getValue(channel).id, port, now))
        fun accepted(channel: SessionChannel) = record(session.onAccepted(listens.getValue(channel).acceptId, Synthetic.PHONE_IP, now))
        fun data(channel: SessionChannel, text: String) =
            text.bytes().let { record(session.onData(listens.getValue(channel).acceptId, it, 0, it.size, now)) }

        fun toDeviceReady() {
            record(session.start(now))
            listening(SessionChannel.CONTROL, Synthetic.PORT)
            accepted(SessionChannel.CONTROL)
            data(SessionChannel.CONTROL, "auth?")
            listening(SessionChannel.AUTH, 40001)
            accepted(SessionChannel.AUTH)
            data(SessionChannel.AUTH, "hello")
            data(SessionChannel.AUTH, "done")
            data(SessionChannel.CONTROL, "dmsdp?")
            listening(SessionChannel.DMSDP_SESSION, 40002)
            accepted(SessionChannel.DMSDP_SESSION)
            data(SessionChannel.DMSDP_SESSION, "nego")
            listening(SessionChannel.DMSDP_CONTROL, 40003)
            accepted(SessionChannel.DMSDP_CONTROL)
            data(SessionChannel.DMSDP_CONTROL, "crypto")
        }

        /** 手机给了端口：返回车机绑的那个连接。 */
        fun bind(): SessionAction.BindTcp {
            val out = data(SessionChannel.DMSDP_CONTROL, "port")
            val bind = assertIs<SessionAction.BindTcp>(out.single())
            assertEquals(SessionChannel.PHONE_DATA, bind.channel)
            assertEquals(Synthetic.LOCAL_IP, bind.localHost)
            return bind
        }

        fun writes(outputs: List<SessionOutput>) = outputs.filterIsInstance<SessionAction.Write>().map { it.bytes.text() }
    }

    @Test
    fun bindsTellsThePhoneThenConnectsAndDeliversData() {
        val d = Driver()
        d.toDeviceReady()
        val bind = d.bind()
        val bound = d.session.onListening(bind.id, 52000, d.now)
        // 先在控制连接上告诉手机本机端口，再从这个端口去连手机。
        assertEquals(listOf("data-port:52000"), d.writes(bound))
        val connect = assertIs<SessionAction.ConnectBound>(bound.last())
        assertEquals(bind.id, connect.id)
        assertEquals(Synthetic.PHONE_IP, connect.host)
        assertEquals(41000, connect.port)

        d.session.onConnected(bind.id, d.now)
        assertTrue("dmsdp.onConnected(PHONE_DATA)" in d.layers.calls)
        val frame = "frame".bytes()
        val event = assertIs<SessionEvent.PhoneData>(d.session.onData(bind.id, frame, 0, frame.size, d.now).single())
        assertEquals(515, event.type)
        assertContentEquals("{}".bytes(), event.json)

        // 会话结束时一起关掉。
        val end = d.session.stop(d.now)
        assertTrue(end.filterIsInstance<SessionAction.Close>().any { it.id == bind.id })
    }

    @Test
    fun itsTroublesOnlyAffectTheDataChannel() {
        val d = Driver()
        d.toDeviceReady()
        val bind = d.bind()
        d.session.onListening(bind.id, 52000, d.now)
        d.session.onConnected(bind.id, d.now)
        val error = d.session.onIoError(bind.id, "连接被重置", d.now)
        assertTrue(error.filterIsInstance<SessionAction.Close>().any { it.id == bind.id })
        assertTrue("dmsdp.phoneDataFailed" in d.layers.calls)
        assertFalse(d.session.isEnded)

        // 手机再给端口：重新绑一个新的。
        val again = d.bind()
        assertTrue(again.id != bind.id)
        d.session.onListening(again.id, 52001, d.now)
        d.session.onConnected(again.id, d.now)
        d.session.onClosed(again.id, d.now)
        assertTrue("dmsdp.onClosed(PHONE_DATA)" in d.layers.calls)
        assertFalse(d.session.isEnded)
    }
}
