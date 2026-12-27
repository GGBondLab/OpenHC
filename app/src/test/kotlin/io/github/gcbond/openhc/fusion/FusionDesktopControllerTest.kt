package io.github.gcbond.openhc.fusion

import io.github.gcbond.openhc.core.dmsdp.FusionAppSocketProbe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 528 列表解析/合并、529 点击启动、532 前后台揭层/收回与返回图标墙。 */
class FusionDesktopControllerTest {

    private fun controller(
        fusion: Boolean = true,
        state: MutableStateFlow<FusionPresentation?> = MutableStateFlow(null),
    ) = FusionDesktopController(attempt = 1, fusionDesktop = fusion, presentation = state)

    private fun frameReport(type: Int, text: String) = FusionAppSocketProbe.FeedReport(
        rawChunkBytes = text.length,
        rawChunkBase64 = "",
        frames = listOf(
            FusionAppSocketProbe.FrameReport(
                seq = 1,
                frameType = type,
                frameLen = text.length,
                endian = "BE",
                lenMeaning = "含12B_IV",
                ivBase64 = "",
                ciphertextBytes = text.length,
                ciphertextBase64 = "",
                rawFrameBase64 = "",
                attempts = listOf(
                    FusionAppSocketProbe.DecryptAttempt(
                        mode = FusionAppSocketProbe.CipherMode.AES_GCM_128,
                        succeeded = true,
                        looksLikeText = true,
                        plaintextText = text,
                        plaintextBase64 = "",
                        jsonObservation = null,
                        error = null,
                    ),
                ),
            ),
        ),
        bufferedBytes = 0,
    )

    @Test
    fun parserReadsSdkFullAndDeltaListsWithIconsAndCleanNames() {
        val full = """{"RequestAppResp":{"TotalNum":2,"App":[
            {"AppPackage":"com.example.map","AppName":"地图 · HUAWEI HiCar","AppIcon":[-119,80,78,71,1,2,3,4,5,6,7,8,9,10,11,12],"AppType":2},
            {"AppPackage":"com.example.music","AppName":"音乐","AppIcon":"iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB","AppType":6}
        ]}}"""
        val parsed = FusionAppListParser.parse(full)
        assertEquals("all", parsed.action)
        assertEquals("$.RequestAppResp.App", parsed.matchedPath)
        val map = parsed.apps.first()
        assertEquals("com.example.map", map.packageName)
        assertEquals("地图", map.name)
        assertEquals("2", map.category)
        assertContentEquals(byteArrayOf(-119, 80, 78, 71, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12), map.iconPngBytes)
        val music = parsed.apps.last()
        assertEquals("音乐", music.name)
        assertEquals("6", music.category)
        assertNotNull(music.iconPngBytes)
        assertTrue(music.iconPngBytes!!.size >= 16)

        assertEquals("add", FusionAppListParser.parse("""{"AppDataUpdate":{"Action":"add","TotalNum":1,"App":[{"AppPackage":"com.example.new","AppName":"新应用"}]}}""").action)
        assertEquals("del", FusionAppListParser.parse("""{"AppDataUpdate":{"Action":"del","TotalNum":1,"App":[{"AppPackage":"com.example.old","AppName":"旧应用"}]}}""").action)
        assertNull(FusionAppListParser.parse("""{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"com.example.one","AppName":"一个"}]}}""").matchedPath)
        assertNull(FusionAppListParser.parse("not json").matchedPath)
    }

    @Test
    fun dmsdp528AppliesFullListAndSendsReceiptAction() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val c = controller(state = state)
        c.activateIfFusion()
        val data = """{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"com.example.map","AppName":"地图"},{"AppPackage":"com.example.music","AppName":"音乐"}]}}""".encodeToByteArray()
        assertEquals("all", c.onAppsListReceived(data, receiptAction = null))
        val p = assertNotNull(state.value)
        assertEquals(listOf("com.example.map", "com.example.music"), p.apps.map { it.packageName })
        assertTrue(p.listLoaded)
        val receipt = c.receiptPayload("ABCDEF", "all").decodeToString()
        assertEquals("""{"RequestData":"all","RequestCaller":"ABCDEF","RequestCode":0,"ReceiptAction":"all"}""", receipt)
        // 带回执的 528 不再重复回执；兼容格式可显示但不确认同步（返回 null 不发回执）。
        assertNull(c.onAppsListReceived(data, receiptAction = "all"))
        assertNull(c.onAppsListReceived("""[{"packageName":"com.example.only","name":"仅有"}]""".encodeToByteArray(), null))
        assertEquals(listOf("com.example.only"), state.value!!.apps.map { it.packageName })
    }

    @Test
    fun deltaListAddsUpdatesAndDeletesApplications() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val c = controller(state = state)
        c.activateIfFusion()
        c.onAppsListReceived("""{"RequestAppResp":{"TotalNum":2,"App":[{"AppPackage":"a","AppName":"A"},{"AppPackage":"b","AppName":"B"}]}}""".encodeToByteArray(), null)
        assertEquals("add", c.onAppsListReceived("""{"AppDataUpdate":{"Action":"add","TotalNum":1,"App":[{"AppPackage":"c","AppName":"C"}]}}""".encodeToByteArray(), null))
        assertEquals(listOf("a", "b", "c"), state.value!!.apps.map { it.packageName })
        assertEquals("update", c.onAppsListReceived("""{"AppDataUpdate":{"Action":"update","TotalNum":1,"App":[{"AppPackage":"a","AppName":"A2"}]}}""".encodeToByteArray(), null))
        assertEquals("A2", state.value!!.apps.first { it.packageName == "a" }.name)
        assertEquals("del", c.onAppsListReceived("""{"AppDataUpdate":{"Action":"del","TotalNum":1,"App":[{"AppPackage":"b","AppName":"B"}]}}""".encodeToByteArray(), null))
        assertEquals(listOf("a", "c"), state.value!!.apps.map { it.packageName })
    }

    @Test
    fun encryptedSocketFramesOnlyApply528AndIgnoreOtherMetadataFrames() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val c = controller(state = state)
        c.activateIfFusion()
        val list = """{"RequestAppResp":{"TotalNum":1,"App":[{"AppPackage":"com.example.map","AppName":"地图"}]}}"""
        assertEquals(emptyList(), c.onSocketFrames(frameReport(515, """{"MediaData":{"Name":"歌"}}""")))
        assertEquals(listOf("all"), c.onSocketFrames(frameReport(528, list)))
        assertEquals(listOf("com.example.map"), state.value!!.apps.map { it.packageName })
        assertTrue(state.value!!.listLoaded)
    }

    @Test
    fun launch529And532ControlOverlayAndReturnToGrid() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val c = controller(state = state)
        c.activateIfFusion()
        c.onSocketFrames(frameReport(528, """{"RequestAppResp":{"TotalNum":1,"App":[{"AppPackage":"com.example.map","AppName":"地图"}]}}"""))
        var sent = 0
        c.requestLaunch("com.example.map") { sent++ }
        assertEquals(1, sent)
        assertNull(state.value!!.projectionSource, "发出 529 后先留在图标墙")
        assertEquals("正在打开…", state.value!!.launchNotice)
        c.on529Queued("com.example.map", sent = true)
        c.on529Result("com.example.map", 100000, "success")
        assertEquals("com.example.map", state.value!!.projectionSource, "529 成功后揭开投屏层")
        assertNull(state.value!!.launchNotice)

        c.on532BackgroundChanged(background = true, form = "ProjectAction")
        assertNull(state.value!!.projectionSource, "532 后台通知收回图标墙")
        c.on532BackgroundChanged(background = false, form = "ProjectAction")
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, state.value!!.projectionSource, "532 前台通知揭开投屏层")
        c.showOverlay(2)
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, state.value!!.projectionSource, "旧连接 id 不影响")
        c.showOverlay(1)
        assertNull(state.value!!.projectionSource, "返回收回投屏层回图标墙")
        c.on532BackgroundChanged(background = false)
        assertEquals(FusionDesktopController.EXTERNAL_FOREGROUND_SOURCE, state.value!!.projectionSource)
        c.onProjectionPaused()
        assertNull(state.value!!.projectionSource, "手机暂停显示服务时只回融合图标墙")

        c.requestLaunch("com.example.map") { }
        c.on529Queued("com.example.map", sent = false)
        assertNull(state.value!!.projectionSource)
        assertEquals("连接尚未就绪，请稍后重试", state.value!!.launchNotice)

        c.requestLaunch("com.example.map") { }
        c.on529Result("com.example.map", 100002, "missing")
        assertEquals("手机上未找到该应用", state.value!!.launchNotice)
        assertNull(state.value!!.projectionSource)
    }

    @Test
    fun controllerDoesNothingOutsideFusionAndClearsOnlyItsOwnAttempt() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val classic = controller(fusion = false, state = state)
        classic.activateIfFusion()
        assertNull(state.value)
        var sent = 0
        classic.requestLaunch("a") { sent++ }
        classic.on532BackgroundChanged(false)
        assertEquals(0, sent)
        assertNull(state.value)

        val fusion = controller(fusion = true, state = state)
        fusion.activateIfFusion()
        assertNotNull(state.value)
        fusion.clear()
        assertNull(state.value)
    }

    @Test
    fun unknownOrMalformedListKeepsPreviousApplications() {
        val state = MutableStateFlow<FusionPresentation?>(null)
        val c = controller(state = state)
        c.activateIfFusion()
        c.onAppsListReceived("""{"RequestAppResp":{"TotalNum":1,"App":[{"AppPackage":"a","AppName":"A"}]}}""".encodeToByteArray(), null)
        c.onAppsListReceived("""{"RequestAppResp":{"TotalNum":9,"App":[{"AppPackage":"x","AppName":"X"}]}}""".encodeToByteArray(), null)
        c.onSocketFrames(frameReport(528, "{}"))
        assertEquals(listOf("a"), state.value!!.apps.map { it.packageName })
        assertTrue(state.value!!.socketStatus.isNotBlank())
        assertFalse(state.value!!.projectionSource != null)
    }
}
