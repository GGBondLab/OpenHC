// 移植自 LinkeZhang/OpenHC 39f0df4（GPL-3.0），已调整以适配本项目，详见 docs/THIRD_PARTY_NOTICES.md。
package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** 通话能力询问与应答（模块 1，类型 523）。只回显必要字段并声明通话能力。 */
internal object VirtualModemMessages {
    const val TYPE_CAPABILITY = 523

    /** 应答里的能力值：支持虚拟调制解调器。 */
    const val ABILITY_SUPPORTED = 100000

    /** 手机发来的询问里的 `service` 取值。 */
    private const val SERVICE = "virtualModem"

    /** 手机发来的询问里的 `subService` 取值。 */
    private const val SUB_SERVICE = "capability"

    /**
     * 这条消息是不是 virtualModem 的能力询问。[data] 不是 JSON 对象或字段不匹配时返回 false，
     * 让调用方按未处理消息交出去（[DmsdpEvent.UnhandledDeviceData]），和别的未知 type 一样。
     */
    fun isCapabilityQuery(data: ByteArray): Boolean {
        val json = parse(data) ?: return false
        return json.string("service") == SERVICE && json.string("subService") == SUB_SERVICE
    }

    /**
     * 组应答：原样回显询问里的 `service`、`subService`、`command`，再补能力值和设备型号。
     *
     * [modelId] 是车机型号，手机拿它做展示和埋点；给 null 时不挂这个键（手机侧 `optString` 取空串）。
     */
    fun capabilityReply(query: ByteArray, modelId: String? = null): ByteArray {
        val json = parse(query) ?: throw MalformedMessageException("virtualModem 能力询问不是 JSON 对象")
        val service = json.string("service") ?: throw MalformedMessageException("virtualModem 能力询问缺少 service")
        val subService = json.string("subService") ?: throw MalformedMessageException("virtualModem 能力询问缺少 subService")
        val command = json.int("command") ?: 0
        val reply = buildJsonObject {
            put("service", service)
            put("subService", subService)
            put("command", command)
            put("errorCode", ABILITY_SUPPORTED)
            modelId?.let { put("modelId", it) }
        }
        return reply.toString().toByteArray(Charsets.UTF_8)
    }

    private fun parse(data: ByteArray): JsonObject? = try {
        JsonCodec.parseObject(String(data, Charsets.UTF_8), "virtualModem 消息")
    } catch (e: MalformedMessageException) {
        null
    }

    private fun JsonObject.string(key: String): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        return value.takeIf { it.isString }?.content
    }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
