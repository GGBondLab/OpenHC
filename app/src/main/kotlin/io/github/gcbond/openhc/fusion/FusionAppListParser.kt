package io.github.gcbond.openhc.fusion

import io.github.gcbond.openhc.core.common.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** 融合桌面 528 应用列表里的一个应用。图标是手机下发的原始图片字节（PNG/WebP/JPEG）。 */
internal data class FusionAppItem(
    val packageName: String,
    val name: String,
    val iconPngBytes: ByteArray? = null,
    val category: String? = null,
    val rawKeys: Set<String> = emptySet(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FusionAppItem) return false
        return packageName == other.packageName &&
            name == other.name &&
            category == other.category &&
            rawKeys == other.rawKeys &&
            (iconPngBytes?.contentEquals(other.iconPngBytes) ?: (other.iconPngBytes == null))
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + (iconPngBytes?.contentHashCode() ?: 0)
        result = 31 * result + (category?.hashCode() ?: 0)
        result = 31 * result + rawKeys.hashCode()
        return result
    }
}

/**
 * 528 应用列表解析：兼容华为 SDK 全量 `RequestAppResp.App` 与增量 `AppDataUpdate.App`
 * （`Action` 为 all/add/update/del），也兼容常见数组容器的观测格式。解析不到应用时返回空结果，不伪造应用。
 */
internal object FusionAppListParser {
    private val CONTAINER_KEYS = listOf(
        "AppInfoList", "appInfoList", "Apps", "apps", "appList", "AppList",
        "RequestAppResp", "AppDataUpdate", "data", "Data", "list", "List", "items",
    )
    private val PACKAGE_KEYS = listOf(
        "packageName", "PackageName", "appPackage", "AppPackage",
        "pkgName", "PkgName", "pkg", "package", "AppPkg",
    )
    private val NAME_KEYS = listOf(
        "appName", "AppName", "name", "Name", "label", "Label", "title", "Title",
    )
    private val ICON_KEYS = listOf(
        "icon", "Icon", "appIcon", "AppIcon", "iconData", "IconData",
        "iconBase64", "appIconData", "AppIconData",
    )
    private val CATEGORY_KEYS = listOf(
        "appType", "AppType", "type", "Type", "category", "Category",
    )

    data class ParseResult(
        val apps: List<FusionAppItem>,
        val matchedPath: String?,
        val topKeys: Set<String> = emptySet(),
        val action: String? = null,
    )

    fun parse(jsonText: String): ParseResult {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || (!trimmed.startsWith("{") && !trimmed.startsWith("["))) {
            return ParseResult(emptyList(), null)
        }
        val root = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return ParseResult(emptyList(), null)
        val topKeys = (root as? JsonObject)?.keys ?: emptySet()
        val invalid = ParseResult(emptyList(), null, topKeys)
        val full = (root as? JsonObject)?.get("RequestAppResp") as? JsonObject
        val delta = (root as? JsonObject)?.get("AppDataUpdate") as? JsonObject
        val sdk = "AppDataUpdate" in topKeys || full?.containsKey("App") == true || full?.containsKey("TotalNum") == true
        val action: String?
        val path: String
        val array: JsonArray
        if (sdk) {
            if ("RequestAppResp" in topKeys && "AppDataUpdate" in topKeys) return invalid
            val body = full ?: delta ?: return invalid
            array = body["App"] as? JsonArray ?: return invalid
            if ((body["TotalNum"] as? JsonPrimitive)?.intOrNull != array.size) return invalid
            action = if (full != null) {
                "all"
            } else {
                firstString(body, listOf("Action"))?.takeIf { it in setOf("add", "update", "del") } ?: return invalid
            }
            path = if (full != null) "$.RequestAppResp.App" else "$.AppDataUpdate.App"
        } else {
            val found = findAppArray(root, path = "$", depth = 0) ?: return invalid
            path = found.first
            array = found.second
            action = null
        }
        val seen = LinkedHashSet<String>()
        val items = ArrayList<FusionAppItem>(array.size)
        for (elem in array) {
            val obj = elem as? JsonObject ?: continue
            val pkg = firstString(obj, if (sdk) listOf("AppPackage") else PACKAGE_KEYS) ?: continue
            if (!seen.add(pkg)) continue
            val rawName = firstString(obj, NAME_KEYS) ?: pkg.substringAfterLast('.')
            val name = cleanDisplayName(rawName)
            val iconBytes = extractIconBytes(obj)
            val category = firstString(obj, CATEGORY_KEYS)
                ?: (obj["AppType"] as? JsonPrimitive)?.intOrNull?.toString()
            items += FusionAppItem(
                packageName = pkg,
                name = name,
                iconPngBytes = iconBytes,
                category = category,
                rawKeys = obj.keys,
            )
        }
        if (sdk && items.size != array.size) return invalid
        return ParseResult(items, path, topKeys, action)
    }

    private fun findAppArray(elem: JsonElement, path: String, depth: Int): Pair<String, JsonArray>? {
        if (depth > 3) return null
        when (elem) {
            is JsonArray -> {
                if (elem.any { it is JsonObject && firstString(it, PACKAGE_KEYS) != null }) return path to elem
                return null
            }
            is JsonObject -> {
                for (key in CONTAINER_KEYS) {
                    findAppArray(elem[key] ?: continue, "$path.$key", depth + 1)?.let { return it }
                }
                for ((key, child) in elem) {
                    if (key in CONTAINER_KEYS) continue
                    findAppArray(child, "$path.$key", depth + 1)?.let { return it }
                }
                return null
            }
            else -> return null
        }
    }

    private fun firstString(obj: JsonObject, keys: List<String>): String? {
        for (key in keys) {
            val prim = obj[key] as? JsonPrimitive ?: continue
            if (!prim.isString) continue
            val value = prim.content.trim()
            if (value.isNotEmpty() && value != "null") return value
        }
        return null
    }

    private const val MAX_ICON_BYTES = 2 * 1024 * 1024
    private val HICAR_SUFFIX_REGEX = Regex("""[\s·\-|]+(?:HUAWEI\s+)?HiCar$""", RegexOption.IGNORE_CASE)

    /** 去掉华为 528 应用名末尾统一的「HUAWEI HiCar / HiCar」后缀；本体就是 HiCar 时保留原样。 */
    internal fun cleanDisplayName(rawName: String): String {
        val trimmed = rawName.trim()
        if (trimmed.equals("HUAWEI HiCar", ignoreCase = true) || trimmed.equals("HiCar", ignoreCase = true)) {
            return trimmed
        }
        val stripped = trimmed.replace(HICAR_SUFFIX_REGEX, "").trim()
        return stripped.ifEmpty { trimmed }
    }

    private fun extractIconBytes(obj: JsonObject): ByteArray? {
        for (key in ICON_KEYS) {
            decodeImageElement(obj[key] ?: continue)?.let { return it }
        }
        return null
    }

    /** 解析 JSON 字节数组、字符串化数组或 Base64 图片数据。 */
    internal fun decodeImageElement(elem: JsonElement): ByteArray? = when (elem) {
        is JsonArray -> decodeByteArray(elem)
        is JsonPrimitive -> {
            if (!elem.isString) {
                null
            } else {
                val raw = elem.content.trim()
                when {
                    raw.isEmpty() || raw == "null" -> null
                    raw.startsWith("[") && raw.endsWith("]") -> decodeByteArrayString(raw)
                    else -> decodeBase64Quietly(raw)
                }
            }
        }
        else -> null
    }

    private fun decodeByteArray(array: JsonArray): ByteArray? {
        val size = array.size
        if (size < 16 || size > MAX_ICON_BYTES) return null
        val out = ByteArray(size)
        for (i in 0 until size) {
            val v = (array[i] as? JsonPrimitive)?.intOrNull ?: return null
            if (v < -128 || v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun decodeByteArrayString(raw: String): ByteArray? {
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
        return decodeByteArray(parsed)
    }

    private fun decodeBase64Quietly(raw: String): ByteArray? {
        val cleaned = raw.substringAfter("base64,", raw).replace("\r", "").replace("\n", "").trim()
        if (cleaned.length < 16) return null
        return runCatching { Base64.decode(cleaned) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() && it.size <= MAX_ICON_BYTES }
    }
}
