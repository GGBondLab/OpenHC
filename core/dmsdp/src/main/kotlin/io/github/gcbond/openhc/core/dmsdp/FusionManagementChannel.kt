package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.Base64
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * 融合桌面专属的 `module=1 / type=17` 管理通道前置握手与端口解析。
 *
 * 严格隔离在融合档（[DmsdpConfig.fusionManagement] == true），经典/镜像不启用本类，
 * 避免改变原有 type=17 行为。
 *
 * 华为 SDK 精确字节查证：
 * - 手机发 `type=17` 单字节 `"1"` 或 `{"cmdId":"1","version":"2.0"}` 时（谁先到谁触发，单会话守卫只回一次，断开新会话复位），
 *   车机按序同步回 **5 条**（全部 `module=1, type=17`，UTF-8）：
 *   1. `{"cmdId":"1", 17 键扁平全字符串}`（`hardwareVersion="4.0"`、`fingerprintVersion="1.0"`，无 `version`/`info` 包装，缺失兜底 `""`）
 *   2. `{"cmdId":"6"}`
 *   3. `{"cmdId":"9"}`
 *   4. `{"cmdId":"10"}`（裸壁纸支持包）
 *   5. `{"cmdId":"10","isSupportBackEvent":true,"isSupportInCallEvent":true}`（布尔，无 `version`/`info`）
 * - 手机发 `type=17 cmdId="2"` 时，回 `{"cmdId":"2","version":"4.0","info":{"carIp":车机IP,"phoneIp":手机IP}}`
 *   （SDK 内 `DMSDPDevice` 为手机视角：`getRemoteIp()`=车机 IP、`getLocalIp()`=手机 IP；
 *   这里 `config.localIp`=车机 IP、`config.phoneIp`=手机 IP，填值方向与原厂一致，未对调）。
 */
internal class FusionManagementChannel(
    private val config: DmsdpConfig,
) {
    private var activationRepliesSent = false
    private var networkReplied = false

    fun onManagement(
        payload: ByteArray,
        sendManagement: (ByteArray) -> Unit,
        out: DmsdpSession.Outputs,
    ) {
        val rawText = payload.decodeToString()
        val rawBase64 = Base64.encode(payload)
        val parsed = parseCommand(payload)
        val cmdId = parsed.cmdId

        when (cmdId) {
            "1" -> {
                val replyQueued = !activationRepliesSent
                if (replyQueued) {
                    activationRepliesSent = true
                    sendActivationReplies(sendManagement)
                }
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64, replyQueued))
            }

            "2" -> {
                val replyQueued = !networkReplied
                if (replyQueued) {
                    networkReplied = true
                    sendManagement(buildNetworkInfoReply().encodeToByteArray())
                }
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64, replyQueued))
            }

            "3", "4", "9" -> {
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64))
            }

            "5" -> {
                val port = extractTopLevelPort(parsed.json)
                out.event(DmsdpEvent.FusionSocketPortAnnounced(cmdId, port, rawText, rawBase64))
            }

            else -> {
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64))
            }
        }
    }

    private fun sendActivationReplies(sendManagement: (ByteArray) -> Unit) {
        sendManagement(buildHardwareInfoReply().encodeToByteArray())
        sendManagement("""{"cmdId":"6"}""".encodeToByteArray())
        sendManagement("""{"cmdId":"9"}""".encodeToByteArray())
        sendManagement("""{"cmdId":"10"}""".encodeToByteArray())
        sendManagement("""{"cmdId":"10","isSupportBackEvent":true,"isSupportInCallEvent":true}""".encodeToByteArray())
    }

    /**
     * 华为 SDK `HardwareInfo` 扁平 17 键全字符串形态（无 version/info 包装）：
     * - `cmdId="1"`、`hardwareVersion="4.0"`、`fingerprintVersion="1.0"` 固定；
     * - 其余键缺失兜底 `""`；
     * - `hash` 对 12 项拼接串取 SHA-256 全大写 64 字符十六进制（空串返回 `""`，对齐原厂 `HashCalculatorUtils.hashSignatureText`）。
     */
    private fun buildHardwareInfoReply(): String {
        val hw = config.hardwareProfile
        val carModel = hw.carModel
        val manufacturer = hw.manufacturer
        val centralControlModel = hw.centralControlModel
        val osVersion = hw.osVersion
        val cpu = hw.cpu
        val ram = hw.ram
        val rom = hw.rom
        val compileOsTime = hw.compileOsTime
        val screenSize = hw.screenSize
        val screenMetrics = hw.screenMetrics.ifEmpty {
            config.display?.let { "${it.width}x${it.height}" }.orEmpty()
        }
        val linuxKernel = hw.linuxKernel
        val btChip = hw.btChip
        val wifiChip = hw.wifiChip
        val hashInput = carModel + manufacturer + centralControlModel + cpu + ram + rom +
            screenSize + screenMetrics + btChip + wifiChip + osVersion + linuxKernel
        val hash = sha256Hex(hashInput)

        val json = buildJsonObject {
            put("cmdId", "1")
            put("hardwareVersion", HARDWARE_VERSION)
            put("fingerprintVersion", FINGERPRINT_VERSION)
            put("carModel", carModel)
            put("manufacturer", manufacturer)
            put("centralControlModel", centralControlModel)
            put("osVersion", osVersion)
            put("cpu", cpu)
            put("ram", ram)
            put("rom", rom)
            put("compileOsTime", compileOsTime)
            put("screenSize", screenSize)
            put("screenMetrics", screenMetrics)
            put("linuxKernel", linuxKernel)
            put("btChip", btChip)
            put("wifiChip", wifiChip)
            put("hash", hash)
        }
        return JsonCodec.encodeToUtf8(json).decodeToString()
    }

    private fun buildNetworkInfoReply(): String {
        val json = buildJsonObject {
            put("cmdId", "2")
            put("version", NETWORK_INFO_VERSION)
            put("info", buildJsonObject {
                put("carIp", config.localIp)
                put("phoneIp", config.phoneIp)
            })
        }
        return JsonCodec.encodeToUtf8(json).decodeToString()
    }

    internal data class ParsedCommand(val cmdId: String?, val json: JsonObject?)

    companion object {
        private const val HARDWARE_VERSION = "4.0"
        private const val FINGERPRINT_VERSION = "1.0"
        private const val NETWORK_INFO_VERSION = "4.0"

        internal fun sha256Hex(text: String): String {
            if (text.isEmpty()) return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
            val hex = CharArray(digest.size * 2)
            val table = "0123456789ABCDEF"
            for (i in digest.indices) {
                val b = digest[i].toInt() and 0xFF
                hex[i * 2] = table[b ushr 4]
                hex[i * 2 + 1] = table[b and 0x0F]
            }
            return String(hex)
        }

        internal fun parseCommand(payload: ByteArray): ParsedCommand {
            if (payload.size == 1) {
                val c = payload[0].toInt().toChar()
                if (c in '0'..'9') return ParsedCommand(c.toString(), null)
            }
            val text = payload.decodeToString().trim()
            if (text.length in 1..2 && text.all { it in '0'..'9' }) {
                return ParsedCommand(text, null)
            }
            val obj = try {
                JsonCodec.parseObject(text, "融合 type=17 管理消息")
            } catch (_: MalformedMessageException) {
                return ParsedCommand(null, null)
            }
            val cmdPrim = obj["cmdId"] as? JsonPrimitive ?: return ParsedCommand(null, obj)
            val cmd = when {
                cmdPrim.isString -> cmdPrim.content.trim().takeIf { it.isNotEmpty() }
                else -> cmdPrim.longOrNull?.toString()
            }
            return ParsedCommand(cmd, obj)
        }

        /** SDK `SocketDataChannel.decodePort` 精确规则：cmdId=="5" 时端口在顶层 `port` 键（无 info 包装）。 */
        internal fun extractTopLevelPort(json: JsonObject?): Int? {
            if (json == null) return null
            return parseValidPort(json["port"])
        }

        private fun parseValidPort(element: JsonElement?): Int? {
            val prim = element as? JsonPrimitive ?: return null
            val value = if (prim.isString) prim.content.trim().toIntOrNull() else prim.intOrNull
            return value?.takeIf { it in 1..0xFFFF }
        }
    }
}
