package io.github.gcbond.openhc.fusion

/**
 * 一次融合连接里的 528 应用列表请求时序（每次连接独立使用，在同一个线程上调用）。
 *
 * 手机收到 101 后先回 type=17 能力与网络信息两类应答；两类都已入队后稍等 250ms 再首发 528，
 * 如果手机不问其中一类，则 101 后最多等 6 秒兜底首发。拿不到列表时每 15 秒重试，最多 3 次。
 * 这些时长是经验重试策略，不是手机协议要求。
 */
internal class FusionListRequests(
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val request: (String) -> Unit,
) {
    private var exchanged = false
    private var features = false
    private var network = false
    private var settling = false
    private var stopped = false
    private var retries = 0

    var started = false
        private set

    private val first = Runnable {
        if (stopped || started) return@Runnable
        started = true
        request(if (features && network) "101及能力、网络应答入队后首发" else "等待6秒后首发(能力=$features,网络=$network)")
        if (!stopped) schedule(retry, RETRY_MS)
    }

    private val retry = object : Runnable {
        override fun run() {
            if (stopped || retries >= MAX_RETRIES) return
            retries++
            request("等待应用列表，重试 $retries/$MAX_RETRIES")
            if (!stopped && retries < MAX_RETRIES) schedule(this, RETRY_MS)
        }
    }

    fun onDeviceInfo() {
        if (stopped || exchanged) return
        exchanged = true
        if (!scheduleWhenReady()) schedule(first, WAIT_MS)
    }

    fun onReplyQueued(cmdId: String?) {
        if (stopped || started) return
        when (cmdId) {
            "1" -> features = true
            "2" -> network = true
            else -> return
        }
        scheduleWhenReady()
    }

    private fun scheduleWhenReady(): Boolean {
        if (!exchanged || !features || !network || settling) return false
        settling = true
        cancel(first)
        schedule(first, SETTLE_MS)
        return true
    }

    fun stop() {
        stopped = true
        cancel(first)
        cancel(retry)
    }

    private companion object {
        const val WAIT_MS = 6_000L
        const val SETTLE_MS = 250L
        const val RETRY_MS = 15_000L
        const val MAX_RETRIES = 3
    }
}
