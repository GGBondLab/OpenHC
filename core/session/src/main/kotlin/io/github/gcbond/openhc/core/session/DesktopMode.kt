package io.github.gcbond.openhc.core.session

/** HiCar 桌面三档：经典默认不声明，融合声明 currentDesktop=2，镜像声明 currentDesktop=3。 */
enum class DesktopMode(val key: String, val desktopId: Int?) {
    CLASSIC("classic", null),
    FUSION("fusion", 2),
    MIRROR("mirror", 3),
    ;

    companion object {
        fun fromKey(key: String?): DesktopMode = entries.firstOrNull { it.key == key } ?: CLASSIC
    }
}
