package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 界面深浅色：跟随车机 / 固定浅色 / 固定深色。 */
class ThemeModeTest {

    @Test
    fun autoFollowsTheCar() {
        assertTrue(ThemeMode.AUTO.isDark(systemNight = true), "车机切黑夜就用深色")
        assertFalse(ThemeMode.AUTO.isDark(systemNight = false), "车机白天就用浅色")
    }

    @Test
    fun fixedModesIgnoreTheCar() {
        assertTrue(ThemeMode.DARK.isDark(systemNight = false))
        assertFalse(ThemeMode.LIGHT.isDark(systemNight = true))
    }

    @Test
    fun keepExplicitLegacyChoiceUntilNewSelection() {
        assertEquals(ThemeMode.DARK, ThemeMode.parse(null, true))
        assertEquals(ThemeMode.LIGHT, ThemeMode.parse(null, false))
        assertEquals(ThemeMode.AUTO, ThemeMode.parse("AUTO", true))
    }

    @Test
    fun parseFallsBackToAuto() {
        assertEquals(ThemeMode.AUTO, ThemeMode.parse(null))
        assertEquals(ThemeMode.AUTO, ThemeMode.parse(""))
        assertEquals(ThemeMode.AUTO, ThemeMode.parse("nonsense"))
        assertEquals(ThemeMode.AUTO, ThemeMode.parse("AUTO"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.parse("LIGHT"))
        assertEquals(ThemeMode.DARK, ThemeMode.parse("DARK"))
    }
}
