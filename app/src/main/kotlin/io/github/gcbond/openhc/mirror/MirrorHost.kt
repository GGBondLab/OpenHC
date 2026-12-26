package io.github.gcbond.openhc.mirror

import android.content.Context
import android.widget.Toast
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.core.dmsdp.MirrorCommand
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.media.VideoDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** 随进程内的连接调度器存活。退出 Activity 仍可投屏，停止连接立即销毁窗口。 */
internal class MirrorHost(
    private val context: Context,
    state: Flow<ConnectionUiState>,
    decoder: Flow<VideoDecoder?>,
    resets: Flow<Int>,
    private val input: (HiSightInput) -> Unit,
    private val command: (MirrorCommand) -> Unit,
    private val stop: () -> Unit,
) {
    private var window: MirrorWindow? = null
    private var attempt = 0
    private var failed = false

    init {
        CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(state, decoder, resets, ::Triple).collect { (s, video, reset) ->
                if (s.attempt != attempt || s.phase != Phase.PROJECTING) {
                    window?.close()
                    window = null
                    if (s.attempt != attempt) {
                        attempt = s.attempt
                        failed = false
                    }
                }
                if (s.phase != Phase.PROJECTING || failed) return@collect
                if (s.mirrorUnavailable) {
                    warnUnsupported()
                    return@collect
                }
                val mirror = s.mirror ?: return@collect
                if (window == null) {
                    window = MirrorWindow(context, input, command, stop) {
                        if (!failed) {
                            failed = true
                            Toast.makeText(context, R.string.mirror_window_failed, Toast.LENGTH_LONG).show()
                            stop()
                        }
                    }
                }
                window?.render(mirror, video, s, reset)
            }
        }
    }

    private fun warnUnsupported() {
        failed = true
        Toast.makeText(context, R.string.mirror_unsupported, Toast.LENGTH_LONG).show()
    }

    fun restore() {
        window?.restore()
    }
}
