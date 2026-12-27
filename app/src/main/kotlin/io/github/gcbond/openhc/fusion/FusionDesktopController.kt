package io.github.gcbond.openhc.fusion

import io.github.gcbond.openhc.core.dmsdp.FusionAppSocketProbe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive

/** 融合桌面当前呈现状态；非融合档恒为 null（经典/镜像不受影响）。 */
internal data class FusionPresentation(
    val attempt: Int,
    val apps: List<FusionAppItem> = emptyList(),
    val listLoaded: Boolean = false,
    /** null 显示融合桌面图标墙；非 null 揭开底层投屏层（来自点图标 529 成功或手机 532 前台通知）。 */
    val projectionSource: String? = null,
    val launchNotice: String? = null,
    val socketStatus: String = "",
)

/**
 * 每次连接独立创建的融合桌面状态控制器（只在融合档启用）。
 * 负责 528 应用列表合并、529 点击启动与 532 前后台揭层/收回；状态放在 [presentation] 给界面订阅。
 * 所有方法在连接调度线程上串行调用。
 */
internal class FusionDesktopController(
    private val attempt: Int,
    private val fusionDesktop: Boolean,
    private val presentation: MutableStateFlow<FusionPresentation?>,
) {
    private var closed = false
    private var launching: String? = null
    private var launchId = 0L

    private val enabled: Boolean get() = !closed && fusionDesktop
    val listLoaded: Boolean get() = presentation.value?.let { it.attempt == attempt && it.listLoaded } == true
    val hasApps: Boolean get() = presentation.value?.let { it.attempt == attempt && it.apps.isNotEmpty() } == true

    private fun initial() = FusionPresentation(attempt = attempt)

    fun activateIfFusion() {
        if (!enabled) return
        if (presentation.value?.attempt != attempt) presentation.value = initial()
    }

    fun onReplyQueued(cmdId: String?) {
        if (!enabled || cmdId != "1") return
        update { cur ->
            if (cur.listLoaded) cur else cur.copy(socketStatus = "已回应手机融合能力，等待应用列表通道…")
        }
    }

    fun onSocketStatus(message: String) {
        if (!enabled) return
        update { cur -> if (cur.listLoaded) cur else cur.copy(socketStatus = message) }
    }

    fun onRequestAttempt(trigger: String) {
        if (!enabled) return
        update { cur -> if (cur.listLoaded) cur else cur.copy(socketStatus = "请求应用列表（$trigger）") }
    }

    fun notifyWaitingForHandshake() {
        if (!enabled) return
        update { it.copy(launchNotice = "等待手机完成融合握手后自动请求应用列表") }
    }

    /** 手机经 DMSDP 控制通道发来 528 列表；返回需要回给手机的 ReceiptAction（兼容格式或已带回执时返回 null）。 */
    fun onAppsListReceived(data: ByteArray, receiptAction: String?): String? {
        if (!enabled || receiptAction != null) return null
        return acceptList(data.decodeToString(), summary = null)
    }

    /** 融合列表加密 socket 收到的帧：只取 528 应用列表（515/530/531 三卡不在本期范围，忽略）。 */
    fun onSocketFrames(report: FusionAppSocketProbe.FeedReport): List<String> {
        if (!enabled) return emptyList()
        val receipts = ArrayList<String>()
        for (frame in report.frames) {
            if (frame.frameType != 528) continue
            val text = verifiedPlaintext(frame) ?: continue
            acceptList(text, summary = null)?.let { receipts += it }
        }
        return receipts
    }

    private fun verifiedPlaintext(frame: FusionAppSocketProbe.FrameReport): String? {
        val preferred = frame.attempts.firstOrNull {
            it.succeeded && it.mode == FusionAppSocketProbe.CipherMode.AES_GCM_128 && it.looksLikeText
        }
        return (preferred ?: frame.attempts.firstOrNull { it.succeeded && it.looksLikeText })?.plaintextText
    }

    private fun acceptList(text: String, summary: String?): String? {
        val parsed = FusionAppListParser.parse(text)
        if (parsed.matchedPath == null) {
            update { it.copy(socketStatus = summary ?: "528 列表未识别或校验失败，顶层键=${parsed.topKeys}") }
            return null
        }
        val action = parsed.action
        if (action != null && action != "all" && !listLoaded) return null
        update { cur ->
            val merged = when (action) {
                "del" -> {
                    val removed = parsed.apps.mapTo(hashSetOf()) { it.packageName }
                    cur.apps.filterNot { it.packageName in removed }
                }
                "add", "update" -> cur.apps.associateByTo(linkedMapOf()) { it.packageName }.apply {
                    for (app in parsed.apps) {
                        val old = get(app.packageName)
                        val next = if (action == "update" && old != null) {
                            app.copy(
                                iconPngBytes = app.iconPngBytes ?: old.iconPngBytes,
                                name = if ("AppName" in app.rawKeys) app.name else old.name,
                                category = app.category ?: old.category,
                            )
                        } else {
                            app
                        }
                        put(app.packageName, next)
                    }
                }.values.toList()
                else -> parsed.apps
            }
            val apps = merged.map { item ->
                val old = cur.apps.firstOrNull { it.packageName == item.packageName }
                if (old != null && old.iconPngBytes != null && item.iconPngBytes != null &&
                    old.iconPngBytes.contentEquals(item.iconPngBytes)
                ) {
                    item.copy(iconPngBytes = old.iconPngBytes)
                } else {
                    item
                }
            }
            cur.copy(
                apps = apps,
                listLoaded = true,
                socketStatus = "已收到 ${apps.size} 个融合应用（${parsed.matchedPath}）",
            )
        }
        return action
    }

    fun receiptPayload(caller: String, action: String): ByteArray {
        require(action in setOf("all", "add", "del", "update"))
        return """{"RequestData":"all","RequestCaller":${JsonPrimitive(caller)},"RequestCode":0,"ReceiptAction":${JsonPrimitive(action)}}"""
            .encodeToByteArray()
    }

    /** 用户点了应用图标：先留在图标墙并等 529；成功后揭开投屏层，失败回图标墙提示。 */
    fun requestLaunch(packageName: String, send: () -> Unit) {
        if (!enabled || packageName.isBlank()) return
        launchId++
        launching = packageName
        update { it.copy(projectionSource = null, launchNotice = "正在打开…") }
        send()
    }

    fun on529Queued(appPackage: String, sent: Boolean) {
        if (!enabled || appPackage != launching) return
        if (!sent) returnToGrid("连接尚未就绪，请稍后重试")
    }

    fun on529Result(appPackage: String?, respCode: Int?, description: String?) {
        if (!enabled) return
        val target = launching
        if (respCode == 100000 && target != null && (appPackage == null || appPackage == target)) {
            launching = null
            update { it.copy(projectionSource = target, launchNotice = null) }
            return
        }
        if ((respCode == 100001 || respCode == 100002) && target != null &&
            (appPackage == null || appPackage == target)
        ) {
            returnToGrid(if (respCode == 100002) "手机上未找到该应用" else "应用暂未就绪，请重试")
        }
    }

    /** 532 前后台/授权通知：background=true 收回图标墙，false 揭开投屏层（无包名时用外部前台标识）。 */
    fun on532BackgroundChanged(
        background: Boolean?,
        form: String? = null,
        authorized: Boolean? = null,
        respCode: String? = null,
    ) {
        if (!enabled || background == null) return
        if (background) {
            returnToGrid(null)
            return
        }
        val target = launching ?: presentation.value?.projectionSource ?: EXTERNAL_FOREGROUND_SOURCE
        launching = null
        update { it.copy(projectionSource = target, launchNotice = null) }
    }

    /** 手机暂停显示服务：融合档只收回投屏层回图标墙，不把车机切回系统桌面。 */
    fun onProjectionPaused() {
        if (!enabled) return
        if (presentation.value?.projectionSource != null || launching != null) returnToGrid(null)
    }

    /** 返回/回退：收回投屏层，回到融合图标墙。 */
    fun showOverlay(id: Int) {
        if (id != attempt || !enabled) return
        returnToGrid(null)
    }

    private fun returnToGrid(notice: String?) {
        launchId++
        launching = null
        update { it.copy(projectionSource = null, launchNotice = notice) }
    }

    fun clear() {
        closed = true
        launchId++
        launching = null
        if (presentation.value?.attempt == attempt) presentation.value = null
    }

    private inline fun update(transform: (FusionPresentation) -> FusionPresentation) {
        val current = presentation.value?.takeIf { it.attempt == attempt } ?: initial()
        presentation.value = transform(current)
    }

    companion object {
        /** 手机侧直接拉起前台且还没通知包名时的投屏来源标识。 */
        const val EXTERNAL_FOREGROUND_SOURCE = "phone_foreground"
    }
}
