package io.github.gcbond.openhc.wireless

/**
 * 仅调试构建：无线连接的试验开关，用 adb 设系统属性，下次连接时生效。正式包里是同名的空实现，开关恒为关。
 */
internal object DebugOverrides {
    /**
     * `adb shell setprop debug.openhc.rfcomm_sdp 1`：车机主动回连时，认证子通道不按手机给的通道号直连，
     * 改按 SDP 查（验证拿不到直连接口的车机上那条退路）。设回 0 或清空恢复。
     */
    val forceRfcommSdp: Boolean get() = property("debug.openhc.rfcomm_sdp") == "1"

    /**
     * `adb shell setprop debug.openhc.voice_keys 304,312`：这些车机键码当「语音键」，连接中收到就给手机发语音助手键
     * （试方向盘语音键能不能唤起手机的语音助手）。清空关掉。
     */
    val voiceKeys: Set<Int>
        get() = property("debug.openhc.voice_keys").split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { code -> code in 1..0xFFFF } }.toSet()

    /**
     * `adb shell setprop debug.openhc.audio_legacy 1`：无线时音乐、导航两路切回旧的缓冲做法（起播压回、稳态削峰、
     * 超上限就丢、不变速），和新做法对照。清空恢复新做法。下次连接生效。
     */
    val legacyAudioBuffer: Boolean get() = property("debug.openhc.audio_legacy") == "1"

    /** 调试构建里主界面收到的每个按键都记进日志，看方向盘各键的键码。 */
    const val logAllKeys: Boolean = true

    private fun property(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as? String ?: ""
    } catch (e: ReflectiveOperationException) {
        ""
    } catch (e: RuntimeException) {
        ""
    }
}
