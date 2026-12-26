package io.github.gcbond.openhc.info

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gcbond.openhc.core.dmsdp.DmsdpConfig
import io.github.gcbond.openhc.core.dmsdp.PhoneInformation
import io.github.gcbond.openhc.core.dmsdp.PhoneMedia
import io.github.gcbond.openhc.core.dmsdp.PhoneNavigation
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** 一次连接的手机信息。大图和 JSON 都在后台串行处理，不堵住音视频协议线程。 */
internal class PhoneInfoFeed(private val options: DmsdpConfig.PhoneData?) {
    class Snapshot(
        val media: PhoneMedia?,
        val navigation: PhoneNavigation?,
        val mediaAllowed: Boolean?,
        val navigationAllowed: Boolean?,
    )

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default)
    private val events = Channel<SessionEvent.PhoneData>(8)
    @Volatile private var closed = false
    private var started = false

    fun accept(event: SessionEvent.PhoneData, keys: MediaKeys.Target) {
        val config = options ?: return
        if (closed) return
        if (!started) {
            started = true
            scope.launch {
                val state = PhoneInformation(config.subscribeMask)
                var previous: PhoneMedia? = null
                var metadata: MediaMetadata? = null
                for (next in events) {
                    when {
                        next.reset -> state.clear()
                        next.type == 514 -> state.permissions(next.granted)
                        !state.update(next.type, next.json) -> continue
                    }
                    val media = state.media
                    val changed = previous !== media
                    if (changed && (media == null || previous?.copy(position = media.position) != media)) {
                        metadata = media?.let { buildMetadata(it) }
                    }
                    previous = media
                    val description = metadata
                    val snapshot = Snapshot(media, state.navigation, state.mediaAllowed, state.navigationAllowed)
                    main.post {
                        if (closed) return@post
                        owner = this@PhoneInfoFeed
                        current = snapshot
                        if (changed) MediaKeys.metadata(keys, description, media?.status, media?.position)
                    }
                }
            }
        }
        // 队列过载时停止本次信息同步，避免丢失撤权或结束消息后显示旧信息。
        if (events.trySend(event).isFailure) {
            close()
            main.post { MediaKeys.metadata(keys, null, null, null) }
        }
    }

    fun close() {
        closed = true
        events.cancel()
        scope.cancel()
        main.post {
            if (owner === this) {
                owner = null
                current = null
            }
        }
    }

    private fun buildMetadata(media: PhoneMedia): MediaMetadata {
        val builder = MediaMetadata.Builder()
        media.title?.let { builder.putString(MediaMetadata.METADATA_KEY_TITLE, it) }
        media.artist?.let { builder.putString(MediaMetadata.METADATA_KEY_ARTIST, it) }
        media.album?.let { builder.putString(MediaMetadata.METADATA_KEY_ALBUM, it) }
        media.duration?.let { builder.putLong(MediaMetadata.METADATA_KEY_DURATION, it * 1000) }
        media.artwork?.let { thumbnail(it) }?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        return builder.build()
    }

    private fun thumbnail(bytes: ByteArray): Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val size = maxOf(opts.outWidth, opts.outHeight)
        if (size !in 1..8192) null else {
            opts.inJustDecodeBounds = false
            while (size / opts.inSampleSize.coerceAtLeast(1) > 256) opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    } catch (_: RuntimeException) {
        null
    }

    companion object {
        private var owner: PhoneInfoFeed? = null
        var current by mutableStateOf<Snapshot?>(null)
            private set

        fun options(settings: AppSettings): DmsdpConfig.PhoneData? {
            val mask = (if (settings.shareMedia) 1 else 0) or (if (settings.shareNavigation) 4 else 0)
            if (mask == 0) return null
            return DmsdpConfig.PhoneData(mask)
        }
    }
}
