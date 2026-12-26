package io.github.gcbond.openhc.core.dmsdp

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 手机数据通道：订阅、管理消息握手（module 1 / type 17）和加密的数据连接。数据全是合成的。 */
class PhoneDataTest {

    private val phone = Phone()

    private fun config(phoneData: DmsdpConfig.PhoneData? = DmsdpConfig.PhoneData(subscribeMask = 1), fileShare: DmsdpConfig.FileShare? = null) =
        DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            fileShare = fileShare,
            phoneData = phoneData,
        )

    private fun session(phoneData: DmsdpConfig.PhoneData? = DmsdpConfig.PhoneData(subscribeMask = 1), fileShare: DmsdpConfig.FileShare? = null) =
        encryptedSession(config = config(phoneData, fileShare)).first

    private fun DmsdpSession.record(type: Int, text: String) =
        feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, type, text.toByteArray()), 0)

    /** 车机经控制连接发的设备记录：(type, 文本)。 */
    private fun records(outputs: List<DmsdpOutput>): List<Pair<Int, String>> =
        outputs.sends(DmsdpChannel.CONTROL).map { frame ->
            val record = DeviceRecords.parseAll(phone.openControlFrame(frame)).single()
            assertEquals(1L, record.module)
            record.type to String(record.data)
        }

    /** 手机侧：`LE32 类型 ‖ LE32 长度 ‖ IV ‖ AES-128-GCM(明文) ‖ 标签`。 */
    private fun dataFrame(type: Int, json: String, key: ByteArray = Synthetic.KEY, iv: ByteArray = ByteArray(12) { (it + 1).toByte() }): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val payload = iv + cipher.doFinal(json.toByteArray())
        return le32(type) + le32(payload.size) + payload
    }

    private fun le32(value: Int) = byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte())

    /** 走完握手、端口和连接，返回已连上数据连接的会话。 */
    private fun connected(): DmsdpSession {
        val session = session()
        session.record(17, "{\"cmdId\":\"2\",\"version\":\"2.0\"}")
        assertIs<DmsdpAction.BindPhoneData>(session.record(17, "{\"cmdId\":\"5\",\"port\":41000}").single())
        val bound = session.phoneDataBound(52000)
        assertEquals(listOf(17 to "{\"cmdId\":\"5\",\"port\":52000}"), records(bound))
        assertEquals(41000, assertIs<DmsdpAction.ConnectPhoneData>(bound.last()).port)
        assertTrue(session.onConnected(DmsdpChannel.PHONE_DATA, 0).events().single() is DmsdpEvent.PhoneDataNote)
        return session
    }

    @Test
    fun legacyPeerCanSubscribeBeforeAnyNetworkQuery() {
        val session = session(DmsdpConfig.PhoneData(5))
        val display = phone.encryptedRecord(5, -1, hex("e5ff"))
        val sent = records(session.feed(DmsdpChannel.CONTROL, display))
        assertEquals(listOf(514 to """{"RequestAAData":5}"""), sent)
        assertTrue(records(session.record(17, "2")).none { it.first == 514 })
        assertIs<DmsdpEvent.PhoneData>(session.record(503, "{}").single())
        assertIs<DmsdpEvent.PhoneData>(session.record(517, "{}").single())
    }

    @Test
    fun navigationOnlyDoesNotExposeSongsOrOtherData() {
        val session = session(DmsdpConfig.PhoneData(4))
        assertTrue(session.record(515, "{}").isEmpty())
        assertIs<DmsdpEvent.PhoneData>(session.record(517, "{}").single())
        assertTrue("private" !in session(null).record(515, "private").toString())
    }

    @Test
    fun networkQueryIsAnsweredOnceThenAnnouncedAndSubscribed() {
        val session = session()
        // 旧格式单字节「1」「2」，再来 JSON 的 2：只回一轮。
        assertTrue(records(session.record(17, "1")).isEmpty())
        val first = session.record(17, "2")
        assertEquals(
            listOf(
                17 to "{\"cmdId\":\"2\",\"version\":\"3.0\",\"info\":{\"carIp\":\"192.0.2.10\",\"phoneIp\":\"192.0.2.20\"}}",
                17 to "{\"cmdId\":\"6\"}",
                514 to "{\"RequestAAData\":1}",
            ),
            records(first),
        )
        assertTrue(records(session.record(17, "{\"cmdId\":2,\"version\":\"2.0\"}")).isEmpty())
    }

    @Test
    fun withFileShareTheNetworkReplyIsNotDuplicated() {
        val session = session(fileShare = DmsdpConfig.FileShare())
        val replies = records(session.record(17, "{\"cmdId\":\"2\"}"))
        assertEquals(listOf("2", "6"), replies.filter { it.first == 17 }.map { PhoneDataChannel.parseCommand(it.second.toByteArray())!!.first })
        assertEquals(listOf(514 to "{\"RequestAAData\":1}"), replies.filter { it.first == 514 })
    }

    @Test
    fun withoutTheOptionManagementMessagesStayUnhandled() {
        val session = session(phoneData = null)
        val event = assertIs<DmsdpEvent.UnhandledDeviceData>(session.record(17, "{\"cmdId\":\"2\"}").single())
        assertEquals(17, event.type)
        assertIs<DmsdpEvent.UnhandledDeviceData>(session.record(514, "{\"ResponseAAData\":{\"MEDIA\":true}}").single())
    }

    @Test
    fun disabledDataDoesNotSubscribeOnDisplayOrOpenPortsOrDeliverUnsolicitedUpdates() {
        val disabled = session(phoneData = null)
        val display = phone.encryptedRecord(5, -1, hex("e5ff"))
        val ready = disabled.feed(DmsdpChannel.CONTROL, display)
        assertTrue(ready.any { it is DmsdpEvent.DisplayPortAnnounced })
        assertTrue(records(ready).none { it.first == 514 })
        // 新旧手机可能直接发送端口、授权结果或信息。关闭时不据此建立数据连接或向上层交付。
        for ((type, text) in listOf(
            17 to """{"cmdId":5,"port":41001}""",
            514 to """{"ResponseAAData":{"MEDIA":true,"NAVIGATION":true}}""",
            515 to """{"MediaData":{"Name":"Example"}}""",
            517 to """{"type":"create","navData":{"Distance":200}}""",
            503 to """{"navFocus":"HICAR"}""",
        )) {
            assertIs<DmsdpEvent.UnhandledDeviceData>(disabled.record(type, text).single())
        }
    }

    @Test
    fun subscriptionReplyListsWhatThePhoneGives() {
        val session = session()
        val event = assertIs<DmsdpEvent.PhoneDataSubscription>(
            session.record(514, "{\"ResponseAAData\":{\"MEDIA\":true,\"NAVIGATION\":false,\"X\":\"y\"}}").single(),
        )
        assertEquals(mapOf("MEDIA" to true, "NAVIGATION" to false), event.granted)
        assertIs<DmsdpEvent.PhoneDataNote>(session.record(514, "[1]").single())
    }

    @Test
    fun framesAreDecryptedAcrossArbitrarySplits() {
        val session = connected()
        val stream = dataFrame(515, "{\"ElapsedTime\":12}") + dataFrame(517, "{}") + dataFrame(515, "{\"ElapsedTime\":80}")
        val events = ArrayList<DmsdpEvent>()
        for (piece in stream.toList().chunked(7)) {
            events += session.feed(DmsdpChannel.PHONE_DATA, piece.toByteArray(), 0).events()
        }
        assertEquals(2, events.size)
        val media = assertIs<DmsdpEvent.PhoneData>(events[0])
        assertEquals(515, media.type)
        assertContentEquals("{\"ElapsedTime\":12}".toByteArray(), media.json)
        assertEquals(515, assertIs<DmsdpEvent.PhoneData>(events[1]).type)
    }

    @Test
    fun aFrameUnderAnotherKeyIsReportedAndSkipped() {
        val session = connected()
        val wrong = dataFrame(515, "{\"ElapsedTime\":1}", key = ByteArray(16) { 0x55 })
        val note = assertIs<DmsdpEvent.PhoneDataNote>(session.feed(DmsdpChannel.PHONE_DATA, wrong, 0).single())
        assertTrue("解不开" in note.message)
        // 后面的帧照常收。
        assertIs<DmsdpEvent.PhoneData>(session.feed(DmsdpChannel.PHONE_DATA, dataFrame(515, "{}"), 0).single())
    }

    @Test
    fun aBadHeaderClosesOnlyTheDataConnection() {
        val session = connected()
        val outputs = session.feed(DmsdpChannel.PHONE_DATA, le32(515) + le32(3) + ByteArray(3), 0)
        assertEquals(DmsdpChannel.PHONE_DATA, assertIs<DmsdpAction.Close>(outputs.first()).channel)
        assertIs<DmsdpEvent.PhoneDataNote>(outputs.last())
        // 控制连接照常可用：手机换个端口还能重连。
        assertIs<DmsdpAction.BindPhoneData>(session.record(17, "{\"cmdId\":5,\"port\":\"41001\"}").single())
    }

    @Test
    fun aNewPortReplacesTheCurrentConnection() {
        val session = connected()
        val outputs = session.record(17, "{\"cmdId\":\"5\",\"port\":41002}")
        assertEquals(DmsdpChannel.PHONE_DATA, assertIs<DmsdpAction.Close>(outputs[0]).channel)
        assertTrue(assertIs<DmsdpEvent.PhoneDataNote>(outputs[1]).reset)
        assertIs<DmsdpAction.BindPhoneData>(outputs[2])
        assertEquals(41002, assertIs<DmsdpAction.ConnectPhoneData>(session.phoneDataBound(52001).last()).port)
    }

    @Test
    fun anInvalidPortIsOnlyNoted() {
        val session = session()
        assertIs<DmsdpEvent.PhoneDataNote>(session.record(17, "{\"cmdId\":\"5\",\"port\":0}").single())
        assertIs<DmsdpEvent.PhoneDataNote>(session.record(17, "{\"cmdId\":\"5\"}").single())
    }

    @Test
    fun failedBindOrConnectIsNotedAndALateBindIsClosed() {
        val session = session()
        session.record(17, "{\"cmdId\":\"5\",\"port\":41000}")
        assertIs<DmsdpEvent.PhoneDataNote>(session.phoneDataFailed("绑不上").single())
        // 已经放弃了，迟到的「绑好了」只要求关掉。
        assertEquals(DmsdpChannel.PHONE_DATA, assertIs<DmsdpAction.Close>(session.phoneDataBound(52000).single()).channel)
    }

    @Test
    fun directDataOnTheControlConnectionIsPassedThrough() {
        val session = session()
        val event = assertIs<DmsdpEvent.PhoneData>(session.record(515, "{\"MediaData\":{}}").single())
        assertEquals(515, event.type)
        assertEquals("PhoneData(515, 16 字节)", event.toString())
    }
}
