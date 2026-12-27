package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.Base64
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FusionManagementChannelTest {

    private fun fusionSession(
        hardwareProfile: DmsdpConfig.HardwareProfile = DmsdpConfig.HardwareProfile(
            carModel = "TestModel",
            manufacturer = "ExampleCorp",
            centralControlModel = "TestCtrl",
            osVersion = "10",
            cpu = "qcom",
            ram = "8.0GB",
            rom = "128.0GB",
            compileOsTime = "2026-01-01 00:00:00",
            screenSize = "12.8",
            screenMetrics = "1920x990",
            linuxKernel = "4.14.117",
        ),
    ): Pair<DmsdpSession, Phone> {
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            display = Synthetic.DISPLAY,
            fusionManagement = true,
            hardwareProfile = hardwareProfile,
        )
        return encryptedSession(config = config).first to Phone()
    }

    @Test
    fun fusionCmdId1RepliesExactFiveMessageBundleOnce() {
        val (session, phone) = fusionSession()

        val out1 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, "1".encodeToByteArray()),
        )
        assertTrue(out1.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
        val sentRecords = out1.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(5, sentRecords.size, "cmdId=1 须依次回 5 条：1(硬件)/6/9/10(裸壁纸)/10(融合)")
        assertTrue(sentRecords.all { it.module == 1L && it.type == 17 })

        val payloads = sentRecords.map { JsonCodec.parseObject(it.data.decodeToString(), "reply") }

        // 1. 硬件信息：17 键扁平全字符串，无 version/info 包装
        val hw = payloads[0]
        val expectedKeys = setOf(
            "cmdId", "hardwareVersion", "fingerprintVersion",
            "carModel", "manufacturer", "centralControlModel", "osVersion",
            "cpu", "ram", "rom", "compileOsTime", "screenSize", "screenMetrics",
            "linuxKernel", "btChip", "wifiChip", "hash",
        )
        assertEquals(expectedKeys, hw.keys, "cmdId=1 硬件信息必须正好包含 17 个扁平键")
        assertTrue(hw.values.all { it is JsonPrimitive && it.isString }, "17 个键的值必须全为字符串")
        assertEquals("1", (hw["cmdId"] as JsonPrimitive).content)
        assertEquals("4.0", (hw["hardwareVersion"] as JsonPrimitive).content)
        assertEquals("1.0", (hw["fingerprintVersion"] as JsonPrimitive).content)
        assertEquals("ExampleCorp", (hw["manufacturer"] as JsonPrimitive).content)
        assertEquals("", (hw["btChip"] as JsonPrimitive).content)
        val hash = (hw["hash"] as JsonPrimitive).content
        assertEquals(64, hash.length, "hash 必须为 64 字符")
        assertTrue(hash.all { it in '0'..'9' || it in 'A'..'F' }, "hash 必须为全大写 HEX，实际: $hash")
        assertEquals("", FusionManagementChannel.sha256Hex(""), "空串必须返回空串")

        // 2. cmdId=6
        assertEquals("""{"cmdId":"6"}""", sentRecords[1].data.decodeToString())
        // 3. cmdId=9
        assertEquals("""{"cmdId":"9"}""", sentRecords[2].data.decodeToString())
        // 4. cmdId=10 裸壁纸包
        assertEquals("""{"cmdId":"10"}""", sentRecords[3].data.decodeToString())
        // 5. cmdId=10 融合包（布尔 true，无 version/info）
        assertEquals(setOf("cmdId", "isSupportBackEvent", "isSupportInCallEvent"), payloads[4].keys)
        assertEquals("10", (payloads[4]["cmdId"] as JsonPrimitive).content)
        assertEquals(true, (payloads[4]["isSupportBackEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals(true, (payloads[4]["isSupportInCallEvent"] as JsonPrimitive).booleanOrNull)
        assertEquals("1", out1.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)

        // 手机紧接着再发 {"cmdId":"1","version":"2.0"} 不应重复回五包
        val outDup = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(outDup.filterIsInstance<DmsdpAction.Send>().isEmpty())
        assertTrue(!outDup.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
    }

    @Test
    fun fusionCmdId2RepliesNetworkInfoWithVerifiedCarAndPhoneIps() {
        val (session, phone) = fusionSession()

        val out2 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"2","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out2.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().replyQueued)
        val sent2 = out2.filterIsInstance<DmsdpAction.Send>()
            .flatMap { DeviceRecords.parseAll(phone.openControlFrame(it.bytes)) }
        assertEquals(1, sent2.size)
        val netObj = JsonCodec.parseObject(sent2.single().data.decodeToString(), "net")
        assertEquals("2", (netObj["cmdId"] as JsonPrimitive).content)
        assertEquals("4.0", (netObj["version"] as JsonPrimitive).content)
        val info = assertIs<JsonObject>(netObj["info"])
        assertEquals(Synthetic.LOCAL_IP, (info["carIp"] as JsonPrimitive).content)
        assertEquals(Synthetic.PHONE_IP, (info["phoneIp"] as JsonPrimitive).content)

        // cmdId=5 是 528 列表 socket，顶层 port 必须解析为 FusionSocketPortAnnounced
        val out5 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"5","port":45125}""".encodeToByteArray()),
        )
        val announced5 = out5.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().single()
        assertEquals("5", announced5.cmdId)
        assertEquals(45125, announced5.port)

        // cmdId=3/4 是 日志通道，cmdId=9 是文件共享确认：均只记日志，不触发列表 socket 端口通告
        val out3 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"3","version":"2.0","info":{"port":45123}}""".encodeToByteArray()),
        )
        assertTrue(out3.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().isEmpty())
        assertEquals("3", out3.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)

        val out9 = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"9"}""".encodeToByteArray()),
        )
        assertTrue(out9.filterIsInstance<DmsdpEvent.FusionSocketPortAnnounced>().isEmpty())
        assertEquals("9", out9.filterIsInstance<DmsdpEvent.FusionManagementMessage>().single().cmdId)
    }

    @Test
    fun disabledFusionManagementLeavesType17Untouched() {
        val (session, _) = encryptedSession()
        val phone = Phone()
        val out = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 17, """{"cmdId":"1","version":"2.0"}""".encodeToByteArray()),
        )
        assertTrue(out.filterIsInstance<DmsdpAction.Send>().isEmpty())
        assertEquals(1, out.filterIsInstance<DmsdpEvent.UnhandledDeviceData>().size)
    }

    @Test
    fun fusionDesktop528And529And532Protocol() {
        val config = DmsdpConfig(
            host = Synthetic.host(),
            deviceId = Synthetic.SELF_ID,
            bluetoothMac = Synthetic.MAC,
            localIp = Synthetic.LOCAL_IP,
            phoneIp = Synthetic.PHONE_IP,
            fusionManagement = true,
        )
        val (session, _) = encryptedSession(config = config)
        val phone = Phone()

        // 528 应用列表请求：默认带 RequestCode=-57（无缓存），也支持指定 0 或 null
        val req528 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppsListRequest("00010001").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(528, req528.type)
        assertEquals("""{"RequestData":"all","RequestCaller":"00010001","RequestCode":-57}""", req528.data.decodeToString())

        val req528Cached = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppsListRequest("00010001", requestCode = 0).only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals("""{"RequestData":"all","RequestCaller":"00010001","RequestCode":0}""", req528Cached.data.decodeToString())

        // 528 回执：解析 ReceiptAction 并原样保留完整报文与字节，不臆测未公开字段，不伪造回复
        val raw528 = """{"ReceiptAction":"ok","UnknownAppsPayload":[{"pkg":"com.example.map","icon":"BASE64_SAMPLE"}]}"""
        val out528 = session.feed(DmsdpChannel.CONTROL, phone.encryptedRecord(1, 528, raw528.toByteArray()))
        val ev528 = out528.only<DmsdpEvent.AppsListReceived>()
        assertEquals(raw528, ev528.rawPreview)
        assertEquals("ok", ev528.receiptAction)
        assertContentEquals(raw528.toByteArray(), ev528.data)
        assertTrue(out528.none { it is DmsdpAction.Send })

        // 529 应用启动请求：按规格发 RequestApp{Action:"start",AppPackage}
        val req529 = DeviceRecords.parseAll(
            phone.openControlFrame(session.sendAppOperation("com.example.music").only<DmsdpAction.Send>().bytes),
        ).single()
        assertEquals(529, req529.type)
        assertEquals("""{"RequestApp":{"Action":"start","AppPackage":"com.example.music"}}""", req529.data.decodeToString())

        // 529 回包：解析 RespCode（100000 成功 / 100001・100002 失败），并保留原文
        val out529Ok = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 529, """{"RequestAppResp":{"RespCode":100000,"AppPackage":"com.example.music","Description":"success"}}""".toByteArray()),
        )
        val ev529Ok = out529Ok.only<DmsdpEvent.AppOperationResult>()
        assertEquals(100000, ev529Ok.respCode)
        assertEquals("com.example.music", ev529Ok.appPackage)
        assertEquals("success", ev529Ok.description)
        assertEquals("AppOperationResult(respCode=100000)", ev529Ok.toString())
        assertTrue(out529Ok.none { it is DmsdpAction.Send })

        val out529Fail = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 529, """{"RequestAppResp":{"RespCode":100002,"AppPackage":"com.missing.app"}}""".toByteArray()),
        )
        assertEquals(100002, out529Fail.only<DmsdpEvent.AppOperationResult>().respCode)

        // 532 双形态（ProjectAction 与 AuthorizedData，兼容嵌套与字符串化 JSON）：本层只解析，不自动回包
        val out532Fg = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"ProjectAction":{"Background":false,"RespCode":"100000"}}""".toByteArray()),
        )
        val ev532Fg = out532Fg.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(false, ev532Fg.background)
        assertEquals("ProjectAction", ev532Fg.form)
        assertEquals("100000", ev532Fg.respCode)
        assertFalse(ev532Fg.stringified)
        assertTrue(out532Fg.none { it is DmsdpAction.Send })

        val out532BgStr = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"ProjectAction":"{\"Background\":true,\"RespCode\":\"100000\"}"}""".toByteArray()),
        )
        val ev532BgStr = out532BgStr.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(true, ev532BgStr.background)
        assertEquals("ProjectAction", ev532BgStr.form)
        assertTrue(ev532BgStr.stringified)
        assertTrue(out532BgStr.none { it is DmsdpAction.Send })

        // AuthorizedData：Authorized=true -> background=true（回融合页），false -> background=false（拉投屏页）
        val out532AuthTrue = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"AuthorizedData":"{\"Authorized\":true}"}""".toByteArray()),
        )
        val ev532AuthTrue = out532AuthTrue.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(true, ev532AuthTrue.background)
        assertEquals(true, ev532AuthTrue.authorized)
        assertEquals("AuthorizedData", ev532AuthTrue.form)
        assertTrue(ev532AuthTrue.stringified)
        assertTrue(out532AuthTrue.none { it is DmsdpAction.Send })

        val out532AuthFalse = session.feed(
            DmsdpChannel.CONTROL,
            phone.encryptedRecord(1, 532, """{"AuthorizedData":{"Authorized":false}}""".toByteArray()),
        )
        val ev532AuthFalse = out532AuthFalse.only<DmsdpEvent.ScreenCastBackgroundChanged>()
        assertEquals(false, ev532AuthFalse.background)
        assertEquals(false, ev532AuthFalse.authorized)
        assertEquals("AuthorizedData", ev532AuthFalse.form)
        assertFalse(ev532AuthFalse.stringified)
        assertTrue(out532AuthFalse.none { it is DmsdpAction.Send })
    }
}

class FusionAppSocketProbeTest {

    private val key = ByteArray(16) { (0x10 + it).toByte() }
    private val iv12 = ByteArray(12) { (0xA0 + it).toByte() }

    private fun buildFrame(type: Int, len: Int, iv: ByteArray, ct: ByteArray): ByteArray {
        val out = ByteArray(8 + iv.size + ct.size)
        out[0] = (type ushr 24).toByte()
        out[1] = (type ushr 16).toByte()
        out[2] = (type ushr 8).toByte()
        out[3] = type.toByte()
        out[4] = (len ushr 24).toByte()
        out[5] = (len ushr 16).toByte()
        out[6] = (len ushr 8).toByte()
        out[7] = len.toByte()
        System.arraycopy(iv, 0, out, 8, iv.size)
        System.arraycopy(ct, 0, out, 8 + iv.size, ct.size)
        return out
    }

    @Test
    fun decryptsAesGcmFrameSplitAcrossTcpChunksAndObservesJson() {
        val plain = """{"Apps":[{"packageName":"com.huawei.hmos.maps.app","name":"花瓣地图"}]}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv12))
        val ct = cipher.doFinal(plain.encodeToByteArray())
        val frame = buildFrame(type = 528, len = ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(key)
        val part1 = probe.feed(frame, 0, 15)
        assertTrue(part1.frames.isEmpty())
        assertTrue(part1.rawChunkBase64.isNotEmpty())
        assertEquals(15, part1.bufferedBytes)

        val part2 = probe.feed(frame, 15, frame.size - 15)
        assertEquals(1, part2.frames.size)
        val parsed = part2.frames.single()
        assertEquals(528, parsed.frameType)
        assertEquals(ct.size, parsed.frameLen)
        assertEquals(Base64.encode(iv12), parsed.ivBase64)

        val gcmAttempt = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }
        assertTrue(gcmAttempt.succeeded)
        assertTrue(gcmAttempt.looksLikeText)
        assertEquals(plain, gcmAttempt.plaintextText)
        assertNotNull(gcmAttempt.jsonObservation)
        assertTrue("Apps:array(1" in gcmAttempt.jsonObservation!!)
        assertTrue("packageName" in gcmAttempt.jsonObservation!!)
    }

    @Test
    fun decryptsAesCtrJ0OneWhenLenIncludes12ByteIv() {
        val plain = """[{"pkg":"com.example.music","title":"音乐"}]"""
        val iv16 = ByteArray(16).also {
            System.arraycopy(iv12, 0, it, 0, 12)
            it[15] = 1
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
        val ct = cipher.doFinal(plain.encodeToByteArray())
        val frame = buildFrame(type = 528, len = 12 + ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(key)
        val report = probe.feed(frame)
        assertEquals(1, report.frames.size)
        val parsed = report.frames.single()
        assertEquals("含12B_IV", parsed.lenMeaning)

        val gcm = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }
        assertFalse(gcm.succeeded)
        assertNotNull(gcm.error)

        val ctr = parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_CTR_J0_ONE }
        assertTrue(ctr.succeeded)
        assertTrue(ctr.looksLikeText)
        assertEquals(plain, ctr.plaintextText)
    }

    @Test
    fun wrongKeyStillRecordsAllAttemptsWithoutThrowing() {
        val wrongKey = ByteArray(16) { 0x7F }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv12))
        val ct = cipher.doFinal("""{"k":"v"}""".encodeToByteArray())
        val frame = buildFrame(type = 528, len = ct.size, iv = iv12, ct = ct)

        val probe = FusionAppSocketProbe(wrongKey)
        val report = probe.feed(frame)
        assertEquals(1, report.frames.size)
        val parsed = report.frames.single()
        assertEquals(FusionAppSocketProbe.CipherMode.DEFAULT_ORDER.size, parsed.attempts.size)
        assertFalse(parsed.attempts.first { it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 }.succeeded)
        assertEquals(Base64.encode(frame), parsed.rawFrameBase64)
        probe.clear()
    }
}
