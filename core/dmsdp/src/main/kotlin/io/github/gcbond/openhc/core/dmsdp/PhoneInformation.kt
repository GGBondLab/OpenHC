package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 手机当前的媒体。时间统一为秒。图片仅保留手机直接发来的字节，不访问外部地址。 */
data class PhoneMedia(
    val title: String?,
    val artist: String?,
    val album: String?,
    val app: String?,
    val packageName: String?,
    val duration: Long?,
    val position: Long?,
    val status: Int?,
    val lyrics: String?,
    val artwork: ByteArray?,
    val artworkUrl: String?,
) {
    override fun toString() = "PhoneMedia(status=$status)"
}

/** 距离以米计，剩余时间以分钟计。地图没有提供的字段为 null。 */
data class PhoneNavigation(
    val road: String? = null,
    val currentRoad: String? = null,
    val distance: Int? = null,
    val remainingMeters: Int? = null,
    val remainingMinutes: Int? = null,
    val turnCode: String? = null,
    val turnImage: ByteArray? = null,
    val app: String? = null,
) {
    override fun toString() = "PhoneNavigation"
}

/** 一条连接独占一个实例。只在串行工作线程上调用，正文不进日志。 */
class PhoneInformation(private val mask: Int) {
    var media: PhoneMedia? = null
        private set
    var navigation: PhoneNavigation? = null
        private set
    var mediaAllowed: Boolean? = null
        private set
    var navigationAllowed: Boolean? = null
        private set
    private var stopped = false

    fun permissions(granted: Map<String, Boolean>) {
        granted["MEDIA"]?.let {
            mediaAllowed = it
            if (!it) media = null
        }
        granted["NAVIGATION"]?.let {
            navigationAllowed = it
            if (!it) navigation = null
        }
    }

    fun clear() {
        media = null
        navigation = null
        stopped = false
    }

    fun update(type: Int, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return false
        val root = try {
            JsonCodec.parseObject(String(bytes, Charsets.UTF_8), "手机信息")
        } catch (_: MalformedMessageException) {
            return false
        }
        when (type) {
            515 -> {
                if (mask and 1 == 0 || mediaAllowed == false) return false
                val item = root["MediaData"] as? JsonObject
                media = when {
                    root.text("type") == "remove" || root["MediaData"] == JsonNull -> null
                    item != null -> {
                        val total = item.seconds("TotalTime")?.takeIf { it > 0 }
                        PhoneMedia(
                            item.text("Name"), item.text("Artist"), item.text("AlbumName"),
                            item.text("AppName"), item.text("AppPackageName"), total,
                            item.seconds("ElapsedTime")?.coerceAtMost(total ?: Long.MAX_VALUE),
                            item.text("Status")?.toIntOrNull(), item.text("Lyric", 128 * 1024),
                            item.image("AlbumArtIcon"), item.text("AlbumArtURL"),
                        )
                    }
                    else -> {
                        val old = media ?: return false
                        val position = root.seconds("ElapsedTime") ?: return false
                        old.copy(position = position.coerceAtMost(old.duration ?: Long.MAX_VALUE))
                    }
                }
            }
            503, 517 -> {
                if (mask and 4 == 0 || navigationAllowed == false) return false
                if (type == 503) {
                    stopped = when (root.text("navFocus")) {
                        "HICAR_STOP" -> true
                        "HICAR" -> false
                        else -> return false
                    }
                    if (stopped) navigation = null
                    return true
                }
                val action = root.text("type")
                if (action == "remove") {
                    navigation = null
                    return true
                }
                if (stopped || action !in listOf("create", "update")) return false
                val data = root["navData"] as? JsonObject ?: return false
                val source = data.text("AppName") ?: data.text("PackageName")
                val old = navigation?.takeIf {
                    action == "update" && (source == null || it.app == null || source == it.app)
                } ?: PhoneNavigation()
                val road = if ("RoadName" in data) data.text("RoadName") else old.road
                val sameTurn = road == old.road
                navigation = PhoneNavigation(
                    road,
                    if ("CurrentRoadName" in data) data.text("CurrentRoadName") else old.currentRoad,
                    if ("Distance" in data) data.meters("Distance") else old.distance.takeIf { sameTurn },
                    if ("ToDistance" in data) data.meters("ToDistance")?.takeIf { it > 0 } else old.remainingMeters,
                    if ("RemainingTime" in data) data.text("RemainingTime")?.toIntOrNull()?.takeIf { it > 0 } else old.remainingMinutes,
                    if ("NaviTurnMode" in data) data.text("NaviTurnMode")?.takeIf { it.toIntOrNull(16) in 0..998 }
                    else old.turnCode.takeIf { sameTurn },
                    if ("NavTurnImage" in data) data.image("NavTurnImage") else old.turnImage.takeIf { sameTurn },
                    source ?: old.app,
                )
            }
            else -> return false
        }
        return true
    }

    private fun JsonObject.text(name: String, limit: Int = 1024) =
        (get(name) as? JsonPrimitive)?.takeUnless { it == JsonNull }?.content?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= limit }

    private fun JsonObject.seconds(name: String) =
        text(name)?.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }

    private fun JsonObject.meters(name: String): Int? {
        val value = text(name) ?: return null
        val km = value.endsWith("公里") || value.endsWith("千米") || value.endsWith("km")
        val number = value.removeSuffix("公里").removeSuffix("千米").removeSuffix("米")
            .removeSuffix("km").removeSuffix("m").trim().toDoubleOrNull() ?: return null
        return (number * if (km) 1000 else 1).takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()
    }

    private fun JsonObject.image(name: String): ByteArray? {
        val values = get(name) as? JsonArray ?: return null
        if (values.size !in 1..524288) return null
        val bytes = ByteArray(values.size)
        for (i in values.indices) {
            val b = (values[i] as? JsonPrimitive)?.content?.toIntOrNull() ?: return null
            if (b !in -128..255) return null
            bytes[i] = b.toByte()
        }
        return bytes
    }
}
