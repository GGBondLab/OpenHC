package io.github.gcbond.openhc.settings

/**
 * 界面深浅色。默认跟随车机：车机切到黑夜模式（安卓的 uiMode 黑夜）OpenHC 也跟着换深色，切回白天换浅色。
 * 用户点过页面顶上的太阳 / 月亮，或在设置里固定过，就按固定的来。
 */
enum class ThemeMode {
    /** 跟随车机昼夜。 */
    AUTO,

    /** 固定浅色。 */
    LIGHT,

    /** 固定深色。 */
    DARK;

    /** 车机现在是黑夜时，这次界面用不用深色。 */
    fun isDark(systemNight: Boolean): Boolean = when (this) {
        AUTO -> systemNight
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** 解析设置里存的文本（枚举名）；认不出来按跟随车机。 */
        fun parse(text: String?, legacyDark: Boolean? = null): ThemeMode {
            if (text == null && legacyDark != null) return if (legacyDark) DARK else LIGHT
            return entries.firstOrNull { it.name == text } ?: AUTO
        }
    }
}
