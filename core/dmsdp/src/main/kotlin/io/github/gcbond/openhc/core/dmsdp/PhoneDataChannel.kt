package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 手机数据通道：手机把媒体（歌名、歌手、专辑、进度、歌词）、导航、手机状态等结构化数据推给车机。
 *
 * **订阅**：车机在加密控制连接上发设备记录 module 1 / type 514 `{"RequestAAData":掩码}`（1 媒体、2 通话、4 导航、
 * 8 日历、16 天气、32 智能、64 IoT、128 手机状态），手机用同一类型回 `{"ResponseAAData":{"MEDIA":true,…}}`。
 *
 * **握手**走管理消息（module 1 / type 17，UTF-8 JSON，`cmdId` 可为字符串或整数，也可能是单字节 ASCII 的旧格式）：
 *
 * | cmdId | 方向 | 含义 |
 * |---|---|---|
 * | 1 | 手机→车机 | 问车机能力；数据通道不用回 |
 * | 2 | 手机→车机 | 问网络信息；车机回 `{"cmdId":"2","version":"3.0","info":{"carIp":…,"phoneIp":…}}` |
 * | 6 | 车机→手机 | 车机支持数据连接 |
 * | 5 | 手机→车机 | `port`：手机开好的数据端口 S。车机先绑定本机端口 P，回 `{"cmdId":"5","port":P}`，再从 P 去连 S |
 *
 * 手机只在有数据要发时才开端口、发 cmdId 5；它只接受来源是「carIp : P」的连接，所以 P 要先告诉手机再去连。
 *
 * **数据连接**（手机发、车机收）：每帧 `LE32 类型 ‖ LE32 载荷长度 ‖ 载荷`，载荷是 `12 字节 IV ‖ AES-128-GCM 密文 ‖
 * 16 字节标签`（没有附加数据），明文是 UTF-8 JSON。常见类型：515 媒体、517 导航、544 手机状态。
 *
 * 这条通道出任何问题都只关掉数据连接、出说明事件，不影响投屏和声音。
 */
internal class PhoneDataChannel(
    private val config: DmsdpConfig,
    private val options: DmsdpConfig.PhoneData,
    sessionKey: ByteArray,
) {
    private enum class Link { NONE, BINDING, CONNECTING, CONNECTED }

    private val key = sessionKey.copyOf()
    private var networkReplied = false
    private var announced = false
    private var subscribed = false

    private var link = Link.NONE
    private var phonePort = 0
    private val buffer = StreamBuffer()
    private var frames = 0
    private var undecryptable = 0

    init {
        require(key.size == KEY_BYTES) { "会话密钥必须是 $KEY_BYTES 字节" }
    }

    /**
     * 处理一条管理消息，返回 false 表示不是数据通道的（交给调用方按未处理消息交出）。
     * [networkReplied] 为真表示别的处理（文件分享）已经回过网络信息，这里不再回。
     * [sendRecord] 在控制连接上发 module 1 的设备记录（类型、数据）。
     */
    fun onManagement(
        payload: ByteArray,
        networkReplied: Boolean,
        sendRecord: (Int, ByteArray) -> Unit,
        out: DmsdpSession.Outputs,
    ): Boolean {
        val command = parseCommand(payload) ?: return false
        when (command.first) {
            "1" -> Unit
            "2" -> onNetworkQuery(networkReplied, sendRecord, out)
            "5" -> {
                val port = command.second?.let { IncomingFileTransfer.parsePort(it["port"]) }
                if (port == null) {
                    out.event(DmsdpEvent.PhoneDataNote("手机给的数据端口无效"))
                } else {
                    openLink(port, out)
                }
            }
            else -> return false
        }
        return true
    }

    /** 手机对订阅（type 514）的应答。格式不对只出说明事件。 */
    fun onSubscriptionReply(payload: ByteArray, out: DmsdpSession.Outputs) {
        val reply = try {
            (parseJson(payload, "订阅应答") as? JsonObject)?.get(REPLY_KEY) as? JsonObject
        } catch (e: MalformedMessageException) {
            null
        }
        if (reply == null) {
            out.event(DmsdpEvent.PhoneDataNote("订阅应答格式不对（${payload.size} 字节）"))
            return
        }
        val granted = LinkedHashMap<String, Boolean>()
        for ((name, value) in reply) {
            if (name != "MEDIA" && name != "NAVIGATION") continue
            val flag = (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: continue
            granted[name] = flag
        }
        out.event(DmsdpEvent.PhoneDataSubscription(granted))
    }

    /** 数据连接已绑好本机端口 [localPort]：告诉手机，再去连。不在等这一步时（已经放弃）要求关掉。 */
    fun bound(localPort: Int, sendRecord: (Int, ByteArray) -> Unit, out: DmsdpSession.Outputs) {
        if (link != Link.BINDING) {
            out.add(DmsdpAction.Close(DmsdpChannel.PHONE_DATA))
            return
        }
        link = Link.CONNECTING
        sendRecord(TYPE_MANAGEMENT, json { put("cmdId", "5"); put("port", localPort) })
        out.add(DmsdpAction.ConnectPhoneData(phonePort))
    }

    fun onConnected(out: DmsdpSession.Outputs) {
        if (link != Link.CONNECTING) {
            out.add(DmsdpAction.Close(DmsdpChannel.PHONE_DATA))
            return
        }
        link = Link.CONNECTED
        out.event(DmsdpEvent.PhoneDataNote("数据连接已连上"))
    }

    /** 绑定或连接失败、连接断开或出错。 */
    fun onClosed(reason: String, out: DmsdpSession.Outputs) {
        if (link == Link.NONE) return
        val was = link
        reset()
        out.event(DmsdpEvent.PhoneDataNote("数据连接${if (was == Link.CONNECTED) "断开" else "没建成"}：$reason（收到 $frames 帧，解不开 $undecryptable 帧）", reset = true))
    }

    fun feed(data: ByteArray, offset: Int, length: Int, out: DmsdpSession.Outputs) {
        if (link != Link.CONNECTED) return
        buffer.append(data, offset, length)
        while (buffer.size >= HEADER_BYTES) {
            val type = buffer.u32Le(0)
            val size = buffer.u32Le(4)
            if (type > Int.MAX_VALUE || size < MIN_PAYLOAD_BYTES || size > options.maxFrameBytes) {
                drop("帧头不对（类型 $type，长度 $size）", out)
                return
            }
            if (buffer.size < HEADER_BYTES + size) return
            val payload = buffer.copy(HEADER_BYTES, size.toInt())
            buffer.consume(HEADER_BYTES + size.toInt())
            frames++
            val plain = decrypt(payload)
            if (plain == null) {
                undecryptable++
                if (undecryptable <= REPORTED_FAILURES) {
                    out.event(DmsdpEvent.PhoneDataNote("类型 ${type.toInt()} 的一帧解不开（${payload.size} 字节）"))
                }
                continue
            }
            deliver(type.toInt(), plain, out)
        }
    }

    fun deliver(type: Int, body: ByteArray, out: DmsdpSession.Outputs) {
        val bit = when (type) {
            515 -> 1
            503, 517 -> 4
            else -> return
        }
        if (options.subscribeMask and bit != 0 && body.size <= options.maxFrameBytes) {
            out.event(DmsdpEvent.PhoneData(type, body))
        }
    }

    /** 会话结束：清掉密钥。连接由调用方关。 */
    fun close() {
        key.fill(0)
        reset()
    }

    private fun onNetworkQuery(alreadyReplied: Boolean, sendRecord: (Int, ByteArray) -> Unit, out: DmsdpSession.Outputs) {
        if (!alreadyReplied && !networkReplied) {
            sendRecord(TYPE_MANAGEMENT, json {
                put("cmdId", "2")
                put("version", NETWORK_INFO_VERSION)
                put("info", buildJsonObject {
                    put("carIp", config.localIp)
                    put("phoneIp", config.phoneIp)
                })
            })
            networkReplied = true
        }
        if (!announced) {
            sendRecord(TYPE_MANAGEMENT, json { put("cmdId", "6") })
            announced = true
        }
        subscribe(sendRecord, out)
    }

    /** 旧端可能不问网络信息，收到显示端口时也尝试一次。 */
    fun subscribe(sendRecord: (Int, ByteArray) -> Unit, out: DmsdpSession.Outputs) {
        if (!subscribed) {
            sendRecord(TYPE_SUBSCRIBE, json { put(REQUEST_KEY, options.subscribeMask) })
            subscribed = true
            out.event(DmsdpEvent.PhoneDataNote("手机数据订阅掩码 ${options.subscribeMask}"))
        }
    }

    private fun openLink(port: Int, out: DmsdpSession.Outputs) {
        if (link != Link.NONE) {
            // 手机换了端口（多半是上一条连接已经被它关掉）：放弃当前这条，按新端口重连。
            out.add(DmsdpAction.Close(DmsdpChannel.PHONE_DATA))
            onClosed("手机更换数据端口", out)
        }
        phonePort = port
        link = Link.BINDING
        out.add(DmsdpAction.BindPhoneData)
    }

    private fun drop(reason: String, out: DmsdpSession.Outputs) {
        out.add(DmsdpAction.Close(DmsdpChannel.PHONE_DATA))
        onClosed(reason, out)
    }

    private fun reset() {
        link = Link.NONE
        phonePort = 0
        buffer.clear()
    }

    private fun decrypt(payload: ByteArray): ByteArray? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES))
        cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES)
    } catch (e: GeneralSecurityException) {
        null
    }

    companion object {
        /** 管理消息和订阅都走设备记录 module 1。 */
        const val MODULE = 1L
        const val TYPE_MANAGEMENT = 17
        const val TYPE_SUBSCRIBE = 514

        /** 不走数据连接、直接在控制连接上到的数据类型（较老的手机）：导航焦点、媒体和导航。 */
        val DIRECT_TYPES = setOf(503, 515, 517)

        const val NETWORK_INFO_VERSION = "3.0"
        const val REQUEST_KEY = "RequestAAData"
        const val REPLY_KEY = "ResponseAAData"

        const val HEADER_BYTES = 8
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val KEY_BYTES = 16
        const val MIN_PAYLOAD_BYTES = IV_BYTES + TAG_BITS / 8L

        /** 解不开的帧前几个出说明事件，之后只计数。 */
        const val REPORTED_FAILURES = 3

        /** 单字节旧格式或 JSON；返回 cmdId 文本和（JSON 时）整条消息。认不出返回 null。 */
        fun parseCommand(payload: ByteArray): Pair<String, JsonObject?>? {
            if (payload.size == 1) {
                val c = payload[0].toInt().toChar()
                return if (c in '0'..'9') c.toString() to null else null
            }
            val message = try {
                parseJson(payload, "管理消息") as? JsonObject
            } catch (e: MalformedMessageException) {
                null
            } ?: return null
            val cmd = message["cmdId"] as? JsonPrimitive ?: return null
            val text = if (cmd.isString) cmd.content else cmd.longOrNull?.toString() ?: return null
            return text to message
        }

        private fun parseJson(bytes: ByteArray, what: String): JsonElement =
            JsonCodec.parse(strictUtf8(bytes, what = what), what)

        private inline fun json(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): ByteArray =
            JsonCodec.encodeToUtf8(buildJsonObject(build))
    }
}
