package io.github.gcbond.openhc.input

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaKeysTest {
    @Test
    fun mirrorKeySupportDoesNotOverrideDisabledMediaKeys() {
        val target = MediaKeys.Target("测试", enabled = false) {}
        target.keyInput = true
        assertFalse(target.canForward)
    }

    @Test
    fun enabledMediaKeysStillRequirePhoneSupportForEachConnection() {
        val target = MediaKeys.Target("测试", enabled = true) {}
        assertFalse(target.canForward)
        target.keyInput = true
        assertTrue(target.canForward)
        val next = MediaKeys.Target("重连", enabled = true) {}
        assertFalse(next.canForward)
    }
}
