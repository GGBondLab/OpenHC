package io.github.gcbond.openhc.core.dmsdp

/**
 * HiCar 数据交互里的「深浅模式」：车机告诉手机当前是白天还是黑夜，HiCar 的界面（含地图）跟着切。
 * 设备记录 module 1、type 501，数据形如 `{"dayNightMode":"day"}`（黑夜是 `"night"`）。
 */
object DayNightMode {
    const val MODULE = 1L
    const val TYPE = 501

    /** 数据正文：白天 `day`、黑夜 `night`。 */
    fun json(night: Boolean): ByteArray =
        ("{\"dayNightMode\":\"" + (if (night) "night" else "day") + "\"}").toByteArray(Charsets.UTF_8)
}
